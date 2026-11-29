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
    phase' = Reading, fired' = "init", delayed' = 0, lastWasDelayed' = false,
    flaky' = mayFail, lastUnknown' = false, capable' = true, kp' = Set(), vanished' = false,
  }

  val safe = all4 and R8 and R8any and R8win and failOnlyOnLag and noUnboundedWait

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
}
