// -*- mode: Bluespec; -*-
/**
 * One replay of numbers 1..T (T = min(toSequenceNr, highest)) with `replay-batch-refresh-interval` set: the windows of
 * Pekko 2.0 (`AsyncWriteJournal.startReplayBatch`, window W, max = min(W, remaining)) around the loop of
 * `DaoSupport.getMessagesAsPersistentReprWithBatch` (PPD 2.0.0 design, stage 4). W >= T is the direct
 * `ReplayMessages` of 1.x and of the TCK (one call over [1, T]).
 *
 * Numbers 1..N. A number is Live, Soft (soft deleted: in the table with deleted = true) or Absent (hard deleted, or
 * never written, for example after a rejected write). Soft deleted numbers form a prefix (deleteMessagesTo). The index (the eventually consistent GSI that the loop
 * queries) shows a row only once it is visible; `catchUp` makes one row visible. The base table, read by a
 * strongly consistent GetItem, always holds the true state.
 *
 * Versions:
 *   Old           main: reads live rows only, waits (ContinueDelayed) on every short read, without a bound
 *   B             a delayed read that adds no row ends the call (design 5.4 (b))
 *   E             reads deleted rows too and drops them before deserialization, waits as Old with a bound (5.4 (e))
 *   F             E, but on a short read asks the index for one row after T: a row means a hole (end), none the tail
 *   G             E, but on a short read reads the key T from the base table: a Live row means a lag (wait), else end
 *   Gall          G, but reads every number in [nextFrom, end of the call] that the index did not return (strongly
 *                 consistent GetItems): a live row among them means a lag (wait), else end. The answer of the
 *                 strong reads has three values (review 2, N1): some live row / no live row / unknown (a read that
 *                 failed or was throttled). Unknown never ends the call: it waits, and the bound fails the call.
 *   DeliverDeleted   mutant: G that hands the deleted rows on (the naive (e), review H2)
 *   WaitForever      mutant: G without the bound on the waits (review M2)
 *   SkipEnd          mutant: G that reads the key T - 1 instead of T
 *
 * Invariants (design 5.5): R1 delivered in strictly increasing order, R2 at most MAX, R3 only Live numbers,
 * R5 at most CAP delayed reads in one call (bounded versions), R8 a replay that ends with success misses no Live
 * number after the last one it delivered, up to T, unless MAX ended it, when T itself is a Live event (the normal
 * recovery: highest is the last event written); R8any the same for any T (a Recovery(toSequenceNr) that points at a
 * number without a live row). R8 is the guarantee of 1.x: it waits for the tail, or fails.
 */
module windowedReplay {
  // ---- scope (design 5.5 (d))
  pure val N = 5        // numbers 1..N exist in the model; T <= N, so F has rows after T to find
  pure val BATCH = 2    // replay-batch-size, the most rows of one index query
  pure val CAP = 3      // recovery-event-timeout: the most consecutive waits without index progress in one call
  pure val UNKNOWN_CAP = 4 * BATCH  // 4 x replay-batch-size: the most re-reads of Unknown rows in one call

  type St = Live | Soft | Absent
  type Ver = Old | B | E | F | G | Gall | DeliverDeleted | WaitForever | SkipEnd
    | UnknownAsAbsent       // mutant (review 2, N1): Gall that takes a strong read it could not finish as "no live row"
    | CountDeletedInCallback // mutant (review 1, H2 / review 2, L4): Gall that counts the dropped deleted rows in max
    | GallOff1 | GallNoEnd | GallIndex | GallCapPlus | GallLastOnly  // mutants of review 2 (4.1.1)
    | PerNumUnknownAsAbsent  // mutant (review 3, L1): each unknown number taken as "no live row"
    | NoCapAsAbsent          // mutant (review 3, H1): a driver without the strong reads answers "no live row"
    | GallMem                // review 5, L10 + stage 5a: Gall with rule 5 (remember all live numbers, drain vanished remembered rows before waiting, split stall/unknown caps)
    | GallMemNoReread        // mutant (review 5, L10): GallMem that waits on a remembered live number without a read
    | GallMemWaitOnRemaining // mutant (stage 5a): GallMem that waits on remaining remembered live numbers without re-reading them when kpTop vanishes
    | GallMemNoUnknownCap    // mutant (stage 5a): GallMem that ignores the 4 * BATCH unknown re-read cap
    | GallStopOnDeleted      // mutant (review of PR #1069): ends a short read that returned a deleted row, without the
                             // strong reads, so it can miss a lagging live number above every deleted one
  type Phase = Reading | Waiting | Succeeded | Failed | Refused  // Refused: the journal does not start (review 3, H1)

