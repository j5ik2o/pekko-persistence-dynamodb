// -*- mode: Bluespec; -*-
/**
 * State machine specification for PPD #1070:
 * `deleteMessages(persistenceId, toSequenceNr)` under DynamoDB GSI eventual-consistency lag.
 *
 * Domain:
 *   Sequence numbers 1..N (N = 5). Each row in the strongly consistent base table has state:
 *     Live      (deleted = false, message non-empty)
 *     Soft      (deleted = true,  message non-empty; body-carrying soft-deleted row)
 *     Tombstone (deleted = true,  message empty;     hard-delete highest-seqNr marker from PR #1077)
 *     Absent    (no item in base table; never written / rejected write / already hard-deleted)
 *
 *   The GSI (`GetJournalRowsIndex`) is eventually consistent: `visible.get(s)` is true iff row `s`
 *   has propagated to the GSI. An Absent row is never visible.
 *
 *   When `headEnabled` is true, `JournalHead` holds `headSeq = max { s | initSt.get(s) != Absent }`
 *   (or 0 if all Absent), readable via a strongly consistent GetItem.
 *
 * Two-phase execution of the fixed design (`Fixed`):
 *   Phase 1 (Discovery — read-only, no base-table mutation):
 *     1. GsiQuery: read GSI rows <= toSeq (Soft: live rows + highestAny; Hard: all rows with keys).
 *     2. HeadRead (if headEnabled): strongly consistent GetItem on JournalHead -> knownUpper.
 *     3. StrongProbe (step-by-step):
 *        - Region A: interior holes in [gsiMin, gsiMax] not returned by GSI.
 *        - Region B: tail above gsiMax up to effective upper bound:
 *            * headEnabled == true  => exact (gsiMax, min(toSeq, max(gsiMax, headSeq))]
 *            * headEnabled == false and toSeq - gsiMax <= TAIL_EXHAUSTIVE_LIMIT => exact (gsiMax, toSeq]
 *            * headEnabled == false and toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT => forward probe from gsiMax + 1
 *              stopping after CONSECUTIVE_ABSENT_STOP consecutive Absents.
 *        - Region C: prefix below gsiMin (down to 1; exhaustive for small prefix <= N).
 *        Each strong read returns Present (exact base-table state), Absent, or Unknown (fault/throttle).
 *        Unknown is NEVER treated as Absent; it is retried up to MAX_UNKNOWN_RETRIES.
 *        Total strong reads are capped at MAX_STRONG_READS; exceeding either cap fails cleanly
 *        with zero base-table mutations.
 *   Phase 2 (Execute — only after Discovery completes with no unresolved Unknown):
 *     - Soft mode: mark every discovered/observed Live row <= toSeq as Soft (preserving body).
 *     - Hard mode: compute true highest eligible (Live or Tombstone) row across GSI ∪ discovered;
 *       write Tombstone at true highest, delete all lower eligible rows (preserving Soft rows).
 *
 * Versions (1 fixed + 7 negative-control mutants):
 *   Fixed                    : the proposed fix
 *   CurrentGsiOnly           : reproduces PPD #1070 (GSI only, no strong reads)
 *   UnknownAsAbsent          : mutant that treats Unknown strong read as Absent
 *   NoHeadBound              : mutant that ignores JournalHead when headEnabled == true
 *   NoInteriorHoleProbe      : mutant that probes tail only and skips interior holes (Shape B)
 *   NoBudgetCap              : mutant that ignores MAX_STRONG_READS
 *   NoUnknownRetryCap        : mutant that ignores MAX_UNKNOWN_RETRIES
 *   HardDeleteGsiHighestOnly : mutant that picks hard-delete tombstone highest from GSI only
 */
module delete_gsi_lag {
  pure val N = 5
  pure val LONG_FINITE = 8
  pure val UNBOUNDED = 99
  pure val TAIL_EXHAUSTIVE_LIMIT = 3
  pure val CONSECUTIVE_ABSENT_STOP = 2
  pure val MAX_STRONG_READS = 6
  pure val MAX_UNKNOWN_RETRIES = 2

  pure val nums: Set[int] = 1.to(N)

  type RowSt = Live | Soft | Tombstone | Absent
  type Mode = SoftMode | HardMode
  type Phase = Start | GsiLiveDone | GsiDone | HeadDone | Probing | ReadyToExecute | Succeeded | Failed
  type Ver =
    | Fixed
    | CurrentGsiOnly
    | UnknownAsAbsent
    | NoHeadBound
    | NoInteriorHoleProbe
    | NoBudgetCap
    | NoUnknownRetryCap
    | HardDeleteGsiHighestOnly
    | SkipUnconfirmedAnchor
    | MissingHeadAsZero

  var ver: Ver
  var mode: Mode
  var headEnabled: bool
  var headPresent: bool
  var toSeq: int
  var flaky: bool

  var initSt: int -> RowSt
  var st: int -> RowSt
  var visible: int -> bool

  var phase: Phase
  var failReason: str

  // Discovery state
  var gsiObserved: Set[int]      // seqNrs seen in GSI query (Soft: live; Hard: all)
  var gsiHighestAny: int         // highest seqNr <= toSeq visible in GSI (any state), 0 if none
  var gsiMin: int                // min of gsiObserved (0 if empty)
  var gsiMax: int                // max(gsiObserved, gsiHighestAny), 0 if empty
  var headSeq: int               // strongly read JournalHead seqNr (when headEnabled)

