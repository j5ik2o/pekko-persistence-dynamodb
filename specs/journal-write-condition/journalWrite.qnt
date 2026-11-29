// -*- mode: Bluespec; -*-
/**
 * The journal write of one persistence id with the JournalHead disabled (#1026): a recovery reads the
 * highest sequence number from the index, which can lag (or a DAX query cache can keep an old answer),
 * and one `asyncWriteMessages` call writes the next numbers. The model compares the release on main
 * (`Old`) with the design of #1026 (`NewOn`, and `NewOff` for the branch D-off with the setting off),
 * and with mutants that each drop one part of the design, so that every invariant is broken by some
 * version (docs/design/journal-write-condition-quint.md, "Quint の採る前の確かめ").
 *
 * What a version decides (design 4.1):
 *  - the condition of the PutItem of a new event: `sameRowOrNone` (Old, NewOff) or
 *    `attribute_not_exists(pkey)` (the others);
 *  - (a-3) one call is one write (one unit), or each AtomicWrite is its own write (Old, CondOnly);
 *  - (a-3b) every row's result is a value and the call settles only after all of them, undoing the rows
 *    `Written`, `AlreadyWritten`, `Failed` and `Unread` (all but Old and NoSettle). Without it the first
 *    `Failed` row completes the call at once, without an undo, and a rejection undoes only `Written` rows;
 *  - the classification of a rejected row by a strongly consistent GetItem; the mark of the call
 *    (`write-token`, W-T) tells the call's own row from another one.
 *
 * One key per sequence number: the key of p@s is `s` (the built-in resolvers are injective in the
 * sequence number, design 1.1 (a-1) and P7b, which this model takes as given). A row of another
 * persistence id can hold a key (#1009). Rows written before the model starts have the token 0.
 */
module journalWrite {
  // ---- types

  type Ver =
    | Old           // main (and 1.4.0): sameRowOrNone, one write per AtomicWrite, no settle, an undo blind to deleted
    | NewOff        // D-off with the setting off: sameRowOrNone, (a-3), (a-3b)
    | NewOn         // D-on (and D-off with the setting on): attribute_not_exists(pkey), (a-3), (a-3b)
    | CondOnly      // mutant: NewOn without (a-3)
    | NoSettle      // mutant: NewOn without (a-3b)
    | NoUnreadUndo  // mutant: NewOn that does not undo an Unread row
    | MarkBlind     // mutant: NewOn that tells rows apart only by id, number and deleted (W-S on a row of U*)
    | RejectAll     // broken: a condition that rejects even an empty key
    | SkipUndoOnLate // mutant (review e): NewOn that skips the undo of a call in which a PutItem timed out
    | NoUndoTimedOut // mutant (review of #1055, 1): NewOn that leaves the rows that timed out out of the undo
    | UndoIgnoresDeleted // mutant: NewOn whose undo leaves out `deleted = false` and deletes a soft deleted row

  type Shape = PerRow | OneAW   // each row its own AtomicWrite, or all rows of the call in one

  type Outcome =
    | Pending         // the PutItem has no result yet
    | Lost            // the PutItem landed, its response was lost; a resend follows (or gives up)
    | Written
    | Rejected        // the condition refused it; not classified yet
    | AlreadyWritten  // classified: the key holds this call's own row (a resend after a lost response)
    | Taken           // classified: the key holds another row or none (SameEvent, OtherId, Vanished)
    | Unread          // the GetItem after the rejection failed
    | Failed          // a failure other than the condition

  type Report = Running | Succeeded | FailedCall | Crashed

  type Row = { pid: str, seq: int, token: int, deleted: bool }
  type Table = int -> Row

  type Call = {
    node: str,
    ver: Ver,
    seqs: Set[int],
    unitOf: int -> int,    // the unit (write) of each row, named by its lowest sequence number
    out: int -> Outcome,
    finished: Set[int],    // the units that finished
    report: Report,
    faulty: bool,          // the call went through writeTimedOut, undoFails or crashBeforeUndo (F_late, F_undo, F_crash)
    timedOut: Set[int],    // the rows whose PutItem timed out on the client (F_late)
    landedAfter: Set[int], // the rows of `timedOut` whose PutItem reached the table after their unit finished
    undoBroken: bool,      // the undo did not run to its end: undoFails or crashBeforeUndo (F_undo, F_crash)
    undone: Set[int],      // the rows that an undo of the call deleted (a ghost, for the witnesses)
    softDeleted: Set[int], // the rows of the call that a soft delete marked `deleted` in place (a ghost)
    overlaps: Set[int],    // the calls that were running when this one began (a ghost, for wConcurrentSameSeq)
  }

  type Held = Empty | Holds(Row)
  /** A refused PutItem: the call `by`, the number, and what its key held. */
  type Rejection = { by: int, seq: int, held: Held }

  // ---- constants