  var ver: Ver
  var st: int -> St
  var visible: int -> bool
  var T: int          // the end of the replay: min(toSequenceNr, highest)
  var W: int          // replay-batch-size, the width of a window
  var MAX: int        // replayMax
  var winEnd: int     // the end of the window of the current call
  var callMax: int    // max of the current call: min(W, remaining)
  var callCount: int  // events the current call handed on (.take(max) of DynamoDBJournal.scala:271)
  var from: int
  var delivered: List[int]
  var delayed: int        // total delayed reads in the current call
  var stallWaits: int     // consecutive delayed reads since the last index progress (recovery-event-timeout)
  var unknownSet: Set[int] // numbers whose last strong read returned Unknown
  var unknownRereads: int  // cumulative re-reads of Unknown rows in the current call (4 * BATCH cap)
  var failReason: str      // "none" | "timeout" | "unknownCap"
  var lastWasDelayed: bool
  var phase: Phase
  var fired: str
  var lastUnknown: bool   // the strong reads of the last short read could not all be answered
  var flaky: bool         // in this run, the strong reads can fail (chosen at init, so that half the runs have none)
  var capable: bool       // the driver has the strong reads (StrongRowReads); a wrapper of a user may not
  var kp: Set[int]        // rule 5: all live numbers the current call has found by strong reads
  var vanished: bool      // a delete of the previous generation removed rows during the replay (at most once)
  var drainedRemembered: bool // true when kpTop vanished with other remembered live rows still in kpIn

  pure val nums = 1.to(N)
  pure def readsDeleted(v: Ver): bool = v != Old and v != B
  pure def strongReads(v: Ver): bool =
    v == Gall or v == UnknownAsAbsent or v == CountDeletedInCallback or v == GallOff1 or v == GallNoEnd
      or v == GallIndex or v == GallCapPlus or v == GallLastOnly or v == PerNumUnknownAsAbsent or v == NoCapAsAbsent
      or v == GallMem or v == GallMemNoReread or v == GallMemWaitOnRemaining or v == GallMemNoUnknownCap
      or v == GallStopOnDeleted
  pure def isGallMem(v: Ver): bool =
    v == GallMem or v == GallMemNoReread or v == GallMemWaitOnRemaining or v == GallMemNoUnknownCap
  pure def bounded(v: Ver): bool = v != Old and v != WaitForever

  pure def stOf(s: str): St = if (s == "L") Live else if (s == "S") Soft else Absent

  action initWith(versions: Set[Ver]): bool = all {
    nondet v = versions.oneOf()
    nondet t = 1.to(N).oneOf()
    nondet w = 1.to(N).oneOf()
    nondet m = 1.to(N + 1).oneOf()
    nondet f = Set(true, false).oneOf()
    nondet c = Set(true, true, false).oneOf()
    // review of PR #1069 (C): no filter. A live number may stand below a soft deleted one: a delete that stopped half
    // way (only the upper numbers were marked), or a delete whose read missed a row that the index did not show yet.
    // Either way the live number is inside the range of a deleteMessagesTo that was asked for (<= the soft number).
    // An Absent number can be anywhere (a hard deleted number, or a number that was never written).
    nondet states = nums.setOfMaps(Set("L", "S", "A")).oneOf()
    nondet vis = nums.setOfMaps(Set(true, false)).oneOf()
    all {
      ver' = v,
      st' = nums.mapBy(i => stOf(states.get(i))),
      // an Absent number is never visible; a row may start hidden (the index lags)
      visible' = nums.mapBy(i => states.get(i) != "A" and vis.get(i)),
      T' = t,
      W' = w,
      MAX' = m,
      winEnd' = if (w < t) w else t,
      callMax' = if (w < m) w else m,
      callCount' = 0,
      from' = 1,
      delivered' = List(),
      delayed' = 0,
      stallWaits' = 0,
      unknownSet' = Set(),
      unknownRereads' = 0,
      failReason' = "none",
      lastWasDelayed' = false,
      // review 3, H1: Gall refuses to start on a driver without the strong reads; the mutant goes on and answers "none"
      phase' = if (not(c) and strongReads(v) and v != NoCapAsAbsent) Refused else Reading,
      fired' = "init",
      lastUnknown' = false,
      flaky' = f,
      capable' = c,
      kp' = Set(),
      vanished' = false,
      drainedRemembered' = false,
    }
  }