  var discovered: Set[int]       // seqNrs confirmed Present by strong read
  var checked: Set[int]          // seqNrs already resolved (Present or Absent) by strong read
  var pendingUnknown: Set[int]   // seqNrs whose last strong read returned Unknown

  // Forward probe state (used when headEnabled == false and toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT)
  var fwdCursor: int
  var fwdConsecAbsent: int
  var fwdDone: bool

  // Counters
  var strongReads: int
  var unknownRetries: int

  // Witness flags
  var caughtTailLag: bool
  var caughtHoleLag: bool
  var caughtPrefixLag: bool
  var retriedUnknown: bool
  var usedHeadBound: bool
  var usedForwardProbe: bool
  var usedMissingHeadFallback: bool
  var splitGsiCaughtAnchor: bool

  // ---- pure helpers ----

  pure def rowStOf(s: str): RowSt =
    if (s == "L") Live
    else if (s == "S") Soft
    else if (s == "T") Tombstone
    else Absent

  pure def isEligibleForHard(r: RowSt): bool = r == Live or r == Tombstone

  pure def maxOfSet(xs: Set[int]): int =
    xs.fold(0, (acc, x) => if (x > acc) x else acc)

  pure def minOfSet(xs: Set[int]): int =
    if (xs.size() == 0) 0
    else xs.fold(N + 1, (acc, x) => if (x < acc) x else acc)

  pure def trueHeadSeq(m: int -> RowSt): int =
    maxOfSet(nums.filter(s => m.get(s) != Absent))

  pure def effectiveTo(t: int): int =
    if (t > N) N else t

  // Interior holes (and unconfirmed anchor when gsiMin == gsiMax) in [gsiMin, gsiMax] not in gsiObserved
  pure def interiorHoles(v: Ver, gMin: int, gMax: int, gObs: Set[int]): Set[int] =
    if (gMin <= 0 or (if (v == SkipUnconfirmedAnchor) gMax <= gMin else gMax < gMin)) Set()
    else nums.filter(s => s >= gMin and s <= gMax and not(gObs.contains(s)))

  // Prefix numbers below gsiMin (1 .. gsiMin - 1) when gsiMin > 1
  pure def prefixTargets(gMin: int, gObs: Set[int]): Set[int] =
    if (gMin <= 1) Set()
    else nums.filter(s => s >= 1 and s < gMin and not(gObs.contains(s)))

  // Bounded tail targets above gsiMax
  pure def boundedTailTargets(v: Ver, hEnabled: bool, tSeq: int, gMax: int, hSeq: int): Set[int] =
    if (hEnabled and v != NoHeadBound) {
      val upper = if (tSeq < hSeq) tSeq else hSeq
      val effUpper = if (upper > N) N else upper
      nums.filter(s => s > gMax and s <= effUpper)
    } else if (tSeq - gMax <= TAIL_EXHAUSTIVE_LIMIT) {
      val effUpper = if (tSeq > N) N else tSeq
      nums.filter(s => s > gMax and s <= effUpper)
    } else {
      Set()
    }

  pure def needsForwardProbe(v: Ver, hEnabled: bool, tSeq: int, gMax: int): bool =
    (tSeq - gMax > TAIL_EXHAUSTIVE_LIMIT) and (not(hEnabled) or v == NoHeadBound)

  // All fixed (non-forward-probe) targets not yet checked or pendingUnknown
  pure def staticTargets(
    v: Ver,
    hEnabled: bool,
    tSeq: int,
    gMin: int,
    gMax: int,
    gObs: Set[int],
    hSeq: int
  ): Set[int] = {
    val holes = if (v == NoInteriorHoleProbe) Set() else interiorHoles(v, gMin, gMax, gObs)
    val prefix = prefixTargets(gMin, gObs)
    val tailSet = boundedTailTargets(v, hEnabled, tSeq, gMax, hSeq)
    holes.union(prefix).union(tailSet)
  }

  pure def remainingStatic(
    v: Ver,
    hEnabled: bool,
    tSeq: int,
    gMin: int,
    gMax: int,
    gObs: Set[int],
    hSeq: int,
    chk: Set[int],
    unk: Set[int]
  ): Set[int] =
    staticTargets(v, hEnabled, tSeq, gMin, gMax, gObs, hSeq).exclude(chk).exclude(unk)

  // Whether forward probe still has work to do
  pure def forwardProbeActive(v: Ver, hEnabled: bool, tSeq: int, gMax: int, fDone: bool, fCur: int): bool =
    needsForwardProbe(v, hEnabled, tSeq, gMax) and not(fDone) and fCur <= effectiveTo(tSeq)

  // ---- initialization ----