  pure val P = "p"
  pure val Q = "q"
  pure val NODES = Set("A", "B")
  pure val MAX_SEQ = 5
  pure val SEQS = 1.to(MAX_SEQ)
  pure val MAX_CALLS = 3
  pure val TOKENS = 1.to(MAX_CALLS)
  pure val SIZES = 1.to(3)
  pure val SHAPES = Set(PerRow, OneAW)
  /** The events p@1 and p@2, which node A wrote before (the report of 2026-11-28 wrote e1..e10). */
  pure val H = 2

  // ---- state

  var table: Table
  var initTable: Table
  /** The highest sequence numbers that the index showed before and a lagging read can still return. */
  var idxHist: Set[int]
  /** DAX: the highest number that the query cache keeps returning (-1: no cache entry). */
  var stuck: int
  var dax: bool
  var nodeVer: str -> Ver
  var calls: int -> Call
  /** The token of the node's running call (0: none). */
  var active: str -> int
  var nextToken: int
  /** PutItems that failed on the client (a timeout) and still reach the table later (F_late). */
  var late: Set[(int, int)]
  // ghosts, for the invariants and the witnesses
  var replaced: Set[(Row, Row)]
  var rejections: Set[Rejection]
  var fired: Set[str]
  /** The rows that a recovery saw and that an undo deleted afterwards (F_window). */
  var seenThenUndone: Set[(int, int)]
  var seenRows: Set[(int, int)]

  // ---- functional layer

  pure def has(m: a -> b, k: a): bool = m.keys().contains(k)
  pure def mapRemove(m: int -> Row, k: int): int -> Row = m.keys().exclude(Set(k)).mapBy(x => m.get(x))

  pure def isNewCond(v: Ver): bool = not(v == Old or v == NewOff)
  pure def oneUnit(v: Ver): bool = not(v == Old or v == CondOnly)
  pure def settles(v: Ver): bool = not(v == Old or v == NoSettle)

  /** Whether the PutItem of a new event `r` passes the condition of version `v` on table `t`. */
  pure def passes(v: Ver, t: Table, r: Row): bool =
    if (v == RejectAll) false
    else if (isNewCond(v)) not(t.has(r.seq))
    else not(t.has(r.seq)) or t.get(r.seq).pid == r.pid

  pure def maxP(t: Table): int =
    t.keys().fold(0, (a, k) => if (t.get(k).pid == P and t.get(k).seq > a) t.get(k).seq else a)

  pure def lowest(xs: Set[int]): int = xs.fold(MAX_SEQ + 1, (a, x) => if (x < a) x else a)

  /** The unit of each row: one unit for the call, or one per row (the AtomicWrites of PerRow). The units are
    * named by an int, not kept as a Set[Set[int]]: with the Rust evaluator of quint 0.32.0, a set of sets that
    * holds a set made by `to()` did not contain the equal literal set (`contains` and `==` were false,
    * `exists(x => x == u)` was true). */
  pure def unitsOf(v: Ver, shape: Shape, seqs: Set[int]): int -> int =
    if (oneUnit(v) or shape == OneAW) seqs.mapBy(_ => lowest(seqs)) else seqs.mapBy(s => s)

  pure def unitIds(c: Call): Set[int] = c.seqs.map(s => c.unitOf.get(s))
  pure def rowsOf(c: Call, u: int): Set[int] = c.seqs.filter(s => c.unitOf.get(s) == u)

  pure def isFinal(o: Outcome): bool = o == Written or o == AlreadyWritten or o == Taken or o == Unread or o == Failed

  /** The unit can finish: every row has a result that the version waits for. */
  pure def unitReady(c: Call, u: int): bool = and {
    unitIds(c).contains(u),
    not(c.finished.contains(u)),
    if (settles(c.ver)) rowsOf(c, u).forall(s => isFinal(c.out.get(s)))
    else rowsOf(c, u).forall(s => c.out.get(s) == Written or c.out.get(s) == Rejected),
  }

  pure def unitOk(c: Call, u: int): bool =
    if (settles(c.ver)) rowsOf(c, u).forall(s => c.out.get(s) == Written or c.out.get(s) == AlreadyWritten)
    else rowsOf(c, u).forall(s => c.out.get(s) != Rejected)

  /** The rows of a failed unit that the undo tries (J1, reason 4; S2). Old and NoSettle undo `Written` only. */
  pure def undoSet(c: Call, u: int): Set[int] =
    if (not(settles(c.ver))) rowsOf(c, u).filter(s => c.out.get(s) == Written)
    else rowsOf(c, u).filter(s => {
      val o = c.out.get(s)
      or {
        o == Written, o == AlreadyWritten, o == Unread and c.ver != NoUnreadUndo,
        o == Failed and not(c.ver == NoUndoTimedOut and c.timedOut.contains(s)),
      }
    })