  action init = initWith(Set(Old, B, E, F, G, Gall))
  action initMutants = initWith(Set(DeliverDeleted, WaitForever, SkipEnd))
  action initB = initWith(Set(B))
  action initF = initWith(Set(F))
  action initOld = initWith(Set(Old))
  action initG = initWith(Set(G))
  action initE = initWith(Set(E))
  action initUnknownAsAbsent = initWith(Set(UnknownAsAbsent))
  action initCountDeletedInCallback = initWith(Set(CountDeletedInCallback))
  action initGallOff1 = initWith(Set(GallOff1))
  action initGallNoEnd = initWith(Set(GallNoEnd))
  action initGallIndex = initWith(Set(GallIndex))
  action initGallCapPlus = initWith(Set(GallCapPlus))
  action initGallLastOnly = initWith(Set(GallLastOnly))
  action initPerNum = initWith(Set(PerNumUnknownAsAbsent))
  action initNoCapAsAbsent = initWith(Set(NoCapAsAbsent))
  action initGallMem = initWith(Set(GallMem))
  action initGallMemNoReread = initWith(Set(GallMemNoReread))
  action initGallMemWaitOnRemaining = initWith(Set(GallMemWaitOnRemaining))
  action initGallMemNoUnknownCap = initWith(Set(GallMemNoUnknownCap))
  action initGallStopOnDeleted = initWith(Set(GallStopOnDeleted))
  action initGall = initWith(Set(Gall))
  action initDeliverDeleted = initWith(Set(DeliverDeleted))
  action initWaitForever = initWith(Set(WaitForever))
  action initSkipEnd = initWith(Set(SkipEnd))

  // The rows that one index query returns: visible, in [lo, hi], live only or with deleted rows, the first k.
  def indexRead(lo: int, hi: int, withDeleted: bool, k: int): List[int] =
    range(1, N + 1).foldl(List(), (acc, i) =>
      if (i >= lo and i <= hi and visible.get(i) and (st.get(i) == Live or (withDeleted and st.get(i) == Soft))
          and acc.length() < k)
        acc.append(i)
      else acc)

  action unchangedWorld = all { ver' = ver, st' = st, T' = T, W' = W, MAX' = MAX, flaky' = flaky, capable' = capable, vanished' = vanished }
  action unchangedWindow = all {
    winEnd' = winEnd, callMax' = callMax, callCount' = callCount, kp' = kp,
    stallWaits' = stallWaits, unknownSet' = unknownSet, unknownRereads' = unknownRereads,
    failReason' = failReason, drainedRemembered' = drainedRemembered,
  }