  action initWithHead(
    versions: Set[Ver],
    modes: Set[Mode],
    headOpts: Set[bool],
    toSeqOpts: Set[int],
    headPresenceOpts: Set[bool]
  ): bool = {
    nondet v = versions.oneOf()
    nondet m = modes.oneOf()
    nondet h = headOpts.oneOf()
    nondet hp = headPresenceOpts.oneOf()
    nondet t = toSeqOpts.oneOf()
    nondet f = Set(true, false).oneOf()
    nondet rawSt = nums.setOfMaps(Set("L", "S", "T", "A")).oneOf()
    nondet rawVis = nums.setOfMaps(Set(true, false)).oneOf()
    val initMap = nums.mapBy(s => rowStOf(rawSt.get(s)))
    val visMap = nums.mapBy(s => initMap.get(s) != Absent and rawVis.get(s))
    all {
      ver' = v,
      mode' = m,
      headEnabled' = h,
      headPresent' = hp,
      toSeq' = t,
      flaky' = f,
      initSt' = initMap,
      st' = initMap,
      visible' = visMap,
      phase' = Start,
      failReason' = "none",
      gsiObserved' = Set(),
      gsiHighestAny' = 0,
      gsiMin' = 0,
      gsiMax' = 0,
      headSeq' = 0,
      discovered' = Set(),
      checked' = Set(),
      pendingUnknown' = Set(),
      fwdCursor' = 1,
      fwdConsecAbsent' = 0,
      fwdDone' = false,
      strongReads' = 0,
      unknownRetries' = 0,
      caughtTailLag' = false,
      caughtHoleLag' = false,
      caughtPrefixLag' = false,
      retriedUnknown' = false,
      usedHeadBound' = false,
      usedForwardProbe' = false,
      usedMissingHeadFallback' = false,
      splitGsiCaughtAnchor' = false,
    }
  }

  action initWith(versions: Set[Ver], modes: Set[Mode], headOpts: Set[bool], toSeqOpts: Set[int]): bool =
    initWithHead(versions, modes, headOpts, toSeqOpts, Set(true, false))

  // Default init: Fixed across all modes, headEnabled, bounded (including finite > TAIL_EXHAUSTIVE_LIMIT) and unbounded toSeq
  action init: bool =
    initWith(Set(Fixed), Set(SoftMode, HardMode), Set(true, false), Set(1, 2, 3, 4, 5, LONG_FINITE, UNBOUNDED))

  // Fixed init covering complete-guarantee regime: headEnabled == true OR toSeq <= TAIL_EXHAUSTIVE_LIMIT (so toSeq - gsiMax <= TAIL_EXHAUSTIVE_LIMIT)
  action initFixedGuaranteed: bool = {
    nondet h = Set(true, false).oneOf()
    val toOpts = if (h) Set(1, 2, 3, 4, 5, LONG_FINITE, UNBOUNDED) else Set(1, 2, 3)
    initWith(Set(Fixed), Set(SoftMode, HardMode), Set(h), toOpts)
  }

  // Negative control inits
  action initCurrentGsiOnly: bool =
    initWith(Set(CurrentGsiOnly), Set(SoftMode, HardMode), Set(true, false), Set(1, 2, 3, 4, 5, UNBOUNDED))

  action initUnknownAsAbsent: bool =
    initWith(Set(UnknownAsAbsent), Set(SoftMode, HardMode), Set(true), Set(1, 2, 3, 4, 5, UNBOUNDED))

  action initNoHeadBound: bool =
    initWith(Set(NoHeadBound), Set(SoftMode, HardMode), Set(true), Set(UNBOUNDED))

  action initNoInteriorHoleProbe: bool =
    initWith(Set(NoInteriorHoleProbe), Set(SoftMode, HardMode), Set(true, false), Set(1, 2, 3, 4, 5))

  action initNoBudgetCap: bool =
    initWith(Set(NoBudgetCap), Set(SoftMode, HardMode), Set(true, false), Set(1, 2, 3, 4, 5, UNBOUNDED))

  action initNoUnknownRetryCap: bool =
    initWith(Set(NoUnknownRetryCap), Set(SoftMode, HardMode), Set(true, false), Set(1, 2, 3, 4, 5))

  action initHardDeleteGsiHighestOnly: bool =
    initWith(Set(HardDeleteGsiHighestOnly), Set(HardMode), Set(true, false), Set(1, 2, 3, 4, 5))

  action initSkipUnconfirmedAnchor: bool =
    initWith(Set(SkipUnconfirmedAnchor), Set(SoftMode), Set(true, false), Set(1, 2, 3, 4, 5))

  action initMissingHeadAsZero: bool =
    initWithHead(Set(MissingHeadAsZero), Set(SoftMode, HardMode), Set(true), Set(4, 5, UNBOUNDED), Set(false))

  // ---- transitions ----

  // Step 1a: Query GSI (`GetJournalRowsIndex`)
  // On SoftMode, this reads live rows only and moves to GsiLiveDone (so GSI can advance before highestSequenceNrUpTo).
  // On HardMode, a single GSI traversal reads all rows with keys and moves directly to GsiDone.
  action gsiQuery: bool = all {
    phase == Start,
    val effTo = effectiveTo(toSeq)
    val visInRange = nums.filter(s => s <= effTo and visible.get(s))
    val obs =
      if (mode == SoftMode) visInRange.filter(s => st.get(s) == Live)
      else visInRange
    val highestAny = if (mode == HardMode) maxOfSet(visInRange) else 0
    val gMax = if (mode == HardMode) maxOfSet(obs.union(if (highestAny > 0) Set(highestAny) else Set())) else 0
    val gMin = if (mode == HardMode) (if (obs.size() > 0) minOfSet(obs) else gMax) else 0
    all {
      gsiObserved' = obs,
      gsiHighestAny' = highestAny,
      gsiMin' = gMin,
      gsiMax' = gMax,
      fwdCursor' = if (mode == HardMode) gMax + 1 else 1,
      fwdConsecAbsent' = 0,
      fwdDone' = if (mode == HardMode) (not(needsForwardProbe(ver, headEnabled, toSeq, gMax)) or gMax >= effTo) else false,
      phase' =
        if (ver == CurrentGsiOnly) ReadyToExecute
        else if (mode == SoftMode) GsiLiveDone
        else GsiDone,
      ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
      initSt' = initSt, st' = st, visible' = visible, failReason' = failReason,
      headSeq' = headSeq, discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
      strongReads' = strongReads, unknownRetries' = unknownRetries,
      caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
      retriedUnknown' = retriedUnknown, usedHeadBound' = usedHeadBound,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
    }
  }

