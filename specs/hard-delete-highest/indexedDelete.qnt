// Physical-row model of hardDeleteHighest.tombStep and deleteOne. Keys 0 and 1
// hold copies of sequence 2, key 2 holds sequence 1. A strong read and the following
// conditional operation are separate steps. A transaction is one step.
module indexedDelete {
  const GUARDED: bool
  pure val ks = Set(0, 1, 2)
  pure val top = Set(0, 1)
  type Row = { owner: int, seq: int, kind: str, bytes: List[int], attrs: int }
  type Table = int -> Row
  pure def number(k: int): int = if (k == 2) 1 else 2
  pure def live(k: int): Row = {owner: 1, seq: number(k), kind: "live", bytes: List(7, k), attrs: 10 + k}
  pure val absent: Row = {owner: 0, seq: 0, kind: "absent", bytes: List(), attrs: 0}
  pure def same(r: Row, k: int): bool = r.owner == 1 and r.seq == number(k)
  pure def eligible(r: Row): bool = (r.kind == "live" and r.bytes.length() > 0) or (r.kind == "tomb" and r.bytes == List())
  pure def soft(r: Row): bool = r.kind == "soft" and r.bytes.length() > 0
  pure def classified(r: Row, k: int): bool =
    r == absent or (same(r, k) and (eligible(r) or soft(r)))
  pure def mark(r: Row): Row = { ...r, kind: "tomb", bytes: List(), attrs: 0 }
  pure def holders(t: Table): Set[int] = top.filter(k => same(t.get(k), k))