  // DaoSupport.scala:89-130, 135-382: one query, hand on the rows, decide Stop / Continue / ContinueDelayed. A call that
  // ends with success hands over to the next window (AsyncWriteJournal.scala:168-199, ReplayBatchCompleted).
  action readBatch = all {
    phase == Reading,
    // the strong reads may not all be answered (UnprocessedKeys, throttling, a failed read)
    nondet u = Set(true, false).oneOf()
    nondet unk = nums.powerset().oneOf()
    val unknown = flaky and u
    val E2 = winEnd
    val xs = indexRead(from, E2, readsDeleted(ver), BATCH)
    // H2: the deleted rows are dropped before deserialization, unless the mutant hands them on
    val handOn = xs.select(i => st.get(i) == Live or ver == DeliverDeleted)
    val room = callMax - callCount
    val taken = handOn.slice(0, if (handOn.length() < room) handOn.length() else room)
    val out = delivered.concat(taken)
    val count =
      if (ver == CountDeletedInCallback) callCount + xs.length() else callCount + taken.length()
    val last = if (xs.length() == 0) -1 else xs[xs.length() - 1]
    val hasLast = last >= E2
    val hasMore = xs.length() == BATCH
    val nextFrom = if (last == -1) from else last + 1
    // DaoSupport.scala:316-317: stallSince resets when the index returns any row (rows.nonEmpty)
    val curStall = if (isGallMem(ver) and xs.length() > 0) 0 else stallWaits
    // rule 5 (GallMem, DaoSupport.scala:201-277, 363-373): remember all live numbers found by scanChunks,
    // re-read remembered numbers from highest down until one is Live or Unknown (draining vanished ones without
    // waiting via ScanRereadIndex, abstracted into one step here), and fall through to scanChunks when none remain.
    // GallMemWaitOnRemaining is the buggy mutant that stops after one Absent top and waits on remaining without
    // re-reading them.
    val scanRange = nums.filter(i => i >= nextFrom and i <= E2)
    val unkInScan = if (flaky) scanRange.filter(i => unk.contains(i)) else Set()
    val liveFoundInScan = scanRange.filter(i => not(unkInScan.contains(i)) and st.get(i) == Live)
    val scanRereadDelta = unknownSet.filter(i => scanRange.contains(i)).size()
    val kpIn = kp.filter(i => i >= nextFrom and i <= E2)
    val kpTop = kpIn.fold(0, (a, i) => if (i > a) i else a)
    val topUnk = kpIn != Set() and flaky and unk.contains(kpTop)
    val topLive = kpIn != Set() and not(topUnk) and st.get(kpTop) == Live
    val topAbsent = kpIn != Set() and not(topUnk) and st.get(kpTop) != Live
    val kpRem = kpIn.exclude(Set(kpTop))
    // fixed GallMem loop over kpIn from highest down: stop at kpHit (highest Live or Unknown), else scanChunks
    val kpActive = kpIn.filter(i => (flaky and unk.contains(i)) or st.get(i) == Live)
    val kpHit = kpActive.fold(0, (a, i) => if (i > a) i else a)
    val kpVanishedAbove = kpIn.filter(i => i > kpHit)
    val hitUnk = kpActive != Set() and flaky and unk.contains(kpHit)
    val hitLive = kpActive != Set() and not(hitUnk)
    val memDrained = topAbsent and kpRem != Set()
    val memDidScan =
      if (ver == GallMemWaitOnRemaining) (kpIn == Set() or (topAbsent and kpRem == Set()))
      else kpActive == Set()
    val memWait =
      if (ver == GallMemNoReread and kpIn != Set()) true
      else if (ver == GallMemWaitOnRemaining)
        (if (topLive or topUnk or memDrained) true else (unkInScan != Set() or liveFoundInScan != Set()))
      else if (kpActive != Set()) true
      else (unkInScan != Set() or liveFoundInScan != Set())
    val kpNext =
      if (not(isGallMem(ver))) kp
      else if (ver == GallMemNoReread and kpIn != Set()) kp
      else if (ver == GallMemWaitOnRemaining)
        (if (topLive) kp
         else if (topUnk or memDrained) kp.exclude(Set(kpTop))
         else kp.exclude(Set(kpTop)).union(liveFoundInScan))
      else if (hitLive) kp.exclude(kpVanishedAbove)
      else if (hitUnk) kp.exclude(kpVanishedAbove).exclude(Set(kpHit))
      else kp.exclude(kpIn).union(liveFoundInScan)
    val unknownSetNext =
      if (not(isGallMem(ver))) unknownSet
      else if (ver == GallMemNoReread and kpIn != Set()) unknownSet
      else if (ver == GallMemWaitOnRemaining)
        (if (topLive or memDrained) unknownSet
         else if (topUnk) unknownSet.union(Set(kpTop))
         else unknownSet.exclude(scanRange).union(unkInScan))
      else if (hitLive) unknownSet
      else if (hitUnk) unknownSet.union(Set(kpHit))
      else unknownSet.exclude(scanRange).union(unkInScan)
    val unknownRereadsNext =
      if (not(isGallMem(ver))) unknownRereads
      else if (ver == GallMemNoReread and kpIn != Set()) unknownRereads
      else if (ver == GallMemWaitOnRemaining)
        (if (topLive or memDrained) unknownRereads
         else if (topUnk) unknownRereads + 1
         else unknownRereads + scanRereadDelta)
      else if (hitLive) unknownRereads
      else if (hitUnk) unknownRereads + 1
      else unknownRereads + scanRereadDelta
    val memUnknown =
      if (ver == GallMemNoReread and kpIn != Set()) false
      else if (ver == GallMemWaitOnRemaining)
        (if (topUnk) true else if (memDidScan) unkInScan != Set() else false)
      else if (hitUnk) true
      else if (memDidScan) unkInScan != Set()
      else false
    val waitNow =
      match ver {
        | GallStopOnDeleted =>
          not(xs.select(i => st.get(i) == Soft).length() > 0) and
            (unknown or nums.exists(i => i >= nextFrom and i <= E2 and st.get(i) == Live))
        | GallMem => memWait
        | GallMemNoReread => memWait
        | GallMemWaitOnRemaining => memWait
        | GallMemNoUnknownCap => memWait
        | Old => true
        | E => true
        | WaitForever => st.get(E2) == Live
        | DeliverDeleted => st.get(E2) == Live
        | B => not(lastWasDelayed and xs.length() == 0)
        | F => indexRead(E2 + 1, N, true, 1).length() == 0
        | G => st.get(E2) == Live
        | Gall => unknown or nums.exists(i => i >= nextFrom and i <= E2 and st.get(i) == Live)
        | UnknownAsAbsent => not(unknown) and nums.exists(i => i >= nextFrom and i <= E2 and st.get(i) == Live)
        | CountDeletedInCallback => nums.exists(i => i >= nextFrom and i <= E2 and st.get(i) == Live)
        | GallOff1 => nums.exists(i => i > nextFrom and i <= E2 and st.get(i) == Live)
        | GallNoEnd => nums.exists(i => i >= nextFrom and i < E2 and st.get(i) == Live)
        | GallIndex => nums.exists(i => i >= nextFrom and i <= E2 and st.get(i) == Live and visible.get(i))
        | GallLastOnly => (E2 == T and nums.exists(i => i >= nextFrom and i <= E2 and st.get(i) == Live))
        | GallCapPlus => nums.exists(i => i >= nextFrom and i <= E2 and st.get(i) == Live)
        | PerNumUnknownAsAbsent =>
          nums.exists(i => i >= nextFrom and i <= E2 and st.get(i) == Live and not(flaky and unk.contains(i)))
        | NoCapAsAbsent => capable and (unknown or nums.exists(i => i >= nextFrom and i <= E2 and st.get(i) == Live))
        | SkipEnd => E2 > 1 and st.get(E2 - 1) == Live
      }
    // the next window after a call that ended with success
    val remaining = MAX - out.length()
    val nextStart = E2 + 1
    val more = nextStart <= T and remaining > 0
    val nextEnd = if (nextStart + W - 1 < T) nextStart + W - 1 else T
    val nextMax = if (W < remaining) W else remaining
    val callEnds = count >= callMax or hasLast or from > E2 or (not(hasMore) and not(waitNow))
    val overUnknownCap = isGallMem(ver) and ver != GallMemNoUnknownCap and unknownRereadsNext > UNKNOWN_CAP
    val overStallCap =
      if (ver == GallCapPlus) curStall > CAP
      else if (isGallMem(ver)) curStall >= CAP
      else delayed >= CAP
    val isUnknownNow = if (isGallMem(ver)) memUnknown else unknown
    all {
      delivered' = out,
      visible' = visible,
      // parenthesized: `x' = a and b` parses as `(x' = a) and b`
      lastUnknown' = (strongReads(ver) and isUnknownNow and not(hasMore) and not(hasLast) and count < callMax),
      unchangedWorld,
      if (callEnds and more)
        all { phase' = Reading, from' = nextStart, winEnd' = nextEnd, callMax' = nextMax, callCount' = 0, kp' = Set(),
              delayed' = 0, stallWaits' = 0, unknownSet' = Set(), unknownRereads' = 0, failReason' = "none",
              drainedRemembered' = (not(hasLast) and count < callMax and not(hasMore) and memDrained), lastWasDelayed' = false,
              fired' = if (hasLast or count >= callMax) "nextWindow" else "endShort" }
      else if (callEnds)
        all { phase' = Succeeded, from' = nextFrom, winEnd' = winEnd, callMax' = callMax, callCount' = count,
              kp' = if (hasLast or count >= callMax or from > E2) kp else kpNext,
              delayed' = delayed, stallWaits' = curStall,
              unknownSet' = if (hasLast or count >= callMax or from > E2) unknownSet else unknownSetNext,
              unknownRereads' = if (hasLast or count >= callMax or from > E2) unknownRereads else unknownRereadsNext,
              failReason' = "none", drainedRemembered' = (not(hasLast) and count < callMax and not(hasMore) and memDrained),
              lastWasDelayed' = false, fired' = if (hasLast or count >= callMax) "stop" else "endShort" }
      else if (hasMore)
        all { phase' = Reading, from' = nextFrom, winEnd' = winEnd, callMax' = callMax, callCount' = count, kp' = kp,
              delayed' = delayed, stallWaits' = 0, unknownSet' = unknownSet, unknownRereads' = unknownRereads,
              failReason' = "none", drainedRemembered' = false, lastWasDelayed' = false, fired' = "continue" }
      else if (bounded(ver) and (overUnknownCap or overStallCap))
        all { phase' = Failed, from' = nextFrom, winEnd' = winEnd, callMax' = callMax, callCount' = count, kp' = kpNext,
              delayed' = delayed, stallWaits' = curStall, unknownSet' = unknownSetNext, unknownRereads' = unknownRereadsNext,
              failReason' = if (overUnknownCap) "unknownCap" else "timeout",
              drainedRemembered' = memDrained, lastWasDelayed' = true, fired' = "giveUp" }
      else
        all { phase' = Waiting, from' = nextFrom, winEnd' = winEnd, callMax' = callMax, callCount' = count, kp' = kpNext,
              delayed' = delayed + 1, stallWaits' = curStall + 1, unknownSet' = unknownSetNext, unknownRereads' = unknownRereadsNext,
              failReason' = "none", drainedRemembered' = memDrained, lastWasDelayed' = true, fired' = "delay" },
    }
  }

  // the refresh interval elapses (pattern.after, DaoSupport.scala:127-129)
  action delayedRead = all {
    phase == Waiting,
    phase' = Reading,
    fired' = "delayedRead",
    from' = from, delivered' = delivered, delayed' = delayed, lastWasDelayed' = lastWasDelayed,
    visible' = visible, lastUnknown' = lastUnknown, unchangedWorld, unchangedWindow,
  }

  // the index shows one more row
  action catchUp = all {
    phase == Reading or phase == Waiting,   // after the replay ends, what the index shows no longer matters
    nondet i = nums.filter(j => st.get(j) != Absent and not(visible.get(j))).oneOf()
    visible' = visible.set(i, true),
    fired' = "catchUp",
    phase' = phase, from' = from, delivered' = delivered, delayed' = delayed, lastWasDelayed' = lastWasDelayed,
    lastUnknown' = lastUnknown, unchangedWorld, unchangedWindow,
  }

  action done = all {
    phase == Succeeded or phase == Failed or phase == Refused,
    fired' = "done",
    phase' = phase, from' = from, delivered' = delivered, delayed' = delayed, lastWasDelayed' = lastWasDelayed,
    visible' = visible, lastUnknown' = lastUnknown, unchangedWorld, unchangedWindow,
  }

  // review 5, L10 / review 4, L4: a delete of the previous generation removes the live rows up to k that the replay has
  // not reached yet (at most once, only for the versions that remember live numbers)
  action vanish = all {
    (phase == Reading or phase == Waiting) and isGallMem(ver) and not(vanished),
    nondet k = nums.oneOf()
    all {
      st' = nums.mapBy(i => if (i >= from and i <= k and st.get(i) == Live) Absent else st.get(i)),
      visible' = nums.mapBy(i => if (i >= from and i <= k and st.get(i) == Live) false else visible.get(i)),
      vanished' = true,
      ver' = ver, T' = T, W' = W, MAX' = MAX, flaky' = flaky, capable' = capable,
      phase' = phase, from' = from, delivered' = delivered, delayed' = delayed, lastWasDelayed' = lastWasDelayed,
      lastUnknown' = lastUnknown, fired' = "vanish", unchangedWindow,
    }
  }

  action step = any { readBatch, delayedRead, catchUp, done, vanish }

  // ---- invariants
  val lastDelivered: int = if (delivered.length() == 0) 0 else delivered[delivered.length() - 1]
  val R1: bool = delivered.indices().forall(k => k == 0 or delivered[k - 1] < delivered[k])
  val R2: bool = delivered.length() <= MAX
  val R3: bool = delivered.foldl(true, (ok, i) => ok and st.get(i) == Live)
  // R5: stall waits without index progress stay within CAP (for GallMem, stallWaits resets on index progress;
  // for earlier models without progress reset, stallWaits equals delayed).
  val R5: bool = bounded(ver) implies stallWaits <= CAP
  // R5unknown (stage 5a): in Waiting state, cumulative Unknown re-reads never exceed UNKNOWN_CAP (4 * BATCH).
  val R5unknown: bool = (isGallMem(ver) and phase == Waiting) implies unknownRereads <= UNKNOWN_CAP
  // review of PR #1069 (C): the numbers that a deleteMessagesTo was asked to delete: every number up to the highest
  // soft deleted one (deleteMessagesTo deletes a prefix). R8 is narrowed to the live numbers outside that range.
  val requestedTo: int = nums.fold(0, (a, i) => if (st.get(i) == Soft and i > a) i else a)
  def missesTailFull: bool =
    delivered.length() < MAX and nums.exists(i => i > lastDelivered and i <= T and st.get(i) == Live)
  // R8full: the guarantee before the narrowing; Gall breaks it on purpose below a deleted row (the known gap)
  val R8full: bool = (phase == Succeeded and st.get(T) == Live) implies not(missesTailFull)
  val R8anyFull: bool = phase == Succeeded implies not(missesTailFull)
  val R8winFull: bool =
    (fired == "nextWindow" or fired == "endShort" or fired == "stop") implies
      not(delivered.length() < MAX and nums.exists(i => i > lastDelivered and i < from and i <= T and st.get(i) == Live))
  def missesTail: bool =
    delivered.length() < MAX and nums.exists(i => i > lastDelivered and i <= T and st.get(i) == Live and i > requestedTo)
  // R8 (the guarantee of 1.x, narrowed by the review of PR #1069: a live number that no delete was asked for): when T is a live event, a replay that succeeds has missed no live number after the last
  // one it delivered
  val R8: bool = (phase == Succeeded and st.get(T) == Live) implies not(missesTail)
  // R8any: the same for any T, also a Recovery(toSequenceNr) that points at a deleted or never written number
  val R8any: bool = phase == Succeeded implies not(missesTail)
  val all4: bool = R1 and R2 and R3 and R5
  // the versions that must keep R8
  val R8kept: bool =
    (ver == Old or ver == E or ver == G or ver == Gall or ver == WaitForever or ver == DeliverDeleted) implies R8
  // M1: a call gives up only while a live row that it waits for is still hidden by the index (a lag); it never fails on
  // a number without a live row (a hole, a hard deleted prefix, a soft deleted row)
  val failOnlyOnLag: bool =
    phase == Failed implies
      (lastUnknown or nums.exists(i => i >= from and i <= winEnd and st.get(i) == Live and not(visible.get(i))))
  // R8 per window (review 2, L1): a call that ends misses no live number before the start of the next window
  val R8win: bool =
    (fired == "nextWindow" or fired == "endShort" or fired == "stop") implies
      not(delivered.length() < MAX and nums.exists(i => i > lastDelivered and i < from and i <= T and st.get(i) == Live and i > requestedTo))
  // waiting without a bound: only Old (and the mutant WaitForever) may exceed CAP without index progress
  val noUnboundedWait: bool = stallWaits <= CAP + 1
  // ---- witnesses (design 5.5 (b)): each is seen in some run
  val wStop: bool = fired == "stop"
  val wContinue: bool = fired == "continue"
  val wEndShort: bool = fired == "endShort"
  val wGiveUp: bool = fired == "giveUp"
  val wDelay: bool = fired == "delay"
  val wDelayedRead: bool = fired == "delayedRead"
  val wCatchUp: bool = fired == "catchUp"
  val wSucceededAfterWait: bool = phase == Succeeded and delayed > 0
  val wSkippedDeleted: bool = phase == Succeeded and nums.exists(i => st.get(i) == Soft and i < lastDelivered)
  val wHoleEnded: bool = fired == "endShort" and ver == G
  val wNextWindow: bool = fired == "nextWindow"
  val wManyWindows: bool = phase == Succeeded and W < T
  // the branches of Gall (review 2, N7)
  val wGallWaitsBeyondEnd: bool = fired == "delay" and st.get(winEnd) != Live
  val wGallHoleT: bool = phase == Succeeded and st.get(T) != Live and delivered.length() > 0
  val wGallSuccessAfterLagNotAtEnd: bool = phase == Succeeded and delayed > 0 and st.get(winEnd) != Live
  val wUnknownWaited: bool = fired == "delay" and lastUnknown
  val wFailedOnUnknown: bool = phase == Failed and lastUnknown
  // review of PR #1069 (C): the states the filter used to drop are reached, and Gall reaches the known gap
  val wSoftAboveHiddenLive: bool = nums.exists(j => st.get(j) == Soft and nums.exists(i => i < j and st.get(i) == Live and not(visible.get(i))))
  val wKnownGap: bool = (not(R8anyFull) and R8any) or (not(R8winFull) and R8win)
  val wLiveAboveDeletedDelivered: bool =
    phase == Succeeded and requestedTo > 0 and delivered.length() > 0 and delivered[delivered.length() - 1] > requestedTo
  // review 5, L10 + stage 5a: rule 5 with multiple remembered live rows and split caps
  val wRemembered: bool = kp != Set() and fired == "delay"
  val wMultipleRemembered: bool = kp.size() >= 2 and fired == "delay"
  val wDrainedRemembered: bool = drainedRemembered and (fired == "endShort" or fired == "delay")
  val wVanishedRemembered: bool = vanished and fired == "delay" and kp != Set()
  val wSucceededAfterVanish: bool = vanished and phase == Succeeded
  val wStallReset: bool = delayed > stallWaits and stallWaits > 0 and fired == "delay"
  val wFailedByTimeout: bool = phase == Failed and failReason == "timeout"
  val wFailedByUnknownCap: bool = phase == Failed and failReason == "unknownCap"
  // review 3, L2: the waits of Gall that come from a lag alone, not from an unknown read
  val wGallWaitsOnLagOnly: bool = fired == "delay" and not(lastUnknown) and st.get(winEnd) != Live
  val wGallSuccessAfterLagOnly: bool = phase == Succeeded and delayed > 0 and not(flaky) and st.get(winEnd) != Live
  val wRefused: bool = phase == Refused
  // review 3, H1: a driver without the strong reads never lets a replay with refresh succeed or deliver
  val noReplayWithoutCapability: bool =
    (strongReads(ver) and not(capable)) implies (phase != Succeeded and delivered.length() == 0)
}