  // Step 1b (SoftMode): GSI catches up on one hidden non-Absent row between the live query and highestSequenceNrUpTo
  action gsiCatchUpBetweenReads: bool = {
    val hiddenPresent = nums.filter(s => st.get(s) != Absent and not(visible.get(s)))
    all {
      phase == GsiLiveDone,
      hiddenPresent.size() > 0,
      nondet s = hiddenPresent.oneOf()
      all {
        visible' = visible.set(s, true),
        ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
        initSt' = initSt, st' = st, phase' = phase, failReason' = failReason,
        gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
        headSeq' = headSeq, discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
        fwdCursor' = fwdCursor, fwdConsecAbsent' = fwdConsecAbsent, fwdDone' = fwdDone,
        strongReads' = strongReads, unknownRetries' = unknownRetries,
        caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
        retriedUnknown' = retriedUnknown, usedHeadBound' = usedHeadBound,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
      }
    }
  }

  // Step 1c (SoftMode): Second GSI query (`highestSequenceNrUpTo`, deleted = None)
  action gsiHighestQuery: bool = all {
    phase == GsiLiveDone,
    val effTo = effectiveTo(toSeq)
    val visInRange = nums.filter(s => s <= effTo and visible.get(s))
    val highestAny = maxOfSet(visInRange)
    val gMax = maxOfSet(gsiObserved.union(if (highestAny > 0) Set(highestAny) else Set()))
    val gMin = if (gsiObserved.size() > 0) minOfSet(gsiObserved) else gMax
    all {
      gsiHighestAny' = highestAny,
      gsiMin' = gMin,
      gsiMax' = gMax,
      fwdCursor' = gMax + 1,
      fwdConsecAbsent' = 0,
      fwdDone' = (not(needsForwardProbe(ver, headEnabled, toSeq, gMax)) or gMax >= effTo),
      phase' = GsiDone,
      ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
      initSt' = initSt, st' = st, visible' = visible, failReason' = failReason,
      gsiObserved' = gsiObserved,
      headSeq' = headSeq, discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
      strongReads' = strongReads, unknownRetries' = unknownRetries,
      caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
      retriedUnknown' = retriedUnknown, usedHeadBound' = usedHeadBound,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
    }
  }

  // Step 2a: Strongly read JournalHead (when headEnabled == true) — succeeds
  action readHeadOk: bool = all {
    phase == GsiDone,
    headEnabled,
    headPresent,
    ver != NoHeadBound,
    val hSeq = trueHeadSeq(st)
    all {
      headSeq' = hSeq,
      usedHeadBound' = true,
      phase' = HeadDone,
      ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
      initSt' = initSt, st' = st, visible' = visible, failReason' = failReason,
      gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
      discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
      fwdCursor' = fwdCursor, fwdConsecAbsent' = fwdConsecAbsent, fwdDone' = fwdDone,
      strongReads' = strongReads, unknownRetries' = unknownRetries,
      caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
      retriedUnknown' = retriedUnknown, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor,
    }
  }

  // Step 2b: JournalHead is absent. Fixed uses the exhaustive tail only inside the small bounded regime;
  // outside it there is no safe upper bound, so discovery fails before mutation. The negative control repeats None -> 0.
  action readHeadMissing: bool = all {
    phase == GsiDone,
    headEnabled,
    not(headPresent),
    ver != NoHeadBound,
    val bounded = toSeq - gsiMax <= TAIL_EXHAUSTIVE_LIMIT
    all {
      headSeq' = if (ver == MissingHeadAsZero) 0 else if (bounded) effectiveTo(toSeq) else headSeq,
      usedHeadBound' = if (ver == MissingHeadAsZero) true else usedHeadBound,
      usedMissingHeadFallback' = if (ver != MissingHeadAsZero and bounded) true else usedMissingHeadFallback,
      phase' = if (ver != MissingHeadAsZero and not(bounded)) Failed else HeadDone,
      failReason' = if (ver != MissingHeadAsZero and not(bounded)) "headMissing" else failReason,
      ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
      initSt' = initSt, st' = st, visible' = visible,
      gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
      discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
      fwdCursor' = fwdCursor, fwdConsecAbsent' = fwdConsecAbsent, fwdDone' = fwdDone,
      strongReads' = strongReads, unknownRetries' = unknownRetries,
      caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
      retriedUnknown' = retriedUnknown, usedForwardProbe' = usedForwardProbe,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor,
    }
  }

  // Step 2c: JournalHead strong read fails (when flaky) -> fail cleanly before any mutation
  action readHeadFail: bool = all {
    phase == GsiDone,
    headEnabled,
    ver != NoHeadBound,
    flaky,
    all {
      phase' = Failed,
      failReason' = "headReadFailed",
      ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
      initSt' = initSt, st' = st, visible' = visible,
      gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
      headSeq' = headSeq, discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
      fwdCursor' = fwdCursor, fwdConsecAbsent' = fwdConsecAbsent, fwdDone' = fwdDone,
      strongReads' = strongReads, unknownRetries' = unknownRetries,
      caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
      retriedUnknown' = retriedUnknown, usedHeadBound' = usedHeadBound,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
    }
  }