  /** The undo: a conditional DeleteItem per row, which deletes only a live row with the call's mark
    * (`write-token = :t AND deleted = false`). MarkBlind compares id, number and deleted only (W-S, where a row of
    * U* has the same bytes and ordering). UndoIgnoresDeleted leaves out `deleted = false`. Old has no
    * `deleted = false` either: the undo of main compares id, number and `message` (its mark), and a soft delete keeps
    * `message`. */
  pure def undoRows(t: Table, c: Call, token: int, rows: Set[int]): Table =
    rows.fold(t, (acc, s) =>
      if (acc.has(s) and acc.get(s).pid == P and (not(acc.get(s).deleted) or c.ver == Old or c.ver == UndoIgnoresDeleted)
          and (acc.get(s).token == token or c.ver == MarkBlind)) acc.mapRemove(s)
      else acc)

  /** The classification of a rejected row (Q1..Q5 folded into AlreadyWritten / Taken). */
  pure def classifyRow(v: Ver, t: Table, token: int, s: int): Outcome =
    if (t.has(s) and t.get(s).pid == P and t.get(s).seq == s and not(t.get(s).deleted)
        and (t.get(s).token == token or v == MarkBlind)) AlreadyWritten
    else Taken

  /** Put `r` into the table and record a replaced row (I1 broken) when the key held a different row. */
  pure def replacedBy(t: Table, r: Row): Set[(Row, Row)] =
    if (t.has(r.seq) and t.get(r.seq) != r) Set((t.get(r.seq), r)) else Set()

  pure def heldAt(t: Table, s: int): Held = if (t.has(s)) Holds(t.get(s)) else Empty

  /** A row gets a result. Without (a-3b) a Failed row completes the unit and the call at once (no undo). */
  pure def withOutcome(c: Call, s: int, o: Outcome): Call = {
    val c1 = { ...c, out: c.out.set(s, o) }
    if (o == Failed and not(settles(c.ver)))
      { ...c1, finished: c1.finished.union(Set(c1.unitOf.get(s))),
               report: if (c1.report == Running) FailedCall else c1.report }
    else c1
  }

  /** The report after unit `u` finished with `ok` (Future.traverse fails at the first failed unit). */
  pure def afterFinish(c: Call, u: int, ok: bool): Call = {
    val c1 = { ...c, finished: c.finished.union(Set(u)) }
    if (c1.report != Running) c1
    else if (not(ok)) { ...c1, report: FailedCall }
    else if (unitIds(c1).forall(x => c1.finished.contains(x))) { ...c1, report: Succeeded }
    else c1
  }

  // ---- actions

  /** Every variable but those named, unchanged. */
  action keepGhosts = all {
    replaced' = replaced, rejections' = rejections, seenThenUndone' = seenThenUndone, seenRows' = seenRows,
  }

  action initWith(vers: str -> Ver, t: Table, hist: Set[int], withDax: bool): bool = all {
    table' = t, initTable' = t, idxHist' = hist, stuck' = -1, dax' = withDax, nodeVer' = vers,
    calls' = Map(), active' = NODES.mapBy(_ => 0), nextToken' = 1, late' = Set(),
    replaced' = Set(), rejections' = Set(), fired' = Set(), seenThenUndone' = Set(), seenRows' = Set(),
  }

  pure def row(pid: str, s: int, deleted: bool): Row = { pid: pid, seq: s, token: 0, deleted: deleted }
  /** p@1 and p@2, the second possibly soft deleted, and possibly a row of another id under the key of p@4. */
  pure val START: Table = Map(1 -> row(P, 1, false), 2 -> row(P, 2, false))
  pure val START_SOFT: Table = START.put(2, row(P, 2, true))
  pure val START_SHARED: Table = START.put(4, row(Q, 4, false))
  pure val STARTS: Set[Table] = Set(START, START_SOFT, START_SHARED)

  /** Any of the starts; the index has caught up (`Set()`) or still shows only p@1 (the report: 10 read as 9). */
  action initVers(vs: Set[Ver]): bool = {
    nondet a = vs.oneOf()
    nondet b = vs.oneOf()
    nondet t = STARTS.oneOf()
    nondet stale = Set(true, false).oneOf()
    nondet withDax = Set(true, false).oneOf()
    initWith(Map("A" -> a, "B" -> b), t, if (stale) Set(H - 1) else Set(), withDax)
  }
  action init = initVers(Set(NewOn))
  action initOld = initVers(Set(Old))
  action initNewOff = initVers(Set(NewOff))
  action initCondOnly = initVers(Set(CondOnly))
  action initNoSettle = initVers(Set(NoSettle))
  action initNoUnreadUndo = initVers(Set(NoUnreadUndo))
  action initMarkBlind = initVers(Set(MarkBlind))
  action initRejectAll = initVers(Set(RejectAll))
  action initSkipUndoOnLate = initVers(Set(SkipUndoOnLate))
  action initNoUndoTimedOut = initVers(Set(NoUndoTimedOut))
  action initUndoIgnoresDeleted = initVers(Set(UndoIgnoresDeleted))
  /** A rolling upgrade: one node runs main, the other the fix. */
  action initMixed = {
    nondet oldNode = NODES.oneOf()
    nondet t = STARTS.oneOf()
    nondet stale = Set(true, false).oneOf()
    nondet withDax = Set(true, false).oneOf()
    initWith(NODES.mapBy(n => if (n == oldNode) Old else NewOn), t, if (stale) Set(H - 1) else Set(), withDax)
  }

