// -*- mode: Bluespec; -*-
/**
 * The fixed traces of journalWrite.qnt (design 4.4). Each trace is written for one version, because the
 * versions take different steps. For a trace X on version V there are two runs:
 *  - `xRunsVTest`: the trace ran to its last step (what the last step does). It says nothing about a property;
 *    when it fails, the trace is written wrong.
 *  - `xVTest`: the property, with the symptom: on the fixed version it holds; on main (`Old`) or a mutant
 *    it breaks in the way the trace shows (which row of which call is left or replaced), and where the
 *    design says the trace breaks only for that reason, the other invariants still hold.
 * The traces marked "regression" hold before the fix too; they record what the fix keeps.
 */
module journalWrite_test {
  import journalWrite.* from "./journalWrite"

  /** A wrote p@1 and p@2. `stale`: the index still shows p@1 only (the report: 10 read as 9). */
  action start(a: Ver, b: Ver, stale: bool): bool =
    initWith(Map("A" -> a, "B" -> b), START, if (stale) Set(H - 1) else Set(), false)
  action startDax(v: Ver): bool = initWith(Map("A" -> v, "B" -> v), START, Set(H - 1), true)
  action startShared(v: Ver): bool = initWith(Map("A" -> v, "B" -> v), START_SHARED, Set(), false)
  action startSoft(v: Ver): bool = initWith(Map("A" -> v, "B" -> v), START_SOFT, Set(H - 1), false)

  def rep(t: int): Report = calls.get(t).report
  def outOf(t: int, s: int): Outcome = calls.get(t).out.get(s)
  def holdsOwn(t: int, s: int): bool = table.has(s) and table.get(s) == rowOf(t, s)
  /** The invariants that the fixed version keeps on every trace (and a mutant keeps outside its own gap). */
  val otherThanLeftover: bool = noOverwrite and noLossAcked and rejectOnlyOnTaken and noDoubleAck

  // ---- 1. The report of 2026-11-28, 3: node B recovers with a stale highest number (1 instead of 2)
  //         and writes p@2 again; A had written it. On main the event of A is replaced.