  // Step 2c: Skip head read when headEnabled == false (or NoHeadBound mutant)
  action skipHeadRead: bool = all {
    phase == GsiDone,
    not(headEnabled) or ver == NoHeadBound,
    all {
      phase' = HeadDone,
      ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
      initSt' = initSt, st' = st, visible' = visible, failReason' = failReason,
      gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
      headSeq' = headSeq, discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
      fwdCursor' = fwdCursor, fwdConsecAbsent' = fwdConsecAbsent, fwdDone' = fwdDone,
      strongReads' = strongReads, unknownRetries' = unknownRetries,
      caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
      retriedUnknown' = retriedUnknown, usedHeadBound' = usedHeadBound,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
    }
  }

  // Enter probing or proceed directly to execute if nothing to probe
  action beginProbing: bool = all {
    phase == HeadDone,
    val rem = remainingStatic(ver, headEnabled, toSeq, gsiMin, gsiMax, gsiObserved, headSeq, checked, pendingUnknown)
    val hasFwd = forwardProbeActive(ver, headEnabled, toSeq, gsiMax, fwdDone, fwdCursor)
    all {
      phase' = if (rem.size() == 0 and not(hasFwd)) ReadyToExecute else Probing,
      ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
      initSt' = initSt, st' = st, visible' = visible, failReason' = failReason,
      gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
      headSeq' = headSeq, discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
      fwdCursor' = fwdCursor, fwdConsecAbsent' = fwdConsecAbsent, fwdDone' = fwdDone,
      strongReads' = strongReads, unknownRetries' = unknownRetries,
      caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
      retriedUnknown' = retriedUnknown, usedHeadBound' = usedHeadBound,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
    }
  }

  // Step 3a: Strongly read one static target (interior hole, bounded tail, or prefix)
  action probeStatic: bool = {
    val rem = remainingStatic(ver, headEnabled, toSeq, gsiMin, gsiMax, gsiObserved, headSeq, checked, pendingUnknown)
    all {
      phase == Probing,
      rem.size() > 0,
      ver == NoBudgetCap or strongReads < MAX_STRONG_READS,
      nondet s = rem.oneOf()
      nondet isUnknown = (if (flaky) Set(false, true) else Set(false)).oneOf()
      val rowState = st.get(s)
      val foundPresent = not(isUnknown) and rowState != Absent
      val foundLive = foundPresent and rowState == Live
      val isTail = s > gsiMax
      val isHole = gsiMin > 0 and s > gsiMin and s < gsiMax
      val isPrefix = gsiMin > 1 and s < gsiMin
      all {
        strongReads' = strongReads + 1,
        discovered' = if (foundPresent) discovered.union(Set(s)) else discovered,
        checked' =
          if (not(isUnknown) or ver == UnknownAsAbsent) checked.union(Set(s))
          else checked,
        pendingUnknown' =
          if (isUnknown and ver != UnknownAsAbsent) pendingUnknown.union(Set(s))
          else pendingUnknown,
        caughtTailLag' = (caughtTailLag or (foundLive and isTail)),
        caughtHoleLag' = (caughtHoleLag or (foundLive and isHole)),
        caughtPrefixLag' = (caughtPrefixLag or (foundLive and isPrefix)),
        splitGsiCaughtAnchor' = (splitGsiCaughtAnchor or (foundLive and mode == SoftMode and s == gsiHighestAny and not(gsiObserved.contains(s)))),
        ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
        initSt' = initSt, st' = st, visible' = visible, phase' = phase, failReason' = failReason,
        gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
        headSeq' = headSeq, fwdCursor' = fwdCursor, fwdConsecAbsent' = fwdConsecAbsent, fwdDone' = fwdDone,
        unknownRetries' = unknownRetries, retriedUnknown' = retriedUnknown,
        usedHeadBound' = usedHeadBound, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
      }
    }
  }

  // Step 3b: Forward probe step (when headEnabled == false and toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT)
  action probeForward: bool = {
    val rem = remainingStatic(ver, headEnabled, toSeq, gsiMin, gsiMax, gsiObserved, headSeq, checked, pendingUnknown)
    all {
      phase == Probing,
      rem.size() == 0,
      forwardProbeActive(ver, headEnabled, toSeq, gsiMax, fwdDone, fwdCursor),
      not(pendingUnknown.contains(fwdCursor)),
      ver == NoBudgetCap or strongReads < MAX_STRONG_READS,
      nondet isUnknown = (if (flaky) Set(false, true) else Set(false)).oneOf()
      val s = fwdCursor
      val rowState = st.get(s)
      val foundPresent = not(isUnknown) and rowState != Absent
      val foundLive = foundPresent and rowState == Live
      val treatedAbsent = (not(isUnknown) and rowState == Absent) or (isUnknown and ver == UnknownAsAbsent)
      val nextConsec = if (treatedAbsent) fwdConsecAbsent + 1 else 0
      val stopNow = treatedAbsent and nextConsec >= CONSECUTIVE_ABSENT_STOP
      val advanceCursor = not(isUnknown) or ver == UnknownAsAbsent
      all {
        strongReads' = strongReads + 1,
        usedForwardProbe' = true,
        usedMissingHeadFallback' = usedMissingHeadFallback,
        discovered' = if (foundPresent) discovered.union(Set(s)) else discovered,
        checked' = if (advanceCursor) checked.union(Set(s)) else checked,
        pendingUnknown' =
          if (isUnknown and ver != UnknownAsAbsent) pendingUnknown.union(Set(s))
          else pendingUnknown,
        fwdCursor' = if (advanceCursor) s + 1 else s,
        fwdConsecAbsent' = if (advanceCursor) nextConsec else fwdConsecAbsent,
        fwdDone' = (stopNow or (advanceCursor and s >= effectiveTo(toSeq))),
        caughtTailLag' = (caughtTailLag or foundLive),
        ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
        initSt' = initSt, st' = st, visible' = visible, phase' = phase, failReason' = failReason,
        gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
        headSeq' = headSeq, unknownRetries' = unknownRetries,
        caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
        retriedUnknown' = retriedUnknown, usedHeadBound' = usedHeadBound,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor,
      }
    }
  }

