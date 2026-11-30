// -*- mode: Bluespec; -*-
/**
 * Stage 4b of the PPD 2.0.0 design (G1): a hard delete keeps the row of the highest number it deletes as a tombstone
 * (deleted = true, an empty message), so that the highest sequence number does not fall back after everything is
 * deleted. One persistence id, numbers 1..N. A number has two keys: the current key and, for a persistence id whose
 * 1.3.0 key differs (LEG), the key of 1.3.0. Started from the model of review 4 (appendix), with the two keys, the
 * message, the undo of a failed write, a node of 1.x, and the way the tombstone is written.
 *
 * A key holds: A (no row), L (a live event with its message), T (a tombstone: deleted, empty), S (deleted, with its
 * message), E (not deleted, empty: only the mutant TombLive writes it).
 */
module hardDeleteHighest {
  const ORDER: str  // "tombFirst" (the design) | "restFirst" | "noTomb" (main)
  const COND: str   // "orNone" (no holder: Put a tombstone, sameRowOrNone) | "exists" (no holder: nothing)
  const READ: str   // "liveAndTomb" (the design, M2 (ii)) | "liveOnly" (main)
  const WAY: str    // "update" (the design: UpdateItem that empties the row) | "writePath" | "tombLive" | "curOnly"
  const OLD: bool   // a node of 1.x may hard delete (live rows only, no tombstone)
  const LEG: bool   // the 1.3.0 key of this persistence id differs (legacy-keys-enabled = true)

  pure val N = 4
  pure val Nums = 1.to(N)
  pure val Ops = Set(1, 2)
  pure val Keys = if (LEG) Set("cur", "leg") else Set("cur")

  type Op = { pc: str, m: int, pending: Set[int], read: Set[int] }
  pure val idle: Op = { pc: "idle", m: 0, pending: Set(), read: Set() }

  var rows: (int, str) -> str   // (number, key) -> A | L | T | S | E
  var hw: int                   // the highest number ever acknowledged
  var known: int                // the writer's view of the highest number
  var ever: Set[int]            // the numbers ever acknowledged
  var reuse: bool               // a number was acknowledged twice
  var undoing: Set[int]         // rows of a failed write that its undo has not deleted yet
  var ops: int -> Op
  var fired: str
  var crashed: bool             // a delete has stopped half way at least once
  var initS: Set[(int, str)]    // rows that a soft delete marked before the model starts (they keep their message)

  def at(n: int, k: str): str = rows.get((n, k))
  def present(n: int): bool = Keys.exists(k => at(n, k) != "A")
  def maxPresent: int = Nums.filter(n => present(n)).fold(0, (a, n) => if (n > a) n else a)
  def busy(o: int): bool = ops.get(o).pc == "rest" or ops.get(o).pc == "tomb"
  def quiet: bool = Ops.forall(o => not(busy(o)))

  action keep = all { hw' = hw, known' = known, ever' = ever, reuse' = reuse, undoing' = undoing, crashed' = crashed, initS' = initS }

  action init = {
    // up to three events that 1.3.0 wrote under its key (or under the current key when the key does not differ);
    // review 5, M9: some of them may have a copy under both keys (a node of 1.3.0 ran after a newer one); a prefix of
    // them may be soft deleted before the model starts (they keep their message: M2 (ii) must leave them)
    nondet j = 0.to(3).oneOf()
    nondet both = 1.to(j).powerset().oneOf()
    nondet soft = 0.to(j).oneOf()
    val k0 = if (LEG) "leg" else "cur"
    val start = tuples(Nums, Set("cur", "leg")).mapBy(p =>
      if (p._1 <= j and (p._2 == k0 or (LEG and both.contains(p._1))))
        (if (p._1 <= soft) "S" else "L")
      else "A")
    all {
      rows' = start,
      initS' = tuples(Nums, Set("cur", "leg")).filter(p => start.get(p) == "S"),
      hw' = j, known' = j, ever' = 1.to(j), reuse' = false, undoing' = Set(),
      ops' = Ops.mapBy(_ => idle), fired' = "init", crashed' = false,
    }
  }

  // a write is acknowledged: attribute_not_exists on the current key
  action write = {
    val n = known + 1
    all {
      undoing == Set(), n <= N, at(n, "cur") == "A",
      rows' = rows.set((n, "cur"), "L"),
      // parenthesized: `x' = a or b` parses as `(x' = a) or b` (review 4, L8)
      reuse' = (reuse or ever.contains(n)), ever' = ever.union(Set(n)),
      hw' = if (n > hw) n else hw, known' = n, undoing' = undoing, ops' = ops, fired' = "write", crashed' = crashed, initS' = initS,
    }
  }

  // a write that DynamoDB applied but that fails (another row of the persistAll was refused); its undo follows
  action failedWrite = {
    val n = known + 1
    all {
      undoing == Set(), n <= N, at(n, "cur") == "A",
      rows' = rows.set((n, "cur"), "L"), undoing' = Set(n),
      hw' = hw, known' = known, ever' = ever, reuse' = reuse, ops' = ops, fired' = "failedWrite", crashed' = crashed, initS' = initS,
    }
  }

  // the undo deletes a row of its write only while it is a live row (deleted = false, the same write-token)
  action undo = all {
    undoing != Set(),
    rows' = tuples(Nums, Set("cur", "leg")).mapBy(p =>
      if (undoing.contains(p._1) and p._2 == "cur" and rows.get(p) == "L") "A" else rows.get(p)),
    undoing' = Set(), hw' = hw, known' = known, ever' = ever, reuse' = reuse, ops' = ops, fired' = "undo", crashed' = crashed, initS' = initS,
  }