  action staleRead_NewOn = start(NewOn, NewOn, true)
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(1, 2)).then(classify(1, 2)).then(finishUnit(1, 2))
  run staleReadRunsNewOnTest = staleRead_NewOn.expect(rep(1) == FailedCall and outOf(1, 2) == Taken)
  run staleReadNewOnTest = staleRead_NewOn.expect(safety and table == initTable)

  action staleRead_Old = start(Old, Old, true)
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(1, 2)).then(finishUnit(1, 2))
  run staleReadRunsOldTest = staleRead_Old.expect(rep(1) == Succeeded)
  run staleReadOldTest = staleRead_Old.expect(not(noOverwrite) and not(noLossAcked) and holdsOwn(1, 2))

  action staleRead_NewOff = start(NewOff, NewOff, true)
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(1, 2)).then(finishUnit(1, 2))
  run staleReadRunsNewOffTest = staleRead_NewOff.expect(rep(1) == Succeeded)
  run staleReadNewOffTest = staleRead_NewOff.expect(not(noOverwrite) and holdsOwn(1, 2))

  // ---- 2. F1: p@2 is refused and p@3 goes to an empty key, in one call of two AtomicWrites.

  action partialCall_NewOn = start(NewOn, NewOn, true)
    .then(beginCallAt("B", 1, 2, PerRow)).then(writeLanded(1, 2)).then(writeLanded(1, 3)).then(classify(1, 2))
    .then(finishUnit(1, 2))
  run partialCallRunsNewOnTest = partialCall_NewOn.expect(rep(1) == FailedCall and calls.get(1).undone.contains(3))
  run partialCallNewOnTest = partialCall_NewOn.expect(safety and table == initTable)

  action partialCall_Old = start(Old, Old, true)
    .then(beginCallAt("B", 1, 2, PerRow)).then(writeLanded(1, 2)).then(writeLanded(1, 3))
    .then(finishUnit(1, 2)).then(finishUnit(1, 3))
  run partialCallRunsOldTest = partialCall_Old.expect(rep(1) == Succeeded)
  run partialCallOldTest = partialCall_Old.expect(not(noOverwrite) and holdsOwn(1, 2) and holdsOwn(1, 3))

  /** (a-3) is needed: with the condition alone, the AtomicWrite of p@3 succeeds on its own and stays. */
  action partialCall_CondOnly = start(CondOnly, CondOnly, true)
    .then(beginCallAt("B", 1, 2, PerRow)).then(writeLanded(1, 2)).then(writeLanded(1, 3)).then(classify(1, 2))
    .then(finishUnit(1, 3)).then(finishUnit(1, 2))
  run partialCallRunsCondOnlyTest = partialCall_CondOnly.expect(rep(1) == FailedCall)
  run partialCallCondOnlyTest = partialCall_CondOnly.expect(
    not(noLaterNumberAfterReject) and holdsOwn(1, 3) and otherThanLeftover and noPendingAfterFinish)

  // ---- 3. A rejection and a failure other than the condition in one call (p@2 refused, p@3 written, p@4 failed).

  action rejectAndFailed_NewOn = start(NewOn, NewOn, true)
    .then(beginCallAt("B", 1, 3, PerRow)).then(writeLanded(1, 2)).then(writeLanded(1, 3)).then(writeFailed(1, 4))
    .then(classify(1, 2)).then(finishUnit(1, 2))
  run rejectAndFailedRunsNewOnTest = rejectAndFailed_NewOn.expect(rep(1) == FailedCall)
  run rejectAndFailedNewOnTest = rejectAndFailed_NewOn.expect(safety and table == initTable)

  /** (a-3b) is needed: the Failed row completes the call at once, and p@3 stays. */
  action rejectAndFailed_NoSettle = start(NoSettle, NoSettle, true)
    .then(beginCallAt("B", 1, 3, PerRow)).then(writeLanded(1, 2)).then(writeLanded(1, 3)).then(writeFailed(1, 4))
  run rejectAndFailedRunsNoSettleTest = rejectAndFailed_NoSettle.expect(rep(1) == FailedCall and outOf(1, 2) == Rejected)
  run rejectAndFailedNoSettleTest = rejectAndFailed_NoSettle.expect(
    not(noLeftoverAfterFailedCall) and holdsOwn(1, 3) and otherThanLeftover)

  // ---- 4. A PutItem lands but the application gets a failure (p@3 written, p@4 landed but Failed).

  action landedButFailed_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeLandedButFailed(1, 4))
    .then(finishUnit(1, 3))
  run landedButFailedRunsNewOnTest = landedButFailed_NewOn.expect(rep(1) == FailedCall)
  run landedButFailedNewOnTest = landedButFailed_NewOn.expect(safety and table == initTable)

  action landedButFailed_NewOff = start(NewOff, NewOff, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeLandedButFailed(1, 4))
    .then(finishUnit(1, 3))
  run landedButFailedRunsNewOffTest = landedButFailed_NewOff.expect(rep(1) == FailedCall)
  run landedButFailedNewOffTest = landedButFailed_NewOff.expect(safety and table == initTable)

  action landedButFailed_NoSettle = start(NoSettle, NoSettle, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeLandedButFailed(1, 4))
  run landedButFailedRunsNoSettleTest = landedButFailed_NoSettle.expect(rep(1) == FailedCall and outOf(1, 3) == Written)
  run landedButFailedNoSettleTest = landedButFailed_NoSettle.expect(
    not(noLeftoverAfterFailedCall) and holdsOwn(1, 3) and holdsOwn(1, 4) and otherThanLeftover)

  /** Without (a-3b) the call completes while p@3 is still in flight (J1 (iii)), and p@3 lands after it. */
  action landedButFailedLate_NoSettle = start(NoSettle, NoSettle, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLandedButFailed(1, 4))
  run landedButFailedLateRunsNoSettleTest = landedButFailedLate_NoSettle.expect(rep(1) == FailedCall)
  run landedButFailedLatePendingNoSettleTest = landedButFailedLate_NoSettle.expect(
    not(noPendingAfterFinish) and outOf(1, 3) == Pending)
  run landedButFailedLateLandsRunsNoSettleTest = landedButFailedLate_NoSettle.then(writeLanded(1, 3))
    .expect(outOf(1, 3) == Written)
  run landedButFailedLateNoSettleTest = landedButFailedLate_NoSettle.then(writeLanded(1, 3))
    .expect(not(noLeftoverAfterFailedCall) and holdsOwn(1, 3) and otherThanLeftover)

  /** main, one AtomicWrite of p@3 and p@4: the keys are empty, so neither (a-1) nor (a-3) is involved. */
  action landedButFailedOneAW_Old = start(Old, Old, false)
    .then(beginCallAt("A", 2, 2, OneAW)).then(writeLanded(1, 3)).then(writeLandedButFailed(1, 4))
  run landedButFailedOneAWRunsOldTest = landedButFailedOneAW_Old.expect(rep(1) == FailedCall and outOf(1, 3) == Written)
  run landedButFailedOneAWOldTest = landedButFailedOneAW_Old.expect(
    not(noLeftoverAfterFailedCall) and holdsOwn(1, 3) and holdsOwn(1, 4) and otherThanLeftover)

  // ---- 5. RR1: the response of p@3 is lost, the resend is refused by its own row, and the GetItem fails.

  action lostResponseUnread_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(responseLost(1, 3)).then(retryWrite(1, 3)).then(classifyFails(1, 3))
    .then(writeLanded(1, 4)).then(finishUnit(1, 3))
  run lostResponseUnreadRunsNewOnTest = lostResponseUnread_NewOn.expect(
    rep(1) == FailedCall and outOf(1, 3) == Unread and calls.get(1).undone == Set(3, 4))
  run lostResponseUnreadNewOnTest = lostResponseUnread_NewOn.expect(safety and table == initTable and wUnreadUndone)

  /** The GetItem fails after p@2 was refused by the row of the start: the call fails with an Unread row, but its undo
    * deletes nothing, so wUnreadUndone does not hold (the review of #1055: the witness needs the undo of the row). */
  action unreadOnStartRow_NewOn = start(NewOn, NewOn, true)
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(1, 2)).then(classifyFails(1, 2)).then(finishUnit(1, 2))
  run unreadOnStartRowRunsNewOnTest = unreadOnStartRow_NewOn.expect(
    rep(1) == FailedCall and outOf(1, 2) == Unread and calls.get(1).undone == Set())
  run unreadOnStartRowNewOnTest = unreadOnStartRow_NewOn.expect(safety and table == initTable and not(wUnreadUndone))

  action lostResponseUnread_NoUnreadUndo = start(NoUnreadUndo, NoUnreadUndo, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(responseLost(1, 3)).then(retryWrite(1, 3)).then(classifyFails(1, 3))
    .then(writeLanded(1, 4)).then(finishUnit(1, 3))
  run lostResponseUnreadRunsNoUnreadUndoTest = lostResponseUnread_NoUnreadUndo.expect(rep(1) == FailedCall)
  run lostResponseUnreadNoUnreadUndoTest = lostResponseUnread_NoUnreadUndo.expect(
    not(noLeftoverAfterFailedCall) and holdsOwn(1, 3) and not(table.has(4)) and otherThanLeftover)

  // ---- 6. Regression: a resend after a lost response counts as written (P10a).

  action lostResponseRetry_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(responseLost(1, 3)).then(retryWrite(1, 3)).then(classify(1, 3))
    .then(writeLanded(1, 4)).then(finishUnit(1, 3))
  run lostResponseRetryRunsNewOnTest = lostResponseRetry_NewOn.expect(rep(1) == Succeeded and outOf(1, 3) == AlreadyWritten)
  run lostResponseRetryNewOnTest = lostResponseRetry_NewOn.expect(safety and holdsOwn(1, 3) and holdsOwn(1, 4))

  action lostResponseRetry_Old = start(Old, Old, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(responseLost(1, 3)).then(retryWrite(1, 3)).then(writeLanded(1, 4))
    .then(finishUnit(1, 3)).then(finishUnit(1, 4))
  run lostResponseRetryRunsOldTest = lostResponseRetry_Old.expect(rep(1) == Succeeded)
  run lostResponseRetryOldTest = lostResponseRetry_Old.expect(safety and holdsOwn(1, 3) and holdsOwn(1, 4))

  // ---- 7. A rolling upgrade: A runs the fix and is refused, B still runs main and replaces the event.

  action mixedNodes = start(NewOn, Old, true)
    .then(beginCallAt("A", 1, 1, PerRow)).then(writeLanded(1, 2)).then(classify(1, 2)).then(finishUnit(1, 2))
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(2, 2)).then(finishUnit(2, 2))
  run mixedNodesRunsTest = mixedNodes.expect(rep(1) == FailedCall and rep(2) == Succeeded)
  run mixedNodesTest = mixedNodes.expect(not(noOverwrite) and holdsOwn(2, 2))

  // ---- 8. DAX: the query cache keeps the stale answer after the index caught up; every recovery is refused
  //         until the entry expires, and then the next number is written.

  action stuckView_NewOn = startDax(NewOn)
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(1, 2)).then(classify(1, 2)).then(finishUnit(1, 2))
    .then(catchUp)
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(2, 2)).then(classify(2, 2)).then(finishUnit(2, 2))
    .then(expireStuck)
    .then(beginCallAt("B", 2, 1, PerRow)).then(writeLanded(3, 3)).then(finishUnit(3, 3))
  run stuckViewRunsNewOnTest = stuckView_NewOn.expect(rep(1) == FailedCall and rep(2) == FailedCall and rep(3) == Succeeded)
  run stuckViewNewOnTest = stuckView_NewOn.expect(safety and table == initTable.put(3, rowOf(3, 3)))

  action stuckView_Old = startDax(Old)
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(1, 2)).then(finishUnit(1, 2))
  run stuckViewRunsOldTest = stuckView_Old.expect(rep(1) == Succeeded)
  run stuckViewOldTest = stuckView_Old.expect(not(noOverwrite) and holdsOwn(1, 2))

  // ---- 9. W-S on a row of U* (MarkBlind): the stored event has the same bytes, so the rejection looks like
  //         a resend. W-T (NewOn) tells them apart: trace 1.

  action markBlind = start(MarkBlind, MarkBlind, true)
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(1, 2)).then(classify(1, 2)).then(finishUnit(1, 2))
  run markBlindRunsTest = markBlind.expect(rep(1) == Succeeded and outOf(1, 2) == AlreadyWritten)
  run markBlindTest = markBlind.expect(not(noDoubleAck) and not(noLossAcked) and noOverwrite and table == initTable)

  /** The undo of a failed call then deletes the stored event (the upper bound of the undo, P14 (i)). */
  action markBlindUndo = start(MarkBlind, MarkBlind, true)
    .then(beginCallAt("B", 1, 2, PerRow)).then(writeLanded(1, 2)).then(classify(1, 2)).then(writeFailed(1, 3))
    .then(finishUnit(1, 2))
  run markBlindUndoRunsTest = markBlindUndo.expect(rep(1) == FailedCall and outOf(1, 2) == AlreadyWritten)
  run markBlindUndoTest = markBlindUndo.expect(not(noLossAcked) and not(table.has(2)) and noOverwrite)

  // ---- 10. P9: two nodes write p@3 at the same time; one succeeds, the other is refused and leaves nothing.

  action concurrent_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 1, PerRow)).then(beginCallAt("B", 2, 1, PerRow))
    .then(writeLanded(1, 3)).then(writeLanded(2, 3)).then(classify(2, 3))
    .then(finishUnit(1, 3)).then(finishUnit(2, 3))
  run concurrentRunsNewOnTest = concurrent_NewOn.expect(rep(1) == Succeeded and rep(2) == FailedCall)
  run concurrentNewOnTest = concurrent_NewOn.expect(safety and holdsOwn(1, 3))

  action concurrent_Old = start(Old, Old, false)
    .then(beginCallAt("A", 2, 1, PerRow)).then(beginCallAt("B", 2, 1, PerRow))
    .then(writeLanded(1, 3)).then(writeLanded(2, 3))
    .then(finishUnit(1, 3)).then(finishUnit(2, 3))
  run concurrentRunsOldTest = concurrent_Old.expect(rep(1) == Succeeded and rep(2) == Succeeded)
  run concurrentOldTest = concurrent_Old.expect(not(noDoubleAck) and not(noLossAcked) and holdsOwn(2, 3))

  // ---- 11. Regression: no PutItem reaches the table; the undo deletes nothing.

  action failedOnly_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeFailed(1, 3)).then(writeFailed(1, 4)).then(finishUnit(1, 3))
  run failedOnlyRunsNewOnTest = failedOnly_NewOn.expect(rep(1) == FailedCall)
  run failedOnlyNewOnTest = failedOnly_NewOn.expect(safety and table == initTable)

  // ---- 12. F_late (regression, the design does not prevent it): p@3 times out, the call fails, and p@3
  //          lands afterwards. It carries the call's mark and replaces nothing (J1').

  action lateLand_NewOn = start(NewOn, NewOn, true)
    .then(beginCallAt("B", 1, 2, PerRow)).then(writeLanded(1, 2)).then(classify(1, 2)).then(writeTimedOut(1, 3))
    .then(finishUnit(1, 2)).then(lateLand(1, 3))
  run lateLandRunsNewOnTest = lateLand_NewOn.expect(rep(1) == FailedCall and late == Set())
  run lateLandNewOnTest = lateLand_NewOn.expect(safety and calls.get(1).faulty and holdsOwn(1, 3))

  // ---- 13. Regression and progress: with the index caught up the next numbers are written.

  action nextNumber_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeLanded(1, 4)).then(finishUnit(1, 3))
  run nextNumberRunsNewOnTest = nextNumber_NewOn.expect(rep(1) == Succeeded)
  run nextNumberNewOnTest = nextNumber_NewOn.expect(safety and holdsOwn(1, 3) and holdsOwn(1, 4))

  // ---- 14. The broken condition that rejects an empty key: rejectOnlyOnTaken (with I2) is not vacuous.

  action rejectAll = start(RejectAll, RejectAll, false).then(beginCallAt("A", 2, 1, PerRow)).then(writeLanded(1, 3))
  run rejectAllRunsTest = rejectAll.expect(outOf(1, 3) == Rejected)
  run rejectAllTest = rejectAll.expect(not(rejectOnlyOnTaken) and noOverwrite)

  // ---- 15. Regression (#1009): the key of p@4 holds a row of q; the call fails and q's row stays.

  action otherId_NewOn = startShared(NewOn)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeLanded(1, 4)).then(classify(1, 4))
    .then(finishUnit(1, 3))
  run otherIdRunsNewOnTest = otherId_NewOn.expect(rep(1) == FailedCall and outOf(1, 4) == Taken)
  run otherIdNewOnTest = otherId_NewOn.expect(safety and table == initTable)

  // ---- 16. F_undo and F_crash: the rows of the call stay, with its mark; nothing else changes (J1').

  action undoFails_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeLandedButFailed(1, 4))
    .then(undoFails(1, 3))
  run undoFailsRunsNewOnTest = undoFails_NewOn.expect(rep(1) == FailedCall and calls.get(1).faulty)
  run undoFailsNewOnTest = undoFails_NewOn.expect(safety and holdsOwn(1, 3) and holdsOwn(1, 4))

  action crash_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeLandedButFailed(1, 4))
    .then(crashBeforeUndo(1))
  run crashRunsNewOnTest = crash_NewOn.expect(rep(1) == Crashed)
  run crashNewOnTest = crash_NewOn.expect(safety and holdsOwn(1, 3) and holdsOwn(1, 4))

  // ---- 17. F_window (P9w, an observation): B recovers while A's call is in flight, reads p@3 of that call,
  //          and writes p@4; A's call fails and undoes p@3. B's row stays above the gap. I1 and J1 (ii) of A hold.

  action window_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeFailed(1, 4))
    .then(beginCallAt("B", 3, 1, PerRow)).then(writeLanded(2, 4))
    .then(finishUnit(1, 3)).then(finishUnit(2, 4))
  run windowRunsNewOnTest = window_NewOn.expect(rep(1) == FailedCall and rep(2) == Succeeded)
  run windowNewOnTest = window_NewOn.expect(safety and wSeenThenUndone and not(table.has(3)) and holdsOwn(2, 4))

  // ---- 18. P1: p@2 is soft deleted; a stale recovery writes p@2 again. The fix refuses it and keeps the deleted
  //          event; main replaces it with a live event. Even MarkBlind does not take a deleted row for a resend.

  action softDeleted_NewOn = startSoft(NewOn)
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(1, 2)).then(classify(1, 2)).then(finishUnit(1, 2))
  run softDeletedRunsNewOnTest = softDeleted_NewOn.expect(rep(1) == FailedCall and outOf(1, 2) == Taken)
  run softDeletedNewOnTest = softDeleted_NewOn.expect(safety and table == initTable and table.get(2).deleted)

  action softDeleted_MarkBlind = startSoft(MarkBlind)
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(1, 2)).then(classify(1, 2)).then(finishUnit(1, 2))
  run softDeletedRunsMarkBlindTest = softDeleted_MarkBlind.expect(rep(1) == FailedCall and outOf(1, 2) == Taken)
  run softDeletedMarkBlindTest = softDeleted_MarkBlind.expect(safety and table == initTable)

  action softDeleted_Old = startSoft(Old)
    .then(beginCallAt("B", 1, 1, PerRow)).then(writeLanded(1, 2)).then(finishUnit(1, 2))
  run softDeletedRunsOldTest = softDeleted_Old.expect(rep(1) == Succeeded)
  run softDeletedOldTest = softDeleted_Old.expect(not(noOverwrite) and holdsOwn(1, 2) and not(table.get(2).deleted))

  // ---- 19. F_late with a Written row in the same call (the review of c71d06e5, 1): p@3 is written, p@4 times out,
  //          and the call fails. The undo still removes p@3; only p@4, the timed-out row, may land and stay.
  //          SkipUndoOnLate (review e) skips the undo once a row timed out and leaves p@3.

  action lateWithWritten_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeTimedOut(1, 4)).then(finishUnit(1, 3))
  run lateWithWrittenRunsNewOnTest = lateWithWritten_NewOn.expect(rep(1) == FailedCall and calls.get(1).undone.contains(3))
  run lateWithWrittenNewOnTest = lateWithWritten_NewOn.expect(safety and not(table.has(3)) and table == initTable)
  run lateWithWrittenLandsRunsNewOnTest = lateWithWritten_NewOn.then(lateLand(1, 4)).expect(late == Set())
  run lateWithWrittenLandsNewOnTest = lateWithWritten_NewOn.then(lateLand(1, 4))
    .expect(safety and not(table.has(3)) and holdsOwn(1, 4))

  action lateWithWritten_SkipUndoOnLate = start(SkipUndoOnLate, SkipUndoOnLate, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeTimedOut(1, 4)).then(finishUnit(1, 3))
  run lateWithWrittenRunsSkipUndoOnLateTest = lateWithWritten_SkipUndoOnLate.expect(rep(1) == FailedCall)
  run lateWithWrittenSkipUndoOnLateTest = lateWithWritten_SkipUndoOnLate.expect(
    not(noLeftoverButLate) and holdsOwn(1, 3) and noLeftoverAfterFailedCall and otherThanLeftover)

  // ---- 20. F_crash: the stopped node runs no undo afterwards (finishWith is disabled on a Crashed call).

  run crashNoUndoAfterTest = crash_NewOn.then(finishUnit(1, 3).fail())

  // ---- 21. A result of a call that already reported (the review of #1055, 2) does not end the node's next call:
  //          the node keeps one call at a time (`writeInProgress`). One trace per place that clears `active`.

  /** NoSettle: p@4 fails and completes call 1, A begins call 2, and the PutItem of p@3 of call 1 gets its result. */
  action nextCallPut_NoSettle = start(NoSettle, NoSettle, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeFailed(1, 4)).then(beginCallAt("A", 2, 1, PerRow))
    .then(writeLanded(1, 3))
  run nextCallPutRunsNoSettleTest = nextCallPut_NoSettle.expect(rep(1) == FailedCall and rep(2) == Running)
  run nextCallPutNoSettleTest = nextCallPut_NoSettle.expect(active.get("A") == 2)
  run nextCallPutNoThirdNoSettleTest = nextCallPut_NoSettle.then(beginCallAt("A", 3, 1, PerRow).fail())

  /** The same, and the PutItem of p@3 of call 1 times out instead. */
  action nextCallTimedOut_NoSettle = start(NoSettle, NoSettle, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeFailed(1, 4)).then(beginCallAt("A", 2, 1, PerRow))
    .then(writeTimedOut(1, 3))
  run nextCallTimedOutRunsNoSettleTest = nextCallTimedOut_NoSettle.expect(rep(2) == Running and late == Set((1, 3)))
  run nextCallTimedOutNoSettleTest = nextCallTimedOut_NoSettle.expect(active.get("A") == 2)
  run nextCallTimedOutNoThirdNoSettleTest = nextCallTimedOut_NoSettle.then(beginCallAt("A", 2, 1, PerRow).fail())

  /** CondOnly: the unit of p@4 fails first and completes call 1, A begins call 2, and the unit of p@3 finishes. */
  action nextCallFinish_CondOnly = start(CondOnly, CondOnly, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeFailed(1, 4)).then(finishUnit(1, 4))
    .then(beginCallAt("A", 3, 1, PerRow)).then(finishUnit(1, 3))
  run nextCallFinishRunsCondOnlyTest = nextCallFinish_CondOnly.expect(
    rep(1) == FailedCall and rep(2) == Running and calls.get(1).finished.contains(3))
  run nextCallFinishCondOnlyTest = nextCallFinish_CondOnly.expect(active.get("A") == 2)
  run nextCallFinishNoThirdCondOnlyTest = nextCallFinish_CondOnly.then(beginCallAt("A", 3, 1, PerRow).fail())

  // ---- 22. F_late before the finish (the review of #1055, 1): p@4 times out and lands before the unit finishes,
  //          so the undo finds it with the call's mark and deletes it with p@3. NoUndoTimedOut leaves the rows that
  //          timed out out of the undo, and p@4 stays although the undo ran after it landed.

  action lateBeforeFinish_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeTimedOut(1, 4)).then(lateLand(1, 4))
    .then(finishUnit(1, 3))
  run lateBeforeFinishRunsNewOnTest = lateBeforeFinish_NewOn.expect(
    rep(1) == FailedCall and late == Set() and fired.contains("lateLand") and calls.get(1).undone == Set(3, 4))
  run lateBeforeFinishNewOnTest = lateBeforeFinish_NewOn.expect(safety and wTimedOutCallUndid and table == initTable)

  action lateBeforeFinish_NoUndoTimedOut = start(NoUndoTimedOut, NoUndoTimedOut, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeTimedOut(1, 4)).then(lateLand(1, 4))
    .then(finishUnit(1, 3))
  run lateBeforeFinishRunsNoUndoTimedOutTest = lateBeforeFinish_NoUndoTimedOut.expect(
    rep(1) == FailedCall and calls.get(1).undone == Set(3))
  run lateBeforeFinishNoUndoTimedOutTest = lateBeforeFinish_NoUndoTimedOut.expect(
    not(noLeftoverButLate) and holdsOwn(1, 4) and not(table.has(3)) and noLeftoverAfterFailedCall and otherThanLeftover)
  /** After the finish the mutant is the same as the fix: a row that lands after the undo stays in both (trace 19). */
  run lateWithWrittenLandsNoUndoTimedOutTest = start(NoUndoTimedOut, NoUndoTimedOut, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeTimedOut(1, 4)).then(finishUnit(1, 3))
    .then(lateLand(1, 4)).expect(safety and not(table.has(3)) and holdsOwn(1, 4))

  /** A call of one row: the row times out, lands, and the undo deletes it. No other row was undone (wTimedOutCallUndid). */
  action lateOnlyRow_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 1, PerRow)).then(writeTimedOut(1, 3)).then(lateLand(1, 3)).then(finishUnit(1, 3))
  run lateOnlyRowRunsNewOnTest = lateOnlyRow_NewOn.expect(rep(1) == FailedCall and calls.get(1).undone == Set(3))
  run lateOnlyRowNewOnTest = lateOnlyRow_NewOn.expect(safety and not(wTimedOutCallUndid) and table == initTable)

  // ---- 23. wConcurrentSameSeq holds only for two calls that ran at the same time and met on one number.

  run concurrentWitnessNewOnTest = concurrent_NewOn.expect(wConcurrentSameSeq)
  /** A writes p@3 and reports; then B recovers with the old number 2 and is refused by A's row. Not at the same time. */
  action sequentialSameSeq_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 1, PerRow)).then(writeLanded(1, 3)).then(finishUnit(1, 3))
    .then(beginCallAt("B", 2, 1, PerRow)).then(writeLanded(2, 3)).then(classify(2, 3)).then(finishUnit(2, 3))
  run sequentialSameSeqRunsNewOnTest = sequentialSameSeq_NewOn.expect(
    rep(1) == Succeeded and rep(2) == FailedCall and outOf(1, 3) == Written and outOf(2, 3) == Taken)
  run sequentialSameSeqNewOnTest = sequentialSameSeq_NewOn.expect(safety and not(wConcurrentSameSeq))
  /** A and B run at the same time on START_SHARED: A writes p@3, B's p@4 is refused by q's row, B's p@3 is pending. */
  action concurrentOtherSeq_NewOn = startShared(NewOn)
    .then(beginCallAt("A", 2, 1, PerRow)).then(beginCallAt("B", 2, 2, PerRow))
    .then(writeLanded(1, 3)).then(writeLanded(2, 4)).then(classify(2, 4))
  run concurrentOtherSeqRunsNewOnTest = concurrentOtherSeq_NewOn.expect(
    outOf(1, 3) == Written and outOf(2, 4) == Taken and outOf(2, 3) == Pending)
  run concurrentOtherSeqNewOnTest = concurrentOtherSeq_NewOn.expect(safety and not(wConcurrentSameSeq))

  // ---- 24. A soft delete in place before the undo (the review of #1055, design 2): p@3 of A's call is written, the
  //          application soft deletes it (`softDeleteInPlace`, UpdateItem), and the call fails. The undo keeps the
  //          deleted row with its mark (`deleted = false` in the condition); UndoIgnoresDeleted, the condition of the
  //          undo with `write-token = :t` alone, deletes it.

  action softDeleteBeforeUndo_NewOn = start(NewOn, NewOn, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeFailed(1, 4)).then(softDeleteInPlace(3))
    .then(finishUnit(1, 3))
  run softDeleteBeforeUndoRunsNewOnTest = softDeleteBeforeUndo_NewOn.expect(
    rep(1) == FailedCall and calls.get(1).softDeleted == Set(3) and calls.get(1).undone == Set())
  run softDeleteBeforeUndoNewOnTest = softDeleteBeforeUndo_NewOn.expect(
    safety and wUndoKeptSoftDeleted and table == initTable.put(3, { ...rowOf(1, 3), deleted: true }))

  action softDeleteBeforeUndo_UndoIgnoresDeleted = start(UndoIgnoresDeleted, UndoIgnoresDeleted, false)
    .then(beginCallAt("A", 2, 2, PerRow)).then(writeLanded(1, 3)).then(writeFailed(1, 4)).then(softDeleteInPlace(3))
    .then(finishUnit(1, 3))
  run softDeleteBeforeUndoRunsUndoIgnoresDeletedTest = softDeleteBeforeUndo_UndoIgnoresDeleted.expect(
    rep(1) == FailedCall and calls.get(1).undone == Set(3))
  run softDeleteBeforeUndoUndoIgnoresDeletedTest = softDeleteBeforeUndo_UndoIgnoresDeleted.expect(
    not(softDeletedStays) and table == initTable and noLeftoverAfterFailedCall and noLeftoverButLate
    and noPendingAfterFinish and otherThanLeftover)

  /**
   * main (and 1.4.0) has the same gap: its undo compares the id, the number and `message`, not `deleted`. Only a row of
   * another id refuses a PutItem of main, so the call is one AtomicWrite of p@3 and p@4, and q@4 refuses p@4.
   */
  action softDeleteBeforeUndo_Old = startShared(Old)
    .then(beginCallAt("A", 2, 2, OneAW)).then(writeLanded(1, 3)).then(softDeleteInPlace(3)).then(writeLanded(1, 4))
    .then(finishUnit(1, 3))
  run softDeleteBeforeUndoRunsOldTest = softDeleteBeforeUndo_Old.expect(
    rep(1) == FailedCall and outOf(1, 4) == Rejected and calls.get(1).undone == Set(3))
  run softDeleteBeforeUndoOldTest = softDeleteBeforeUndo_Old.expect(
    not(softDeletedStays) and table == initTable and noLeftoverAfterFailedCall and noLeftoverButLate
    and noPendingAfterFinish and otherThanLeftover)

  /** Regression: a soft delete of a row of the start keeps it (noLossAcked allows `deleted` to be set). */
  run softDeleteStartNewOnTest = start(NewOn, NewOn, false).then(softDeleteInPlace(2))
    .expect(safety and table == initTable.put(2, row(P, 2, true)))
}