  // Step 3c: Retry one pending Unknown sequence number
  action retryUnknown: bool = all {
    phase == Probing,
    pendingUnknown.size() > 0,
    ver == NoBudgetCap or strongReads < MAX_STRONG_READS,
    ver == NoUnknownRetryCap or unknownRetries < MAX_UNKNOWN_RETRIES,
    nondet s = pendingUnknown.oneOf()
    nondet stillUnknown = (if (flaky) Set(false, true) else Set(false)).oneOf()
    val rowState = st.get(s)
    val foundPresent = not(stillUnknown) and rowState != Absent
    val foundLive = foundPresent and rowState == Live
    val isTail = s > gsiMax
    val isHole = gsiMin > 0 and s > gsiMin and s < gsiMax
    val isPrefix = gsiMin > 1 and s < gsiMin
    val isFwdCur = forwardProbeActive(ver, headEnabled, toSeq, gsiMax, fwdDone, fwdCursor) and s == fwdCursor
    val nextConsec = if (not(stillUnknown) and rowState == Absent) fwdConsecAbsent + 1 else 0
    val stopFwd = isFwdCur and not(stillUnknown) and rowState == Absent and nextConsec >= CONSECUTIVE_ABSENT_STOP
    all {
      strongReads' = strongReads + 1,
      unknownRetries' = unknownRetries + 1,
      retriedUnknown' = true,
      discovered' = if (foundPresent) discovered.union(Set(s)) else discovered,
      checked' = if (not(stillUnknown)) checked.union(Set(s)) else checked,
      pendingUnknown' = if (stillUnknown) pendingUnknown else pendingUnknown.exclude(Set(s)),
      fwdCursor' = if (isFwdCur and not(stillUnknown)) s + 1 else fwdCursor,
      fwdConsecAbsent' = if (isFwdCur and not(stillUnknown)) nextConsec else fwdConsecAbsent,
      fwdDone' = if (isFwdCur and not(stillUnknown)) (stopFwd or s >= effectiveTo(toSeq)) else fwdDone,
      caughtTailLag' = (caughtTailLag or (foundLive and isTail)),
      caughtHoleLag' = (caughtHoleLag or (foundLive and isHole)),
      caughtPrefixLag' = (caughtPrefixLag or (foundLive and isPrefix)),
      splitGsiCaughtAnchor' = (splitGsiCaughtAnchor or (foundLive and mode == SoftMode and s == gsiHighestAny and not(gsiObserved.contains(s)))),
      ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
      initSt' = initSt, st' = st, visible' = visible, phase' = phase, failReason' = failReason,
      gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
      headSeq' = headSeq, usedHeadBound' = usedHeadBound, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
    }
  }

  // Step 3d: Probing finishes cleanly when all targets resolved and no pendingUnknown
  action finishProbing: bool = {
    val rem = remainingStatic(ver, headEnabled, toSeq, gsiMin, gsiMax, gsiObserved, headSeq, checked, pendingUnknown)
    val hasFwd = forwardProbeActive(ver, headEnabled, toSeq, gsiMax, fwdDone, fwdCursor)
    all {
      phase == Probing,
      rem.size() == 0,
      not(hasFwd),
      pendingUnknown.size() == 0,
      all {
        phase' = ReadyToExecute,
        ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
        initSt' = initSt, st' = st, visible' = visible, failReason' = failReason,
        gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
        headSeq' = headSeq, discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
        fwdCursor' = fwdCursor, fwdConsecAbsent' = fwdConsecAbsent, fwdDone' = fwdDone,
        strongReads' = strongReads, unknownRetries' = unknownRetries,
        caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
        retriedUnknown' = retriedUnknown, usedHeadBound' = usedHeadBound,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
      }
    }
  }

  // Step 3e: Fail cleanly on Unknown retry cap exhaustion
  action failOnUnknownCap: bool = all {
    phase == Probing,
    ver != NoUnknownRetryCap,
    pendingUnknown.size() > 0,
    unknownRetries >= MAX_UNKNOWN_RETRIES,
    all {
      phase' = Failed,
      failReason' = "unknownCap",
      ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
      initSt' = initSt, st' = st, visible' = visible,
      gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
      headSeq' = headSeq, discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
      fwdCursor' = fwdCursor, fwdConsecAbsent' = fwdConsecAbsent, fwdDone' = fwdDone,
      strongReads' = strongReads, unknownRetries' = unknownRetries,
      caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
      retriedUnknown' = retriedUnknown, usedHeadBound' = usedHeadBound,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
    }
  }