  // a recovery reads the highest number (deleted = None: deleted rows count); the index is not modelled
  action recover = all { known' = maxPresent, rows' = rows, hw' = hw, ever' = ever, reuse' = reuse,
    undoing' = undoing, ops' = ops, fired' = "recover", crashed' = crashed, initS' = initS }

  action startDelete(o: int, k: int): bool = {
    val s = Nums.filter(n => n <= k and Keys.exists(key =>
      at(n, key) == "L" or (READ == "liveAndTomb" and at(n, key) == "T")))
    val m = s.fold(0, (a, n) => if (n > a) n else a)
    all {
      ops.get(o).pc == "idle" or ops.get(o).pc == "done" or ops.get(o).pc == "crashed",
      ops' = ops.set(o,
        if (s == Set()) { pc: "done", m: 0, pending: Set(), read: s }
        else if (ORDER == "noTomb") { pc: "rest", m: 0, pending: s, read: s }
        else if (ORDER == "tombFirst") { pc: "tomb", m: m, pending: s.exclude(Set(m)), read: s }
        else { pc: "rest", m: m, pending: s.exclude(Set(m)), read: s }),
      rows' = rows, keep, fired' = "startDelete",
    }
  }

  // the tombstone of number m
  action tombStep(o: int): bool = {
    val op = ops.get(o)
    val m = op.m
    val holders = Keys.filter(key => at(m, key) == "L" or at(m, key) == "T")
    val first = if (holders.contains("cur")) "cur" else "leg"
    val mark = if (WAY == "tombLive") "E" else "T"
    val newRows =
      if (WAY == "writePath")
        // JournalRowStore.write with the row as it was read: softDeleteInPlace keeps the message under the 1.3.0 key;
        // otherwise a Put of the row with deleted = true (its message kept) under the current key
        (if (LEG and at(m, "leg") == "L") rows.set((m, "leg"), "S")
         else if (holders == Set()) (if (COND == "orNone") rows.set((m, "cur"), "S") else rows)
         else rows.set((m, "cur"), "S"))
      else if (WAY == "curOnly")
        // mutant (review 5, M9): the tombstone only under the current key; a live copy under the 1.3.0 key stays
        (if (at(m, "cur") == "L" or at(m, "cur") == "T" or COND == "orNone") rows.set((m, "cur"), mark) else rows)
      else if (holders == Set()) (if (COND == "orNone") rows.set((m, "cur"), mark) else rows)
      else Keys.fold(rows, (r, key) =>
        if (not(holders.contains(key))) r else if (key == first) r.set((m, key), mark) else r.set((m, key), "A"))
    all {
      op.pc == "tomb",
      rows' = newRows,
      ops' = ops.set(o, { ...op, pc: if (ORDER == "tombFirst") "rest" else "done" }),
      keep, fired' = "tomb",
    }
  }

  // deletes one number of the rest: live rows and tombstones under both keys (a row with its message that a soft
  // delete marked, S, stays: M2 (ii))
  action deleteOne(o: int): bool = {
    val op = ops.get(o)
    all {
      op.pc == "rest",
      if (op.pending == Set()) all {
        ops' = ops.set(o, { ...op, pc: if (ORDER == "restFirst") "tomb" else "done" }),
        rows' = rows, fired' = "restDone",
      } else {
        nondet n = op.pending.oneOf()
        all {
          rows' = Keys.fold(rows, (r, key) => if (at(n, key) == "L" or at(n, key) == "T") r.set((n, key), "A") else r),
          ops' = ops.set(o, { ...op, pending: op.pending.exclude(Set(n)) }),
          fired' = "deleteOne",
        }
      },
      keep,
    }
  }

  action crash(o: int): bool = all {
    busy(o), ops' = ops.set(o, { ...ops.get(o), pc: "crashed" }), rows' = rows, fired' = "crash",
    hw' = hw, known' = known, ever' = ever, reuse' = reuse, undoing' = undoing, crashed' = true, initS' = initS,
  }

  // a node of 1.x hard deletes the live rows up to k (main: no tombstone, only deleted = false is read)
  action oldNodeDelete(k: int): bool = all {
    OLD,
    rows' = tuples(Nums, Set("cur", "leg")).mapBy(p => if (p._1 <= k and rows.get(p) == "L") "A" else rows.get(p)),
    ops' = ops, keep, fired' = "oldNodeDelete",
  }