  // index is the captured image (including payload/classification). inspect remembers
  // a strong-read image, snap. Neither image changes when the base table changes.
  type State = { base: Table, index: Table, snap: Table, before: Table,
                 phase: str, keeper: int, attempt: int, op: str }
  var s: State
  action start(duplicate: bool): bool = {
    val t = ks.mapBy(k => if (k == 1 and not(duplicate)) absent else live(k))
    s' = {base: t, index: t, snap: t, before: t, phase: "capture", keeper: 0, attempt: 1, op: "init"}
  }
  action init = any { start(true), start(false) }
  action capturePage(image: Table): bool = all {
    Set("capture", "failed", "done").contains(s.phase),
    s' = { ...s, index: image, attempt: 1, phase: "inspect", before: s.base, op: "capture" }
  }
  action capture = capturePage(s.base)
  // An environment step may invalidate either image, including changing the owner,
  // the sequence, the soft row's other attributes, or the existence of the keeper.
  action change(k: int, r: Row): bool = all {
    Set("inspect", "highest", "copies", "rest").contains(s.phase),
    s' = { ...s, base: s.base.set(k, r), before: s.base, op: "external" }
  }
  action failOp = all {
    Set("inspect", "highest", "copies", "rest").contains(s.phase),
    s' = { ...s, before: s.base, phase: "failed", op: "fail" }
  }
  val candidates = ks.filter(k => same(s.index.get(k), k) and eligible(s.index.get(k)))
  action inspect = {
    val softKeys = top.filter(k => same(s.base.get(k), k) and soft(s.base.get(k)))
    val present = holders(s.base)
    val prefer = if (GUARDED and softKeys != Set()) softKeys else present
    val keep = if (prefer.contains(0) or prefer == Set()) 0 else 1
    all {
      s.phase == "inspect",
      // If only sequence 1 remains in the captured range, it becomes the maximum.
      s' = { ...s, snap: s.base, before: s.base, keeper: keep, op: "inspect",
        phase: if (GUARDED and not(ks.forall(k => classified(s.index.get(k), k)))) "failed"
               else if (candidates.intersect(top) == Set()) "rest" else "highest" }
    }
  }
  // Both highest-key transactions cover the two physical keys. Cancellation
  // reasons correspond to request positions. An all-None list proves no refusal.
  pure val conditionalRefusal = List("None", "ConditionalCheckFailed")
  def cancelled(reasons: List[str]): State = {
    val complete = reasons.length() == top.size()
      and reasons.indices().forall(i => Set("None", "ConditionalCheckFailed").contains(reasons.nth(i)))
      and reasons.indices().exists(i => reasons.nth(i) == "ConditionalCheckFailed")
    val retry = complete and s.attempt < 3
    { ...s, before: s.base, phase: if (retry) "inspect" else "failed",
      op: if (retry) "reclassify" else "fail", attempt: if (retry) s.attempt + 1 else s.attempt }
  }
  action highestResult(reasons: List[str]): bool = {
    val k = s.keeper
    val other = 1 - k
    val r = s.base.get(k)
    val copy = s.base.get(other)
    val unsafe = not(top.forall(j => classified(s.base.get(j), j)))
    // When a soft row holds the number, this check and removal of a live copy
    // are in the same transaction. A changed proof cancels the transaction.
    val valid = not(GUARDED) or (not(unsafe) and top.forall(j => {
      val observed = s.snap.get(j)
      val now = s.base.get(j)
      if (observed == absent) now == absent
      else same(observed, j) and same(now, j) and ((soft(observed) and soft(now)) or (eligible(observed) and eligible(now)))
    }))
    val kept = if (GUARDED and (soft(r) or (r.kind == "tomb" and eligible(r)))) r else mark(if (r == absent) live(k) else r)
    val atomicCopy = GUARDED and soft(kept) and eligible(copy)
    val separateCopy = same(copy, other) and (not(GUARDED) or eligible(copy)) and not(atomicCopy)
    val remaining = if (atomicCopy) absent else copy
    all {
      s.phase == "highest",
      s' = if (GUARDED and not(top.forall(j => classified(s.snap.get(j), j))))
        { ...s, before: s.base, phase: "failed", op: "fail" }
      else if (not(valid)) cancelled(reasons)
      else { ...s, before: s.base, op: "highest", phase: if (separateCopy) "copies" else "rest",
        base: s.base.set(k, kept).set(other, remaining) }
    }
  }
  action highest = highestResult(conditionalRefusal)
  // Negative control for M11.4 at f62a0e21: reads both keys but guards only the Put target.
  action targetOnlyPut = all {
    s.phase == "highest", top.forall(j => s.snap.get(j) == absent), s.base.get(0) == absent,
    s' = { ...s, before: s.base, base: s.base.set(0, mark(live(0))), op: "highest", phase: "rest" }
  }
  // The post-Update transaction checks the empty tombstone and deletes one
  // eligible copy atomically. Only a complete conditional cancellation permits
  // another classification of all known keys against the same captured index.
  action copyResult(reasons: List[str]): bool = {
    val k = 1 - s.keeper
    val retained = s.base.get(s.keeper)
    val r = s.base.get(k)
    val valid = not(GUARDED) or (same(retained, s.keeper) and retained.kind == "tomb"
      and retained.bytes == List() and same(r, k) and eligible(r))
    all {
      s.phase == "copies",
      s' = if (not(valid)) cancelled(reasons)
        else { ...s, before: s.base, phase: "rest", op: "copy",
          base: if (same(r, k)) s.base.set(k, absent) else s.base }
    }
  }
  action copies = copyResult(conditionalRefusal)
  action rest = {
    val r = s.base.get(2)
    val valid = not(candidates.contains(2)) or not(GUARDED) or classified(r, 2)
    val onlyLow = candidates.intersect(top) == Set() and candidates.contains(2)
    val remove = candidates.contains(2) and same(r, 2) and (not(GUARDED) or eligible(r))
    all {
      s.phase == "rest",
      s' = { ...s, before: s.base, op: if (valid) "rest" else "fail",
        phase: if (valid) "done" else "failed",
        base: if (valid and onlyLow and r == absent) s.base.set(2, mark(live(2)))
              else if (valid and remove) s.base.set(2, if (onlyLow and GUARDED and r.kind == "tomb") r else if (onlyLow) mark(r) else absent) else s.base }
    }
  }
  action step = any {
    capture, inspect, highest, highestResult(List()), copies, copyResult(List()), rest, failOp,
    nondet j = ks.oneOf()
    any { capturePage(s.base.set(j, absent)), capturePage(s.base.set(j, { ...live(j), kind: "missing" })) },
    nondet k = ks.oneOf()
    nondet replacement = Set(absent, live(k), { ...live(k), kind: "soft" },
      { ...live(k), kind: "soft", attrs: 99 }, { ...live(k), owner: 2 },
      { ...live(k), seq: 99 }, { ...live(k), kind: "malformed" }).oneOf()
    change(k, replacement)
  }

  val deleteStep = Set("highest", "copy", "rest", "fail").contains(s.op)
  // H8 applies at the instant of EVERY mutation, including soft rows created
  // after the index read. Record equality compares all bytes and attributes.
  val H8 = deleteStep implies ks.forall(k => soft(s.before.get(k)) implies s.base.get(k) == s.before.get(k))
  val foreignSafe = deleteStep implies ks.forall(k =>
    not(classified(s.before.get(k), k)) implies s.base.get(k) == s.before.get(k))
  val highestKept = deleteStep and holders(s.before) != Set() implies holders(s.base) != Set()
  val noNewDuplicate = deleteStep implies
    holders(s.base).size() <= (if (holders(s.before) == Set()) 1 else holders(s.before).size())
  val failClosed = s.op == "fail" implies (s.phase == "failed" and s.base == s.before)
  val retainedCopy = s.op == "highest" and soft(s.before.get(s.keeper)) implies
    (s.base.get(s.keeper) == s.before.get(s.keeper) and
      top.forall(k => not(eligible(s.base.get(k)))))
  val copyResolved = s.op == "copy" implies
    (holders(s.base) == Set(s.keeper) and s.base.get(s.keeper) == s.before.get(s.keeper)
      and s.base.get(s.keeper).kind == "tomb" and s.base.get(s.keeper).bytes == List()
      and s.base.get(2) == s.before.get(2))
  val retryUnchanged = s.op == "reclassify" implies (s.base == s.before and s.phase == "inspect")
  val safe = copyResolved and retryUnchanged and retainedCopy and H8 and foreignSafe and highestKept and noNewDuplicate and failClosed
}
module guarded { import indexedDelete(GUARDED = true).* }
module unguarded { import indexedDelete(GUARDED = false).* }

// Exercise both abstraction levels in each sample. Preserve the earlier
// high-watermark, reuse, replay, tombstone-count and completion properties.
module combined {
  import hardDeleteHighest(ORDER = "tombFirst", COND = "orNone", READ = "liveAndTomb", WAY = "update", OLD = false, LEG = true) as seqno from "./hardDeleteHighest"
  import indexedDelete(GUARDED = true) as physical
  action init = all {seqno::init, physical::init}
  action step = all {seqno::step, physical::step}
  val original = seqno::H1 and seqno::H2 and seqno::H3 and seqno::H4 and seqno::H6 and seqno::H7 and seqno::H8
  val revised = physical::safe
}
