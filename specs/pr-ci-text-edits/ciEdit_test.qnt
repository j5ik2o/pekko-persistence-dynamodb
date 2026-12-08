module ciEdit_test {
  // One PR, one canonical run 1, an older holder 2, a new edit run 3. 0 is idle.
  // The group may spend time cancelling its holder before promoting its pending run.
  type Mode = Proposed | Old | SharedNoCancel | SameGate | SameMatrix | RunnerLeak
  type Membership = Running | Pending
  type Edit = Title | Body
  type Trigger = Opened | Sync | Reopened | Ready | Push | Dispatch
    | Edited({ base: bool, title: bool, body: bool })
  pure def isText(e: Trigger): bool = match e {
    | Edited(changed) => not(changed.base) and (changed.title or changed.body)
    | _ => false
  }
  var active: int
  var waiting: int
  var finished: int
  var editRunner: bool
  var editNames: Set[str]
  var observed: Set[Edit]

  action start(place: Membership): bool = all {
    active' = if (place == Running) 1 else 2,
    waiting' = if (place == Pending) 1 else 0,
    finished' = 0, editRunner' = false, editNames' = Set(), observed' = Set()
  }
  action edit(m: Mode, what: Edit): bool = all {
    // Under cancel-in-progress:true the occupant can be cancelled. Under
    // the default queue policy even cancel-in-progress:false replaces a waiter.
    active' = if (m == Old) 3 else active,
    waiting' = if (m == Old) 0 else if (m == SharedNoCancel) 3 else waiting,
    finished' = finished,
    editRunner' = (m == Old or m == RunnerLeak),
    editNames' = match m {
      | Old => Set("required", "test")
      | SameGate => Set("required")
      | SameMatrix => Set("test")
      | _ => Set()
    },
    observed' = observed.union(Set(what))
  }
  action finish: bool = all {
    active != 0, finished' = active, active' = waiting, waiting' = 0,
    editRunner' = editRunner, editNames' = editNames, observed' = observed
  }
  val retained = active == 1 or waiting == 1 or finished == 1
  val noRunner = not(editRunner)
  val noNames = editNames == Set()
  val bothEdits = observed == Set(Title, Body)

  run eventRoutingTest = start(Running).expect(
    Set(Opened, Sync, Reopened, Ready, Push, Dispatch).forall(e => not(isText(e))) and
    Set(false, true).forall(t => Set(false, true).forall(b =>
      not(isText(Edited({base: true, title: t, body: b}))) and
      isText(Edited({base: false, title: t, body: b})) == (t or b))))
  run runningTest = start(Running).then(edit(Proposed, Body)).then(edit(Proposed, Title))
    .expect(bothEdits and active == 1 and noNames and noRunner)
    .then(finish).expect(finished == 1)
  run pendingTest = start(Pending).then(edit(Proposed, Title)).then(edit(Proposed, Body))
    .expect(bothEdits and active == 2 and waiting == 1 and noNames and noRunner)
    .then(finish).expect(active == 1).then(finish).expect(finished == 1)
  run oldLosesRunningTest = start(Running).then(edit(Old, Body))
    .expect(not(retained) and not(noRunner) and not(noNames))
  run sharedGroupLosesPendingTest = start(Pending).then(edit(SharedNoCancel, Title))
    .expect(active == 2 and not(retained) and waiting == 3 and noRunner and noNames)
  run skippedGateTest = start(Running).then(edit(SameGate, Title))
    .expect(retained and noRunner and not(noNames))
  run skippedMatrixTest = start(Pending).then(edit(SameMatrix, Body))
    .expect(retained and noRunner and not(noNames))
  run runnerLeakTest = start(Pending).then(edit(RunnerLeak, Title))
    .expect(retained and not(noRunner) and noNames)
}