  /** What a recovery of node `n` can read as the highest number: the cached answer, or the index. */
  val views: Set[int] = if (stuck >= 0) Set(stuck) else idxHist.union(Set(maxP(table)))

  /**
   * Node `n` recovers, reads `m` as the highest number, and calls asyncWriteMessages with p@m+1 .. p@m+count.
   * The node has no call in flight (`writeInProgress` makes a recovery on the same node wait for it).
   */
  action beginCallAt(n: str, m: int, count: int, shape: Shape): bool = {
    val v = nodeVer.get(n)
    val seqs = (m + 1).to(m + count)
    val t = nextToken
    all {
      active.get(n) == 0,
      nextToken <= MAX_CALLS,
      views.contains(m),
      m + count <= MAX_SEQ,
      calls' = calls.put(t, {
        node: n, ver: v, seqs: seqs, unitOf: unitsOf(v, shape, seqs), out: seqs.mapBy(_ => Pending),
        finished: Set(), report: Running, faulty: false, timedOut: Set(), landedAfter: Set(), undoBroken: false,
        undone: Set(), softDeleted: Set(),
        overlaps: calls.keys().filter(x => calls.get(x).report == Running),
      }),
      active' = active.set(n, t),
      nextToken' = t + 1,
      stuck' = if (dax and stuck < 0) m else stuck,
      seenRows' = seenRows.union(table.keys().filter(k => table.get(k).pid == P and k <= m and table.get(k).token != 0)
                                   .map(k => (table.get(k).token, k))),
      fired' = fired.union(Set(if (count > 1) "beginCallMany" else "beginCall")),
      table' = table, initTable' = initTable, idxHist' = idxHist, dax' = dax, nodeVer' = nodeVer, late' = late,
      replaced' = replaced, rejections' = rejections, seenThenUndone' = seenThenUndone,
    }
  }

  action beginCall(n: str): bool = {
    nondet m = views.oneOf()
    nondet count = SIZES.oneOf()
    nondet shape = SHAPES.oneOf()
    beginCallAt(n, m, count, shape)
  }

  /** The row s of call t, as its PutItem writes it (a new event, deleted = false, with the call's mark). */
  def rowOf(t: int, s: int): Row = { pid: P, seq: s, token: t, deleted: false }

  /**
   * The running call of each node after call `t` became `c1`: the node is free again only when `t` is its running
   * call. A call that reported already can still get results (Old, NoSettle, CondOnly) after the node began the next.
   */
  def freedBy(t: int, c1: Call): str -> int =
    if (c1.report != Running and active.get(c1.node) == t) active.set(c1.node, 0) else active

  /** A PutItem changes the table (or not) and the row gets outcome `o`. */
  action putResult(t: int, s: int, newTable: Table, o: Outcome, name: str): bool = {
    val c = calls.get(t)
    val c1 = withOutcome(c, s, o)
    all {
      table' = newTable,
      calls' = calls.set(t, c1),
      active' = freedBy(t, c1),
      idxHist' = if (newTable != table) idxHist.union(Set(maxP(table))) else idxHist,
      fired' = fired.union(Set(name)),
      initTable' = initTable, stuck' = stuck, dax' = dax, nodeVer' = nodeVer, nextToken' = nextToken,
    }
  }

  /** The PutItem of p@s reaches DynamoDB and the application gets its result. */
  action writeLanded(t: int, s: int): bool = all {
    calls.has(t), calls.get(t).seqs.contains(s), calls.get(t).out.get(s) == Pending,
    val v = calls.get(t).ver
    val r = rowOf(t, s)
    if (passes(v, table, r)) all {
      putResult(t, s, table.put(s, r), Written, "writeLanded"),
      replaced' = replaced.union(replacedBy(table, r)),
      rejections' = rejections, late' = late, seenThenUndone' = seenThenUndone, seenRows' = seenRows,
    } else all {
      putResult(t, s, table, Rejected, "writeRejected"),
      rejections' = rejections.union(Set({ by: t, seq: s, held: heldAt(table, s) })),
      replaced' = replaced, late' = late, seenThenUndone' = seenThenUndone, seenRows' = seenRows,
    },
  }

  /** The PutItem lands, but the application gets a failure (a lost response with no resend left). */
  action writeLandedButFailed(t: int, s: int): bool = all {
    calls.has(t), calls.get(t).seqs.contains(s), calls.get(t).out.get(s) == Pending,
    passes(calls.get(t).ver, table, rowOf(t, s)),
    putResult(t, s, table.put(s, rowOf(t, s)), Failed, "writeLandedButFailed"),
    replaced' = replaced.union(replacedBy(table, rowOf(t, s))),
    rejections' = rejections, late' = late, seenThenUndone' = seenThenUndone, seenRows' = seenRows,
  }

  /** The PutItem fails without reaching the table (ValidationException, throttling past maxRestarts). */
  action writeFailed(t: int, s: int): bool = all {
    calls.has(t), calls.get(t).seqs.contains(s), calls.get(t).out.get(s) == Pending,
    putResult(t, s, table, Failed, "writeFailed"),
    keepGhosts, late' = late,
  }

  /** The PutItem times out on the client and reaches the table later (F_late). */
  action writeTimedOut(t: int, s: int): bool = all {
    calls.has(t), calls.get(t).seqs.contains(s), calls.get(t).out.get(s) == Pending,
    val c = withOutcome(calls.get(t), s, Failed)
    all {
      calls' = calls.set(t, { ...c, faulty: true, timedOut: c.timedOut.union(Set(s)) }),
      active' = freedBy(t, c),
      late' = late.union(Set((t, s))),
      fired' = fired.union(Set("writeTimedOut")),
      table' = table, initTable' = initTable, idxHist' = idxHist, stuck' = stuck, dax' = dax, nodeVer' = nodeVer,
      nextToken' = nextToken, keepGhosts,
    },
  }

  /**
   * The late PutItem reaches the table, with the condition of its version; nobody sees its result. A row that lands
   * after its unit finished comes after the undo and stays (J1'); one that lands before is in the table for the undo.
   */
  action lateLand(t: int, s: int): bool = all {
    late.contains((t, s)),
    val c = calls.get(t)
    val r = rowOf(t, s)
    val pass = passes(c.ver, table, r)
    val newTable = if (pass) table.put(s, r) else table
    val after = pass and c.finished.contains(c.unitOf.get(s))
    all {
      table' = newTable,
      replaced' = if (pass) replaced.union(replacedBy(table, r)) else replaced,
      late' = late.exclude(Set((t, s))),
      idxHist' = if (newTable != table) idxHist.union(Set(maxP(table))) else idxHist,
      fired' = fired.union(Set(if (c.report != Running) "lateLandAfterFinish" else "lateLand")),
      calls' = if (after) calls.set(t, { ...c, landedAfter: c.landedAfter.union(Set(s)) }) else calls,
      active' = active, initTable' = initTable, stuck' = stuck, dax' = dax, nodeVer' = nodeVer,
      nextToken' = nextToken, rejections' = rejections, seenThenUndone' = seenThenUndone, seenRows' = seenRows,
    },
  }

  /** The PutItem lands and its response is lost; the RestartSource or the SDK sends the same request again. */
  action responseLost(t: int, s: int): bool = all {
    calls.has(t), calls.get(t).seqs.contains(s), calls.get(t).out.get(s) == Pending,
    passes(calls.get(t).ver, table, rowOf(t, s)),
    putResult(t, s, table.put(s, rowOf(t, s)), Lost, "responseLost"),
    replaced' = replaced.union(replacedBy(table, rowOf(t, s))),
    rejections' = rejections, late' = late, seenThenUndone' = seenThenUndone, seenRows' = seenRows,
  }

  /** The resend: the same row with the same mark, under the condition of the version. */
  action retryWrite(t: int, s: int): bool = all {
    calls.has(t), calls.get(t).seqs.contains(s), calls.get(t).out.get(s) == Lost,
    val r = rowOf(t, s)
    if (passes(calls.get(t).ver, table, r)) all {
      putResult(t, s, table.put(s, r), Written, "retryWritten"),
      replaced' = replaced.union(replacedBy(table, r)),
      rejections' = rejections, late' = late, seenThenUndone' = seenThenUndone, seenRows' = seenRows,
    } else all {
      putResult(t, s, table, Rejected, "retryRejected"),
      rejections' = rejections.union(Set({ by: t, seq: s, held: heldAt(table, s) })),
      replaced' = replaced, late' = late, seenThenUndone' = seenThenUndone, seenRows' = seenRows,
    },
  }

  /** The resends run out (P10b): the row is Failed although it is in the table. */
  action lostGivesUp(t: int, s: int): bool = all {
    calls.has(t), calls.get(t).seqs.contains(s), calls.get(t).out.get(s) == Lost,
    putResult(t, s, table, Failed, "lostGivesUp"),
    keepGhosts, late' = late,
  }

  /** The strongly consistent GetItem after a rejection (only the versions with the classification). */
  action classify(t: int, s: int): bool = all {
    calls.has(t), calls.get(t).seqs.contains(s), calls.get(t).out.get(s) == Rejected, settles(calls.get(t).ver),
    val o = classifyRow(calls.get(t).ver, table, t, s)
    putResult(t, s, table, o, if (o == AlreadyWritten) "classifyAlreadyWritten" else "classifyTaken"),
    keepGhosts, late' = late,
  }

  /** The GetItem after a rejection fails: the row is Unread. */
  action classifyFails(t: int, s: int): bool = all {
    calls.has(t), calls.get(t).seqs.contains(s), calls.get(t).out.get(s) == Rejected, settles(calls.get(t).ver),
    putResult(t, s, table, Unread, "classifyFails"),
    keepGhosts, late' = late,
  }

  /** Unit `u` finishes: success, or the undo of `undoSet` and a failure. `undo` false: the undo fails (F_undo). */
  action finishWith(t: int, u: int, undo: bool): bool = all {
    calls.has(t), calls.get(t).report != Crashed, unitReady(calls.get(t), u),
    val c = calls.get(t)
    val ok = unitOk(c, u)
    val rows = if (ok or not(undo) or (c.ver == SkipUndoOnLate and c.timedOut != Set())) Set() else undoSet(c, u)
    val newTable = undoRows(table, c, t, rows)
    val c1 = { ...afterFinish(c, u, ok), faulty: c.faulty or (not(ok) and not(undo)),
               undoBroken: c.undoBroken or (not(ok) and not(undo)),
               undone: c.undone.union(table.keys().filter(k => not(newTable.has(k)))) }
    all {
      not(undo) implies not(ok),
      table' = newTable,
      calls' = calls.set(t, c1),
      active' = freedBy(t, c1),
      idxHist' = if (newTable != table) idxHist.union(Set(maxP(table))) else idxHist,
      seenThenUndone' = seenThenUndone.union(seenRows.filter(x => x._1 == t and table.has(x._2) and not(newTable.has(x._2)))),
      fired' = fired.union(Set(
        if (ok) "finishOk" else if (not(undo)) "undoFails" else if (newTable != table) "finishUndid" else "finishFail"))
        .union(if (rows.exists(s => newTable.has(s) and newTable.get(s).token == t and newTable.get(s).deleted))
                 Set("undoKeptSoftDeleted") else Set()),
      initTable' = initTable, stuck' = stuck, dax' = dax, nodeVer' = nodeVer, nextToken' = nextToken, late' = late,
      replaced' = replaced, rejections' = rejections, seenRows' = seenRows,
    },
  }
  action finishUnit(t: int, u: int): bool = finishWith(t, u, true)
  action undoFails(t: int, u: int): bool = finishWith(t, u, false)

  /** The node stops between the PutItems and the undo (F_crash): no report, no undo. */
  action crashBeforeUndo(t: int): bool = all {
    calls.has(t), calls.get(t).report == Running,
    unitIds(calls.get(t)).forall(u => calls.get(t).finished.contains(u) or unitReady(calls.get(t), u)),
    unitIds(calls.get(t)).exists(u => unitReady(calls.get(t), u) and not(unitOk(calls.get(t), u))),
    calls' = calls.set(t, { ...calls.get(t), report: Crashed, faulty: true, undoBroken: true }),
    active' = active.set(calls.get(t).node, 0),
    fired' = fired.union(Set("crashBeforeUndo")),
    table' = table, initTable' = initTable, idxHist' = idxHist, stuck' = stuck, dax' = dax, nodeVer' = nodeVer,
    nextToken' = nextToken, late' = late, keepGhosts,
  }

  /**
   * A soft delete of p@s in place (`softDeleteInPlace`, the UpdateItem `SET deleted = true` of an id with an old
   * key): the row keeps its mark. The highest number does not change, because its read counts deleted rows. Once per
   * trace: with no bound it marks most rows of a trace, and the mutants that leave a live row (NoUnreadUndo) were
   * no longer found in 3000 traces.
   */
  action softDeleteInPlace(s: int): bool = all {
    not(fired.contains("softDeleteInPlace")),
    table.has(s), table.get(s).pid == P, not(table.get(s).deleted),
    val r = table.get(s)
    all {
      table' = table.set(s, { ...r, deleted: true }),
      calls' = if (calls.has(r.token)) calls.set(r.token, { ...calls.get(r.token),
                 softDeleted: calls.get(r.token).softDeleted.union(Set(s)) }) else calls,
      fired' = fired.union(Set("softDeleteInPlace")),
      initTable' = initTable, idxHist' = idxHist, stuck' = stuck, dax' = dax, nodeVer' = nodeVer, active' = active,
      nextToken' = nextToken, late' = late, keepGhosts,
    },
  }

  /** The index catches up: a read returns the table's highest number. */
  action catchUp = all {
    idxHist != Set(),
    idxHist' = Set(),
    fired' = fired.union(Set("catchUp")),
    table' = table, initTable' = initTable, stuck' = stuck, dax' = dax, nodeVer' = nodeVer, calls' = calls,
    active' = active, nextToken' = nextToken, late' = late, keepGhosts,
  }

  /** The DAX query cache entry expires (query-ttl-millis). */
  action expireStuck = all {
    stuck >= 0,
    stuck' = -1,
    fired' = fired.union(Set("expireStuck")),
    table' = table, initTable' = initTable, idxHist' = idxHist, dax' = dax, nodeVer' = nodeVer, calls' = calls,
    active' = active, nextToken' = nextToken, late' = late, keepGhosts,
  }

  action step = {
    nondet n = NODES.oneOf()
    nondet t = TOKENS.oneOf()
    nondet s = SEQS.oneOf()
    nondet late1 = late.union(Set((0, 0))).oneOf()
    any {
      beginCall(n),
      writeLanded(t, s), writeLanded(t, s), writeLanded(t, s),
      writeLandedButFailed(t, s),
      writeFailed(t, s),
      writeTimedOut(t, s),
      lateLand(late1._1, late1._2),
      responseLost(t, s),
      retryWrite(t, s),
      lostGivesUp(t, s),
      classify(t, s), classify(t, s),
      classifyFails(t, s),
      finishUnit(t, s), finishUnit(t, s),
      undoFails(t, s),
      crashBeforeUndo(t),
      softDeleteInPlace(s),
      catchUp,
      expireStuck,
    }
  }

  // ---- invariants

  /** I1 (noOverwrite): no PutItem of a new event changed a row that its key held. */
  val noOverwrite: bool = replaced == Set()

  /**
   * The rows that are settled stay: every row of the start, and every row of a call that reported success
   * (J1 (i)), is in the table with its own contents (a soft delete may set `deleted`). It bounds the undo from
   * above: no undo deletes a row that is not the call's own.
   */
  val noLossAcked: bool = and {
    initTable.keys().forall(k => table.has(k) and
      (table.get(k) == initTable.get(k) or table.get(k) == { ...initTable.get(k), deleted: true })),
    calls.keys().forall(t => calls.get(t).report == Succeeded implies
      calls.get(t).seqs.forall(s => table.has(s) and table.get(s).token == t)),
  }

  /** I2 + rejectOnlyOnTaken: a rejection happens only when the key holds a row: the same event, or another id's. */
  val rejectOnlyOnTaken: bool = rejections.forall(r => match r.held {
    | Empty => false
    | Holds(x) => x.pid != P or x.seq == r.seq
  })

  /** A live row of call `t` (a row that a soft delete marked `deleted` is not replayed; `softDeletedStays`). */
  def liveOf(t: int, k: int): bool = table.get(k).token == t and not(table.get(k).deleted)

  /** J1 (ii): after a call that is not faulty reported a failure, no live row with its mark is in the table. */
  val noLeftoverAfterFailedCall: bool = calls.keys().forall(t => {
    val c = calls.get(t)
    (c.report == FailedCall and not(c.faulty)) implies table.keys().forall(k => not(liveOf(t, k)))
  })

  /** J1 (iii): after a call reported, none of its PutItems is still without a result (late ones are Failed). */
  val noPendingAfterFinish: bool = calls.keys().forall(t => {
    val c = calls.get(t)
    (c.report == Succeeded or c.report == FailedCall) implies c.seqs.forall(s => c.out.get(s) != Pending and c.out.get(s) != Lost)
  })

  /** F1: after a failed call that is not faulty, no row of it above its lowest row that failed is in the table. */
  val noLaterNumberAfterReject: bool = calls.keys().forall(t => {
    val c = calls.get(t)
    val bad = c.seqs.filter(s => c.out.get(s) != Written and c.out.get(s) != AlreadyWritten)
    val lo = bad.fold(MAX_SEQ + 1, (a, s) => if (s < a) s else a)
    (c.report == FailedCall and not(c.faulty)) implies
      table.keys().forall(k => not(liveOf(t, k) and k > lo))
  })

  /**
   * J1 (ii) per row, and J1' for F_late: after a failed call whose undo ran to its end (no F_undo, no F_crash), a row
   * with its mark is only one whose PutItem timed out and landed after its unit finished, that is after the undo.
   * `noLeftoverAfterFailedCall` leaves out the whole call once one row timed out; this one still checks its other
   * rows, and a timed-out row that landed before the undo.
   */
  val noLeftoverButLate: bool = calls.keys().forall(t => {
    val c = calls.get(t)
    (c.report == FailedCall and not(c.undoBroken)) implies
      table.keys().forall(k => liveOf(t, k) implies c.landedAfter.contains(k))
  })

  /**
   * The undo keeps a row that a soft delete marked before it (the condition `deleted = false`): the event was
   * deleted by the application, and the highest number that the delete saw stays (`deleteMessagesTo`).
   */
  val softDeletedStays: bool = calls.keys().forall(t => calls.get(t).softDeleted.forall(s => table.has(s)))

  /** P9: no sequence number is settled twice (a row of the start, or two calls that reported success). */
  val noDoubleAck: bool = SEQS.forall(s => {
    val pre = if (initTable.has(s) and initTable.get(s).pid == P) 1 else 0
    val acked = calls.keys().filter(t => calls.get(t).report == Succeeded and calls.get(t).seqs.contains(s)).size()
    pre + acked <= 1
  })

  val safety: bool = and {
    noOverwrite, noLossAcked, rejectOnlyOnTaken, noLeftoverAfterFailedCall, noPendingAfterFinish,
    noLaterNumberAfterReject, noDoubleAck, noLeftoverButLate, softDeletedStays,
  }

  // ---- witnesses: each action fired, and the premises of the invariants were met

  val wBeginCall: bool = fired.contains("beginCall")
  val wBeginCallMany: bool = fired.contains("beginCallMany")
  val wWriteLanded: bool = fired.contains("writeLanded")
  val wWriteRejected: bool = fired.contains("writeRejected")
  val wWriteLandedButFailed: bool = fired.contains("writeLandedButFailed")
  val wWriteFailed: bool = fired.contains("writeFailed")
  val wWriteTimedOut: bool = fired.contains("writeTimedOut")
  val wLateLand: bool = fired.contains("lateLand") or fired.contains("lateLandAfterFinish")
  val wLateLandAfterFinish: bool = fired.contains("lateLandAfterFinish")
  val wResponseLost: bool = fired.contains("responseLost")
  val wRetryRejected: bool = fired.contains("retryRejected")
  val wLostGivesUp: bool = fired.contains("lostGivesUp")
  val wClassifyTaken: bool = fired.contains("classifyTaken")
  val wClassifyAlreadyWritten: bool = fired.contains("classifyAlreadyWritten")
  val wClassifyFails: bool = fired.contains("classifyFails")
  val wFinishOk: bool = fired.contains("finishOk")
  val wFinishFail: bool = fired.contains("finishFail")
  val wFinishUndid: bool = fired.contains("finishUndid")
  val wUndoFails: bool = fired.contains("undoFails")
  val wCrashBeforeUndo: bool = fired.contains("crashBeforeUndo")
  val wCatchUp: bool = fired.contains("catchUp")
  val wExpireStuck: bool = fired.contains("expireStuck")
  val wSoftDeleteInPlace: bool = fired.contains("softDeleteInPlace")
  /** The undo of a call met a row of it that a soft delete had marked, and kept it (the premise of softDeletedStays). */
  val wUndoKeptSoftDeleted: bool = fired.contains("undoKeptSoftDeleted")
  /** A recovery read a stale highest number and its write was refused (the report of 2026-11-28 on NewOn). */
  val wStaleRefused: bool = rejections.exists(r => match r.held { | Holds(x) => x.token == 0 | Empty => false })
  /** A new event was refused by a soft deleted event (P1), and by a row of another id (I3, #1009). */
  val wRefusedBySoftDeleted: bool = rejections.exists(r => match r.held { | Holds(x) => x.deleted | Empty => false })
  val wRefusedByOtherId: bool = rejections.exists(r => match r.held { | Holds(x) => x.pid != P | Empty => false })
  /** A failed call with a timed-out row left a row (the late one; the premise of noLeftoverButLate). */
  val wLeftoverLate: bool = calls.keys().exists(t => {
    val c = calls.get(t)
    c.report == FailedCall and not(c.undoBroken) and c.timedOut != Set() and table.keys().exists(k => table.get(k).token == t)
  })
  /** A failed call with a timed-out row still undid a row of it that did not time out. */
  val wTimedOutCallUndid: bool = calls.keys().exists(t => {
    val c = calls.get(t)
    c.report == FailedCall and not(c.undoBroken) and c.timedOut != Set()
      and c.undone.exists(s => not(c.timedOut.contains(s)))
  })
  /** A call that is not faulty failed after an undo removed one of its rows (the premise of J1 (ii)). */
  val wUndidNonFaulty: bool = calls.keys().exists(t =>
    calls.get(t).report == FailedCall and not(calls.get(t).faulty) and calls.get(t).undone != Set())
  /** A call succeeded although a row of it went through a lost response (P10a). */
  val wSucceededAfterResend: bool = calls.keys().exists(t =>
    calls.get(t).report == Succeeded and calls.get(t).seqs.exists(s => calls.get(t).out.get(s) == AlreadyWritten))
  /** The undo of a failed call deleted an Unread row of it (its own row, as after a lost response; not a row that
    * refused it). */
  val wUnreadUndone: bool = calls.keys().exists(t => {
    val c = calls.get(t)
    c.report == FailedCall and c.seqs.exists(s => c.out.get(s) == Unread and c.undone.contains(s))
  })
  /**
   * Two calls of different nodes ran at the same time and wrote the same number (P9): one call's row is `Written`,
   * and the other call's PutItem of that number was refused by that row and classified `Taken`.
   */
  val wConcurrentSameSeq: bool = calls.keys().exists(t1 => calls.keys().exists(t2 => {
    val c1 = calls.get(t1)
    val c2 = calls.get(t2)
    and {
      c1.node != c2.node,
      c1.overlaps.contains(t2) or c2.overlaps.contains(t1),
      c1.seqs.intersect(c2.seqs).exists(s => and {
        c1.out.get(s) == Written,
        c2.out.get(s) == Taken,
        rejections.exists(r => r.by == t2 and r.seq == s and r.held == Holds(rowOf(t1, s))),
      }),
    }
  }))
  /** F_window: a recovery saw a row that an undo deleted afterwards (P9w, an observation, not a guard). */
  val wSeenThenUndone: bool = seenThenUndone != Set()
  /** A call reported success (the progress of design 4.3, wNextAccepted). */
  val wCallSucceeded: bool = calls.keys().exists(t => calls.get(t).report == Succeeded)
}
