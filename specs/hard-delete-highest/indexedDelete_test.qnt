module indexedDelete_test {
  import indexedDelete(GUARDED = true).* from "./indexedDelete"
  pure def logical(k: int): Row = { ...live(k), kind: "soft" }

  run preserveTombAttrsTest = start(false).then(capture).then(change(0, {...mark(live(0)), attrs:99}))
    .then(inspect).then(highest).expect(assert(safe and s.base.get(0)=={...mark(live(0)),attrs:99}))

  run staleHighestTest = start(false).then(capture).then(change(0, logical(0)))
    .then(inspect).then(highest).then(rest)
    .expect(assert(safe and s.base.get(0) == logical(0) and s.base.get(1) == absent and s.phase == "done"))

  run retainedLegacyCopyTest = start(true).then(capture).then(change(1, logical(1)))
    .then(inspect).then(highest).then(rest)
    .expect(assert(safe and s.base.get(1) == logical(1) and s.base.get(0) == absent and s.phase == "done"))

  run staleLowerTest = start(false).then(capture).then(inspect).then(highest)
    .then(change(2, logical(2))).then(rest)
    .expect(assert(safe and s.base.get(2) == logical(2) and s.base.get(0) == mark(live(0))))

  run keeperChangesTest = start(true).then(capture).then(change(0, logical(0)))
    .then(inspect).then(change(0, absent)).then(highestResult(List()))
    .expect(assert(safe and s.phase == "failed" and s.base.get(1) == live(1) and s.base.get(2) == live(2)))
    .then(capture).then(inspect).then(highest).then(rest)
    .expect(assert(safe and s.phase == "done" and s.base.get(1) == mark(live(1)) and s.base.get(2) == absent))

  run copySoftensLateTest = start(true).then(capture).then(inspect).then(change(1, logical(1))).then(highestResult(List()))
    .expect(assert(s.phase == "failed" and s.base.get(0) == live(0) and s.base.get(1) == logical(1)))
    .then(capture).then(inspect).then(highest).then(rest)
    .expect(assert(safe and s.base.get(0) == absent and s.base.get(1) == logical(1)))
  pure val lateSoft = { ...logical(1), attrs: 99 }
  action afterUpdate = start(true).then(capture).then(inspect).then(highest)
    .expect(assert(s.phase == "copies" and s.base.get(0) == mark(live(0))))
    .then(change(1, lateSoft))

  run copySoftensAfterUpdateTest = afterUpdate.then(copies)
    .expect(assert(s.phase == "inspect" and s.base.get(0) == mark(live(0))
      and s.base.get(1) == lateSoft and s.base.get(2) == live(2)))
    .then(inspect).then(highest)
    .expect(assert(safe and s.phase == "rest" and holders(s.base) == Set(1)
      and s.base.get(1) == lateSoft and s.base.get(2) == live(2)))
    .then(rest).expect(assert(safe and s.phase == "done" and s.base.get(2) == absent))

  run unknownCopyCancellationTest = afterUpdate.then(copyResult(List()))
    .expect(assert(safe and s.phase == "failed" and s.base.get(0) == mark(live(0))
      and s.base.get(1) == lateSoft and s.base.get(2) == live(2)))

  run invalidReclassifiedCopyTest = afterUpdate.then(copies)
    .then(change(1, { ...lateSoft, seq: 99 })).then(inspect).then(highest)
    .expect(assert(safe and s.phase == "failed" and s.base.get(0) == mark(live(0))
      and s.base.get(1) == { ...lateSoft, seq: 99 } and s.base.get(2) == live(2)))

  action keeperDisappears = afterUpdate.then(copies)
    .expect(assert(s.phase == "inspect" and s.attempt == 2 and s.base.get(1) == lateSoft
      and s.base.get(2) == live(2)))
    .then(inspect).expect(assert(s.phase == "highest" and s.keeper == 1 and s.snap == s.base))
    .then(change(1, absent))

  pure val survivingTombstone = Map(0 -> mark(live(0)), 1 -> absent, 2 -> live(2))
  run reclassifiedKeeperDisappearsTest = keeperDisappears.then(highest)
    .expect(assert(safe and s.phase == "inspect" and s.attempt == 3 and s.base == survivingTombstone))
    .then(inspect).expect(assert(s.phase == "highest" and s.keeper == 0 and s.snap == survivingTombstone))
    .then(highest).expect(assert(safe and s.phase == "rest" and s.base == survivingTombstone))
    .then(rest).expect(assert(safe and s.phase == "done" and s.base == survivingTombstone.set(2, absent)))

  action keeperCancellationFails(reasons: List[str]): bool = keeperDisappears.then(highestResult(reasons))
    .expect(assert(safe and s.phase == "failed" and s.attempt == 2 and s.base == survivingTombstone))
  run missingKeeperReasonsTest = keeperCancellationFails(List())
  run shortKeeperReasonsTest = keeperCancellationFails(List("ConditionalCheckFailed"))
  run longKeeperReasonsTest = keeperCancellationFails(List("None", "None", "ConditionalCheckFailed"))
  run unknownKeeperReasonTest = keeperCancellationFails(List("ConditionalCheckFailed", "Unknown"))
  run noConditionalRefusalTest = keeperCancellationFails(List("None", "None"))

  run twoExistingSoftRowsTest = start(true).then(capture).then(change(0, logical(0))).then(change(1, lateSoft))
    .then(inspect).then(highest)
    .expect(assert(safe and s.phase == "rest" and s.base == Map(0 -> logical(0), 1 -> lateSoft, 2 -> live(2))))
    .then(rest).expect(assert(safe and s.phase == "done" and s.base == Map(0 -> logical(0), 1 -> lateSoft, 2 -> absent)))

  run twoSoftAfterUpdateTest = afterUpdate.then(copies).then(change(0, logical(0)))
    .then(inspect).then(highest).then(rest)
    .expect(assert(safe and s.phase == "done" and holders(s.base) == top
      and s.base.get(0) == logical(0) and s.base.get(1) == lateSoft and s.base.get(2) == absent))

  action copyChangesAgain = copies.then(change(1, live(1))).then(inspect).then(highest).then(change(1, lateSoft))
  run keeperRetryLimitTest = afterUpdate.then(copyChangesAgain).then(copies).then(inspect)
    .expect(assert(s.attempt == 3 and s.keeper == 1))
    .then(change(1, absent)).then(highest)
    .expect(assert(safe and s.phase == "failed" and s.attempt == 3 and s.base == survivingTombstone))

  run copyRetryLimitTest = afterUpdate.then(copyChangesAgain).then(copyChangesAgain).then(copies)
    .expect(assert(safe and s.phase == "failed" and s.base.get(0) == mark(live(0))
      and s.base.get(1) == lateSoft and s.base.get(2) == live(2)))

  run interruptedCopyTest = start(true).then(capture).then(inspect).then(highest).then(failOp)
    .expect(assert(s.phase == "failed" and s.base.get(0) == mark(live(0)) and s.base.get(1) == live(1)))
    .then(capture).then(inspect).then(highest).then(copies).then(rest)
    .expect(assert(safe and holders(s.base) == Set(0) and s.base.get(1) == absent))

  run incompleteCandidateTest = start(true).then(capturePage(s.base.set(1, { ...live(1), kind: "missing" })))
    .then(inspect).expect(assert(s.phase == "failed" and s.base.get(0) == live(0) and s.base.get(2) == live(2)))
  action absentAtRead = start(false).then(capture).then(change(0, absent)).then(inspect)
  run targetOnlyPutWindowTest = absentAtRead.then(change(1, logical(1))).then(targetOnlyPut)
    .expect(assert(holders(s.base) == top and not(noNewDuplicate) and s.base.get(1) == logical(1)))
  run atomicPutWindowTest = absentAtRead.then(change(1, logical(1))).then(highest)
    .expect(assert(s.phase == "inspect" and retryUnchanged and s.base.get(0) == absent and s.base.get(1) == logical(1)
      and holders(s.base) == Set(1) and s.base.get(2) == live(2)))
  run omittedLegacyTest = start(true).then(capturePage(s.base.set(1, absent))).then(change(1, logical(1)))
    .then(inspect).then(highest).then(rest)
    .expect(assert(safe and s.base.get(1) == logical(1) and s.base.get(0) == absent))
  run unreadableTest = start(true).then(capture).then(inspect).then(failOp)
    .expect(assert(failClosed and s.base == s.index))
  run unclassifiableTest = start(true).then(capture).then(change(0, { ...live(0), kind: "malformed" }))
    .then(inspect).then(highest).expect(assert(safe and failClosed and s.phase == "failed"))
  run foreignTest = start(true).then(capture).then(change(1, { ...live(1), owner: 2 }))
    .then(inspect).then(highest).expect(assert(safe and s.phase == "failed" and s.base == s.before))
  run partialRetryTest = start(false).then(capture).then(inspect).then(highest).then(failOp)
    .expect(assert(safe and s.phase == "failed" and s.base.get(0) == mark(live(0)) and s.base.get(2) == live(2)))
    .then(capture).then(inspect).then(highest).then(rest)
    .expect(assert(safe and s.phase == "done" and s.base.get(2) == absent))
}