  action step = any {
    write, failedWrite, undo, recover,
    nondet o = Ops.oneOf()
    nondet k = Nums.oneOf()
    any { startDelete(o, k), tombStep(o), deleteOne(o), crash(o), oldNodeDelete(k) },
  }

  // ---- invariants
  // H1: the highest number that a recovery reads never falls below the highest number acknowledged
  val H1: bool = maxPresent >= hw
  // H2: no number is acknowledged twice
  val H2: bool = not(reuse)
  // H3: a replay (deleted = false) never delivers a tombstone
  val H3: bool = tuples(Nums, Keys).forall(p => rows.get(p) != "E")
  // H4 (weakened, review 4, M1): while no delete runs and none has stopped half way, tombstones do not pile up: at
  // most one per delete that can run at once. A stopped delete leaves its tombstone until a later delete that covers
  // it finishes; overlapping deletes leave an extra tombstone without a message.
  val H4: bool = (not(crashed) and quiet) implies tuples(Nums, Keys).filter(p => rows.get(p) == "T").size() <= Ops.size()
  // H6: a row that a hard delete leaves deleted holds no message
  val H6: bool = tuples(Nums, Keys).forall(p => rows.get(p) == "S" implies initS.contains(p))
  // H7 (review 5, M9): a delete that finished leaves no live row, under any key, at a number it read
  val H7: bool = Ops.forall(o => ops.get(o).pc == "done" implies ops.get(o).read.forall(n => Keys.forall(k => at(n, k) != "L")))
  // H8 (M2 (ii)): a row that a soft delete marked keeps its message (the hard delete does not delete it)
  val H8: bool = initS.forall(p => rows.get(p) == "S")

  // ---- witnesses (each is seen in some trace)
  val wTomb: bool = tuples(Nums, Keys).exists(p => rows.get(p) == "T")
  val wTombOnLegacy: bool = Nums.exists(n => at(n, "leg") == "T")
  val wWrittenAfterAllDeleted: bool =
    fired == "write" and Nums.exists(n => n < known and present(n)) and Nums.forall(n => n < known implies Keys.forall(k => at(n, k) != "L"))
  val wUndoAfterTomb: bool = fired == "undo" and tuples(Nums, Keys).exists(p => rows.get(p) == "T")
  val wCrashWithTomb: bool = crashed and tuples(Nums, Keys).exists(p => rows.get(p) == "T")
  val wTwoTombs: bool = tuples(Nums, Keys).filter(p => rows.get(p) == "T").size() >= 2
  val wBothKeys: bool = Nums.exists(n => at(n, "cur") != "A" and at(n, "leg") != "A")
  val wH4Checked: bool = not(crashed) and quiet and tuples(Nums, Keys).exists(p => rows.get(p) == "T")
  val wSoftKeptAfterDelete: bool = initS != Set() and Ops.exists(o => ops.get(o).pc == "done" and ops.get(o).read != Set())
  val wTombsAfterCrash: bool = crashed and tuples(Nums, Keys).filter(p => rows.get(p) == "T").size() > Ops.size()
  // H5 of review 4 (a tombstone never stands above a live row): broken by the design on purpose (the trade-off)
  val wH5Broken: bool = not(H5)
  val H5: bool = Nums.forall(j => Keys.exists(k => at(j, k) == "T") implies Nums.forall(i => i < j implies Keys.forall(k => at(i, k) != "L")))
}

module design { import hardDeleteHighest(ORDER = "tombFirst", COND = "orNone", READ = "liveAndTomb", WAY = "update", OLD = false, LEG = false).* }
module designLeg { import hardDeleteHighest(ORDER = "tombFirst", COND = "orNone", READ = "liveAndTomb", WAY = "update", OLD = false, LEG = true).* }
module current { import hardDeleteHighest(ORDER = "noTomb", COND = "exists", READ = "liveOnly", WAY = "update", OLD = false, LEG = false).* }
module restOrNone { import hardDeleteHighest(ORDER = "restFirst", COND = "orNone", READ = "liveAndTomb", WAY = "update", OLD = false, LEG = false).* }
module tombExists { import hardDeleteHighest(ORDER = "tombFirst", COND = "exists", READ = "liveAndTomb", WAY = "update", OLD = false, LEG = false).* }
module liveOnly { import hardDeleteHighest(ORDER = "tombFirst", COND = "orNone", READ = "liveOnly", WAY = "update", OLD = false, LEG = false).* }
module writePathLeg { import hardDeleteHighest(ORDER = "tombFirst", COND = "orNone", READ = "liveAndTomb", WAY = "writePath", OLD = false, LEG = true).* }
module curOnlyLeg { import hardDeleteHighest(ORDER = "tombFirst", COND = "orNone", READ = "liveAndTomb", WAY = "curOnly", OLD = false, LEG = true).* }
module tombLive { import hardDeleteHighest(ORDER = "tombFirst", COND = "orNone", READ = "liveAndTomb", WAY = "tombLive", OLD = false, LEG = false).* }
module mixedOld { import hardDeleteHighest(ORDER = "tombFirst", COND = "orNone", READ = "liveAndTomb", WAY = "update", OLD = true, LEG = false).* }