  // Step 3f: Fail cleanly on total strong-read budget cap exhaustion
  action failOnBudgetCap: bool = {
    val rem = remainingStatic(ver, headEnabled, toSeq, gsiMin, gsiMax, gsiObserved, headSeq, checked, pendingUnknown)
    val hasFwd = forwardProbeActive(ver, headEnabled, toSeq, gsiMax, fwdDone, fwdCursor)
    all {
      phase == Probing,
      ver != NoBudgetCap,
      strongReads >= MAX_STRONG_READS,
      rem.size() > 0 or hasFwd or pendingUnknown.size() > 0,
      all {
        phase' = Failed,
        failReason' = "budgetCap",
        ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
        initSt' = initSt, st' = st, visible' = visible,
        gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
        headSeq' = headSeq, discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
        fwdCursor' = fwdCursor, fwdConsecAbsent' = fwdConsecAbsent, fwdDone' = fwdDone,
        strongReads' = strongReads, unknownRetries' = unknownRetries,
        caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
        retriedUnknown' = retriedUnknown, usedHeadBound' = usedHeadBound,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
      }
    }
  }

  // Step 4: Execute deletion (Phase 2)
  action executeDelete: bool = all {
    phase == ReadyToExecute,
    val allCandidates = gsiObserved.union(discovered)
    val nextSt =
      if (mode == SoftMode) {
        nums.mapBy(s =>
          if (allCandidates.contains(s) and st.get(s) == Live) Soft
          else st.get(s)
        )
      } else {
        val eligible = allCandidates.filter(s => isEligibleForHard(st.get(s)))
        val gsiEligible = gsiObserved.filter(s => isEligibleForHard(st.get(s)))
        val chosenHighest =
          if (ver == HardDeleteGsiHighestOnly) maxOfSet(gsiEligible)
          else maxOfSet(eligible)
        if (eligible.size() == 0 or chosenHighest == 0) st
        else nums.mapBy(s =>
          if (s == chosenHighest and isEligibleForHard(st.get(s))) Tombstone
          else if (eligible.contains(s) and s < chosenHighest and isEligibleForHard(st.get(s))) Absent
          else st.get(s)
        )
      }
    all {
      st' = nextSt,
      phase' = Succeeded,
      ver' = ver, mode' = mode, headEnabled' = headEnabled, headPresent' = headPresent, toSeq' = toSeq, flaky' = flaky,
      initSt' = initSt, visible' = visible, failReason' = failReason,
      gsiObserved' = gsiObserved, gsiHighestAny' = gsiHighestAny, gsiMin' = gsiMin, gsiMax' = gsiMax,
      headSeq' = headSeq, discovered' = discovered, checked' = checked, pendingUnknown' = pendingUnknown,
      fwdCursor' = fwdCursor, fwdConsecAbsent' = fwdConsecAbsent, fwdDone' = fwdDone,
      strongReads' = strongReads, unknownRetries' = unknownRetries,
      caughtTailLag' = caughtTailLag, caughtHoleLag' = caughtHoleLag, caughtPrefixLag' = caughtPrefixLag,
      retriedUnknown' = retriedUnknown, usedHeadBound' = usedHeadBound,
      splitGsiCaughtAnchor' = splitGsiCaughtAnchor, usedForwardProbe' = usedForwardProbe, usedMissingHeadFallback' = usedMissingHeadFallback,
    }
  }

  action step: bool = any {
    gsiQuery,
    gsiCatchUpBetweenReads,
    gsiHighestQuery,
    readHeadOk,
    readHeadMissing,
    readHeadFail,
    skipHeadRead,
    beginProbing,
    probeStatic,
    probeForward,
    retryUnknown,
    finishProbing,
    failOnUnknownCap,
    failOnBudgetCap,
    executeDelete,
  }

  // ---- invariants ----

  // I1 (no exclusions on guaranteed regime: headEnabled == true OR toSeq - gsiMax <= TAIL_EXHAUSTIVE_LIMIT):
  // When deleteMessages returns Succeeded, NO Live row <= toSeq remains in the base table.
  val noLaggingLiveMissed: bool =
    phase == Succeeded implies
      nums.forall(s => (s <= toSeq) implies st.get(s) != Live)

  // I1-dense (for headEnabled == false and toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT):
  // Holds whenever there is no multi-Absent gap (>= CONSECUTIVE_ABSENT_STOP) separating gsiMax from a hidden Live row.
  pure def hasWideAbsentGapAfter(m: int -> RowSt, start: int, upper: int): bool =
    nums.exists(a =>
      a >= start and a + 1 <= upper and m.get(a) == Absent and m.get(a + 1) == Absent
      and nums.exists(b => b > a + 1 and b <= upper and m.get(b) == Live)
    )

  pure def hasWideAbsentGapForHardAfter(m: int -> RowSt, start: int, upper: int): bool =
    nums.exists(a =>
      a >= start and a + 1 <= upper and m.get(a) == Absent and m.get(a + 1) == Absent
      and nums.exists(b => b > a + 1 and b <= upper and isEligibleForHard(m.get(b)))
    )

