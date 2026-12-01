module windowedReplay_test {
  import windowedReplay.* from "./windowedReplay"

  // A single refresh-enabled window. Numbers outside live and soft are absent.
  action window(live: Set[int], soft: Set[int], shown: Set[int],
                end: int, limit: int, mayFail: bool): bool = all {
    ver' = GallMem,
    st' = nums.mapBy(i => if (live.contains(i)) Live else if (soft.contains(i)) Soft else Absent),
    visible' = nums.mapBy(i => shown.contains(i)),
    T' = end, W' = end, MAX' = limit,
    winEnd' = end, callMax' = if (limit < end) limit else end,
    from' = 1, callCount' = 0, delivered' = List(),
    phase' = Reading, fired' = "init", delayed' = 0, stallWaits' = 0,
    unknownSet' = Set(), unknownRereads' = 0, failReason' = "none",
    lastWasDelayed' = false, flaky' = mayFail, lastUnknown' = false,
    capable' = true, kp' = Set(), vanished' = false, drainedRemembered' = false,
  }

  val safe = all4 and R5unknown and R8 and R8any and R8win and failOnlyOnLag and noUnboundedWait

  run absentEndTest = window(Set(1), Set(), Set(1), 2, 2, false)
    .then(readBatch)
    .expect(assert(safe and wEndShort and wGallHoleT and delivered == List(1) and delayed == 0))

  // Row 2 is absent. Only an Unknown answer can make the call retry.
  // Once a read answers Absent, the call stays successful for the rest of the trace.
  action retryUnknown(i: int): bool =
    if (phase == Succeeded) done
    else readBatch.expect(assert(safe and delivered == List(1) and
      (if (lastUnknown) phase == Waiting and delayed == i + 1 else phase == Succeeded)))
      .then(if (phase == Waiting) delayedRead else done)

  // Reproduce four consecutive Unknown answers with Quint 0.32.0 (Rust):
  // quint test windowedReplay_test.qnt --match unknownAtCapTest --seed 54
  // Row 1 is delivered on the first read and remains delivered when the fourth read fails the call.
  run unknownAtCapTest = window(Set(1), Set(), Set(1), 2, 2, true)
    .then(CAP.reps(i => retryUnknown(i)))
    .then(if (phase == Succeeded) done else readBatch)
    .expect(assert(safe and delivered == List(1) and
      (if (lastUnknown) wFailedOnUnknown and delayed == CAP else phase == Succeeded)))

  // The index returns one row, below BATCH, with another live row hidden above it.
  // Scanning the tail would wait; the model stops at max without remembering that row.
  run replayMaxTest = window(Set(1, 2), Set(), Set(1), 2, 1, false)
    .then(readBatch)
    .expect(assert(safe and phase == Succeeded and wStop and callCount == MAX
      and delivered == List(1) and kp == Set() and delayed == 0))

  run softEndAboveHiddenLiveTest = window(Set(1, 2), Set(3), Set(1, 3), 3, 3, false)
    .expect(wSoftAboveHiddenLive)
    .then(readBatch)
    .expect(assert(safe and phase == Succeeded and delivered == List(1)
      and requestedTo == 3 and 2 <= requestedTo and wKnownGap and not(R8anyFull)))

  // Multiple live rows (1 and 2) are remembered in kp. After CAP waits, vanish deletes both.
  // GallMem drains both vanished remembered rows in the same step and succeeds instead of
  // failing with recovery-event-timeout on an Absent row.
  action vanishAll(k: int): bool = all {
    (phase == Reading or phase == Waiting) and isGallMem(ver) and not(vanished),
    st' = nums.mapBy(i => if (i >= from and i <= k and st.get(i) == Live) Absent else st.get(i)),
    visible' = nums.mapBy(i => if (i >= from and i <= k and st.get(i) == Live) false else visible.get(i)),
    vanished' = true,
    ver' = ver, T' = T, W' = W, MAX' = MAX, flaky' = flaky, capable' = capable,
    phase' = phase, from' = from, delivered' = delivered, delayed' = delayed, lastWasDelayed' = lastWasDelayed,
    lastUnknown' = lastUnknown, fired' = "vanish", unchangedWindow,
  }

  run multipleRememberedDrainAtCapTest = window(Set(1, 2), Set(), Set(), 2, 2, false)
    .then(CAP.reps(_ => readBatch.then(delayedRead)))
    .expect(assert(safe and kp == Set(1, 2) and stallWaits == CAP and phase == Reading))
    .then(vanishAll(2))
    .then(readBatch)
    .expect(assert(safe and phase == Succeeded and delivered == List() and kp == Set() and wDrainedRemembered))

  // Index progress (a hidden row becoming visible and returned) resets stallWaits to 0
  // while delayed keeps counting total waits in the call.
  run stallResetOnIndexProgressTest = window(Set(1, 2), Set(), Set(), 2, 2, false)
    .then(readBatch)
    .expect(assert(safe and phase == Waiting and stallWaits == 1 and delayed == 1 and kp == Set(1, 2)))
    .then(delayedRead)
    .then(all {
      visible' = visible.set(1, true),
      fired' = "catchUp",
      phase' = phase, from' = from, delivered' = delivered, delayed' = delayed, lastWasDelayed' = lastWasDelayed,
      lastUnknown' = lastUnknown, unchangedWorld, unchangedWindow,
    })
    .then(readBatch)
    .expect(assert(safe and phase == Waiting and delivered == List(1) and stallWaits == 1 and delayed == 2 and wStallReset))
}