  val noLaggingLiveMissedDense: bool =
    (phase == Succeeded and not(not(headEnabled) and (toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT) and hasWideAbsentGapAfter(initSt, gsiMax + 1, effectiveTo(toSeq)))) implies
      nums.forall(s => (s <= toSeq) implies st.get(s) != Live)

  // I2 (no exclusions on HardMode in guaranteed regime):
  // On hard delete Succeeded, if any eligible (Live or Tombstone) row existed in 1..toSeq,
  // the true highest such row H is now Tombstone and every lower eligible row is now Absent.
  val tombstoneAtTrueHighest: bool =
    (phase == Succeeded and mode == HardMode) implies {
      val initEligible = nums.filter(s => s <= toSeq and isEligibleForHard(initSt.get(s)))
      if (initEligible.size() == 0) st == initSt
      else {
        val trueHigh = maxOfSet(initEligible)
        st.get(trueHigh) == Tombstone
          and initEligible.forall(s => (s < trueHigh) implies st.get(s) == Absent)
      }
    }

  // I2-dense (for HardMode across all toSeq including headEnabled == false and toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT):
  val tombstoneAtTrueHighestDense: bool =
    (phase == Succeeded and mode == HardMode and not(not(headEnabled) and (toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT) and hasWideAbsentGapForHardAfter(initSt, gsiMax + 1, effectiveTo(toSeq)))) implies {
      val initEligible = nums.filter(s => s <= toSeq and isEligibleForHard(initSt.get(s)))
      if (initEligible.size() == 0) st == initSt
      else {
        val trueHigh = maxOfSet(initEligible)
        st.get(trueHigh) == Tombstone
          and initEligible.forall(s => (s < trueHigh) implies st.get(s) == Absent)
      }
    }

  // I3 (no exclusions): Soft rows (body-carrying soft-deleted rows) and rows > toSeq are never harmed.
  val softBodyAndRangePreserved: bool =
    nums.forall(s =>
      (initSt.get(s) == Soft implies st.get(s) == Soft)
      and (s > toSeq implies st.get(s) == initSt.get(s))
      and (mode == SoftMode implies (initSt.get(s) == Live implies (st.get(s) == Live or st.get(s) == Soft)))
    )

  // I4 (no exclusions): Never succeed with unresolved Unknown strong reads.
  val noUnresolvedUnknownOnSuccess: bool =
    phase == Succeeded implies pendingUnknown.size() == 0

  // I5 (no exclusions): Discovery failure never mutates the base table.
  val noMutationOnDiscoveryFailure: bool =
    phase == Failed implies st == initSt

  // I6 (no exclusions): Strong reads never exceed MAX_STRONG_READS.
  val boundedStrongReads: bool =
    strongReads <= MAX_STRONG_READS

  // I7 (no exclusions): Unknown retries never exceed MAX_UNKNOWN_RETRIES.
  val boundedUnknownRetries: bool =
    unknownRetries <= MAX_UNKNOWN_RETRIES

  // ---- witnesses ----

  val wSoftSucceeded: bool =
    phase == Succeeded and mode == SoftMode

  val wSoftCaughtTailLag: bool =
    phase == Succeeded and mode == SoftMode and caughtTailLag

  val wSoftCaughtHoleLag: bool =
    phase == Succeeded and mode == SoftMode and caughtHoleLag

  val wSoftCaughtPrefixLag: bool =
    phase == Succeeded and mode == SoftMode and caughtPrefixLag

  val wSoftEmptyGsiCaughtLag: bool =
    phase == Succeeded and mode == SoftMode and gsiObserved.size() == 0 and caughtTailLag

  val wHardSucceeded: bool =
    phase == Succeeded and mode == HardMode

  val wHardCaughtTailLag: bool =
    phase == Succeeded and mode == HardMode and caughtTailLag

  val wHardCaughtHoleLag: bool =
    phase == Succeeded and mode == HardMode and caughtHoleLag

  val wHardPreservedSoft: bool =
    phase == Succeeded and mode == HardMode and nums.exists(s => s <= toSeq and initSt.get(s) == Soft and st.get(s) == Soft)

  val wHeadBoundUsed: bool =
    phase == Succeeded and headEnabled and toSeq == UNBOUNDED and usedHeadBound and caughtTailLag

  val wForwardProbeUsed: bool =
    phase == Succeeded and not(headEnabled) and (toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT) and usedForwardProbe and caughtTailLag

  val wFiniteForwardProbeUsed: bool =
    phase == Succeeded and not(headEnabled) and toSeq <= LONG_FINITE and (toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT) and usedForwardProbe and caughtTailLag

  val wUnknownRetriedAndRecovered: bool =
    phase == Succeeded and retriedUnknown

  val wFailedOnUnknownCap: bool =
    phase == Failed and failReason == "unknownCap"

  val wFailedOnBudgetCap: bool =
    phase == Failed and failReason == "budgetCap"

  val wFailedOnHeadRead: bool =
    phase == Failed and failReason == "headReadFailed"

  val wMissingHeadFallbackUsed: bool =
    phase == Succeeded and headEnabled and not(headPresent) and usedMissingHeadFallback and caughtTailLag

  val wFailedOnMissingHead: bool =
    phase == Failed and failReason == "headMissing"

  val wSplitGsiReadCaughtAnchor: bool =
    phase == Succeeded and mode == SoftMode and splitGsiCaughtAnchor
}
