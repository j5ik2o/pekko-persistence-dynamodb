// -*- mode: Bluespec; -*-
/**
 * Deterministic scenario tests for delete_gsi_lag.qnt (PPD #1070).
 * Every `run` ends in `Test` as required by tools/quint-check-specs.sh.
 */
module delete_gsi_lag_test {
  import delete_gsi_lag.* from "./delete_gsi_lag"

  pure def mkState(s1: RowSt, s2: RowSt, s3: RowSt, s4: RowSt, s5: RowSt): int -> RowSt =
    Map(1 -> s1, 2 -> s2, 3 -> s3, 4 -> s4, 5 -> s5)

  pure def mkVis(v1: bool, v2: bool, v3: bool, v4: bool, v5: bool): int -> bool =
    Map(1 -> v1, 2 -> v2, 3 -> v3, 4 -> v4, 5 -> v5)

  action setupWithHead(
    v: Ver,
    m: Mode,
    h: bool,
    hp: bool,
    t: int,
    f: bool,
    initMap: int -> RowSt,
    visMap: int -> bool
  ): bool = all {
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

  action setup(
    v: Ver,
    m: Mode,
    h: bool,
    t: int,
    f: bool,
    initMap: int -> RowSt,
    visMap: int -> bool
  ): bool = setupWithHead(v, m, h, true, t, f, initMap, visMap)

  // 1. Issue #1070 Shape A (tail lag: 1..5 live, GSI sees 1..3, 4..5 lag) on SoftMode
  run softDeleteCatchesTailLagTest = {
    val s0 = mkState(Live, Live, Live, Live, Live)
    val v0 = mkVis(true, true, true, false, false)
    setup(Fixed, SoftMode, false, 5, false, s0, v0)
      .then(gsiQuery)
      .then(gsiHighestQuery)
      .then(skipHeadRead)
      .then(beginProbing)
      .then(probeStatic)
      .then(probeStatic)
      .then(finishProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(noLaggingLiveMissed),
        assert(softBodyAndRangePreserved),
        assert(caughtTailLag),
        assert(nums.forall(s => st.get(s) == Soft)),
        assert(strongReads == 2),
        step or true,
      })
  }

  // 2. Issue #1070 Shape B (interior hole lag: 1..5 live, GSI sees 1,2,3,5, 4 lags) on SoftMode
  run softDeleteCatchesInteriorHoleLagTest = {
    val s0 = mkState(Live, Live, Live, Live, Live)
    val v0 = mkVis(true, true, true, false, true)
    setup(Fixed, SoftMode, false, 5, false, s0, v0)
      .then(gsiQuery)
      .then(gsiHighestQuery)
      .then(skipHeadRead)
      .then(beginProbing)
      .then(probeStatic)
      .then(finishProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(noLaggingLiveMissed),
        assert(caughtHoleLag),
        assert(st.get(4) == Soft),
        assert(strongReads == 1),
        step or true,
      })
  }

  // 3. HardMode with tail lag (1..5 live, GSI sees 1..3, 4..5 lag): tombstone placed at true highest 5, not 3
  run hardDeleteTailLagTombstoneAtTrueHighestTest = {
    val s0 = mkState(Live, Live, Live, Live, Live)
    val v0 = mkVis(true, true, true, false, false)
    setup(Fixed, HardMode, false, 5, false, s0, v0)
      .then(gsiQuery)
      .then(skipHeadRead)
      .then(beginProbing)
      .then(probeStatic)
      .then(probeStatic)
      .then(finishProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(noLaggingLiveMissed),
        assert(tombstoneAtTrueHighest),
        assert(st.get(5) == Tombstone),
        assert(Set(1, 2, 3, 4).forall(s => st.get(s) == Absent)),
        step or true,
      })
  }

  // 4. HardMode preserves body-carrying Soft row even when lagging (PR #1077 H8 + #1070)
  run hardDeletePreservesLaggingSoftRowTest = {
    val s0 = mkState(Live, Live, Soft, Live, Absent)
    val v0 = mkVis(true, true, false, false, false)
    setup(Fixed, HardMode, false, 4, false, s0, v0)
      .then(gsiQuery)
      .then(skipHeadRead)
      .then(beginProbing)
      .then(probeStatic)
      .then(probeStatic)
      .then(finishProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(noLaggingLiveMissed),
        assert(tombstoneAtTrueHighest),
        assert(softBodyAndRangePreserved),
        assert(st.get(3) == Soft),
        assert(st.get(4) == Tombstone),
        assert(st.get(1) == Absent and st.get(2) == Absent),
        step or true,
      })
  }

  // 5. Empty GSI (all 1..3 lagging) + toSeq = UNBOUNDED with headEnabled = true -> JournalHead bound catches all 3
  run headBoundCatchesAllLaggingOnUnboundedDeleteTest = {
    val s0 = mkState(Live, Live, Live, Absent, Absent)
    val v0 = mkVis(false, false, false, false, false)
    setup(Fixed, SoftMode, true, UNBOUNDED, false, s0, v0)
      .then(gsiQuery)
      .then(gsiHighestQuery)
      .then(readHeadOk)
      .then(beginProbing)
      .then(probeStatic)
      .then(probeStatic)
      .then(probeStatic)
      .then(finishProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(usedHeadBound),
        assert(headSeq == 3),
        assert(noLaggingLiveMissed),
        assert(Set(1, 2, 3).forall(s => st.get(s) == Soft)),
        assert(strongReads == 3),
        step or true,
      })
  }

  // 6. Unbounded toSeq with headEnabled = false: forward probe catches lagging 4..5 and stops after 2 Absents or N
  run forwardProbeCatchesLaggingTailOnUnboundedDeleteTest = {
    val s0 = mkState(Live, Live, Live, Live, Absent)
    val v0 = mkVis(true, true, true, false, false)
    setup(Fixed, SoftMode, false, UNBOUNDED, false, s0, v0)
      .then(gsiQuery)
      .then(gsiHighestQuery)
      .then(skipHeadRead)
      .then(beginProbing)
      .then(probeForward) // reads 4 -> Live
      .then(probeForward) // reads 5 -> Absent (reaches N)
      .then(finishProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(usedForwardProbe),
        assert(caughtTailLag),
        assert(noLaggingLiveMissed),
        assert(Set(1, 2, 3, 4).forall(s => st.get(s) == Soft)),
        assert(st.get(5) == Absent),
        step or true,
      })
  }

  // 7. JournalHead read failure fails cleanly before any base-table mutation
  run headReadFailureMutatesNothingTest = {
    val s0 = mkState(Live, Live, Live, Absent, Absent)
    val v0 = mkVis(true, true, false, false, false)
    setup(Fixed, HardMode, true, UNBOUNDED, true, s0, v0)
      .then(gsiQuery)
      .then(readHeadFail)
      .then(all {
        assert(phase == Failed),
        assert(failReason == "headReadFailed"),
        assert(noMutationOnDiscoveryFailure),
        assert(st == s0),
        step or true,
      })
  }

  // 8. CurrentGsiOnly reproduces PPD #1070: returns Succeeded while leaving 4..5 Live
  run currentGsiOnlyReproducesBugTest = {
    val s0 = mkState(Live, Live, Live, Live, Live)
    val v0 = mkVis(true, true, true, false, false)
    setup(CurrentGsiOnly, SoftMode, false, 5, false, s0, v0)
      .then(gsiQuery)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(st.get(4) == Live and st.get(5) == Live),
        assert(not(noLaggingLiveMissed)),
        step or true,
      })
  }

  // 9. Boundary check: rows strictly above toSeq are never modified
  run rowsAboveToSeqUntouchedTest = {
    val s0 = mkState(Live, Live, Live, Live, Live)
    val v0 = mkVis(true, false, true, true, true)
    setup(Fixed, HardMode, true, 3, false, s0, v0)
      .then(gsiQuery)
      .then(readHeadOk)
      .then(beginProbing)
      .then(probeStatic) // probes hole 2
      .then(finishProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(noLaggingLiveMissed),
        assert(tombstoneAtTrueHighest),
        assert(softBodyAndRangePreserved),
        assert(st.get(1) == Absent and st.get(2) == Absent and st.get(3) == Tombstone),
        assert(st.get(4) == Live and st.get(5) == Live),
        step or true,
      })
  }

  // 10. Split GSI read: live query returns empty, row 1 catches up before highestSequenceNrUpTo -> strong read catches 1
  run splitGsiReadCatchesLaggingAnchorTest = {
    val s0 = mkState(Live, Absent, Absent, Absent, Absent)
    val v0 = mkVis(false, false, false, false, false)
    setup(Fixed, SoftMode, false, 1, false, s0, v0)
      .then(gsiQuery)
      .then(gsiCatchUpBetweenReads)
      .then(gsiHighestQuery)
      .then(skipHeadRead)
      .then(beginProbing)
      .then(probeStatic)
      .then(finishProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(splitGsiCaughtAnchor),
        assert(noLaggingLiveMissed),
        assert(st.get(1) == Soft),
        assert(strongReads == 1),
        step or true,
      })
  }

  // 11. Negative control: SkipUnconfirmedAnchor leaves row 1 Live on split GSI read
  run skipUnconfirmedAnchorReproducesSplitGsiBugTest = {
    val s0 = mkState(Live, Absent, Absent, Absent, Absent)
    val v0 = mkVis(false, false, false, false, false)
    setup(SkipUnconfirmedAnchor, SoftMode, false, 1, false, s0, v0)
      .then(gsiQuery)
      .then(gsiCatchUpBetweenReads)
      .then(gsiHighestQuery)
      .then(skipHeadRead)
      .then(beginProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(st.get(1) == Live),
        assert(not(noLaggingLiveMissed)),
        step or true,
      })
  }

  // 12. Missing JournalHead uses the bounded exhaustive tail in SoftMode.
  run missingHeadSoftFallbackTest = {
    val s0 = mkState(Live, Live, Live, Absent, Absent)
    val v0 = mkVis(true, false, false, false, false)
    setupWithHead(Fixed, SoftMode, true, false, 3, false, s0, v0)
      .then(gsiQuery)
      .then(gsiHighestQuery)
      .then(readHeadMissing)
      .then(beginProbing)
      .then(probeStatic)
      .then(probeStatic)
      .then(finishProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(usedMissingHeadFallback),
        assert(noLaggingLiveMissed),
        assert(Set(1, 2, 3).forall(s => st.get(s) == Soft)),
        assert(strongReads == 2),
        step or true,
      })
  }

  // 13. Empty GSI at the exhaustive boundary also completes in HardMode.
  run missingHeadHardFallbackEmptyGsiTest = {
    val s0 = mkState(Live, Absent, Live, Absent, Absent)
    val v0 = mkVis(false, false, false, false, false)
    setupWithHead(Fixed, HardMode, true, false, 3, false, s0, v0)
      .then(gsiQuery)
      .then(readHeadMissing)
      .then(beginProbing)
      .then(probeStatic)
      .then(probeStatic)
      .then(probeStatic)
      .then(finishProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(usedMissingHeadFallback),
        assert(tombstoneAtTrueHighest),
        assert(st.get(1) == Absent and st.get(2) == Absent and st.get(3) == Tombstone),
        assert(strongReads == 3),
        step or true,
      })
  }

  // 14. Missing JournalHead outside the exhaustive boundary fails without mutation.
  run missingHeadOutsideFallbackFailsTest = {
    val s0 = mkState(Live, Absent, Absent, Live, Absent)
    val v0 = mkVis(false, false, false, false, false)
    setupWithHead(Fixed, SoftMode, true, false, 4, false, s0, v0)
      .then(gsiQuery)
      .then(gsiHighestQuery)
      .then(readHeadMissing)
      .then(all {
        assert(phase == Failed),
        assert(failReason == "headMissing"),
        assert(noMutationOnDiscoveryFailure),
        assert(st == s0),
        step or true,
      })
  }

  // 15. Negative control: collapsing a missing JournalHead to zero leaves the hidden tail Live.
  run missingHeadAsZeroReproducesBugTest = {
    val s0 = mkState(Live, Live, Live, Live, Live)
    val v0 = mkVis(true, true, true, false, false)
    setupWithHead(MissingHeadAsZero, SoftMode, true, false, 5, false, s0, v0)
      .then(gsiQuery)
      .then(gsiHighestQuery)
      .then(readHeadMissing)
      .then(beginProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(st.get(4) == Live and st.get(5) == Live),
        assert(not(noLaggingLiveMissed)),
        step or true,
      })
  }

  // 16. The interior-hole mutant still reproduces the hole bug when no prefix can confound it.
  run noInteriorHoleProbeReproducesInteriorBugTest = {
    val s0 = mkState(Live, Live, Live, Absent, Absent)
    val v0 = mkVis(true, false, true, false, false)
    setup(NoInteriorHoleProbe, SoftMode, false, 3, false, s0, v0)
      .then(gsiQuery)
      .then(gsiHighestQuery)
      .then(skipHeadRead)
      .then(beginProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(st.get(2) == Live),
        assert(not(caughtHoleLag)),
        assert(not(noLaggingLiveMissed)),
        step or true,
      })
  }

  // 17. The same mutant no longer disables prefix discovery.
  run noInteriorHoleProbeKeepsPrefixProbeTest = {
    val s0 = mkState(Live, Live, Absent, Absent, Absent)
    val v0 = mkVis(false, true, false, false, false)
    setup(NoInteriorHoleProbe, SoftMode, false, 2, false, s0, v0)
      .then(gsiQuery)
      .then(gsiHighestQuery)
      .then(skipHeadRead)
      .then(beginProbing)
      .then(probeStatic)
      .then(finishProbing)
      .then(executeDelete)
      .then(all {
        assert(phase == Succeeded),
        assert(caughtPrefixLag),
        assert(noLaggingLiveMissed),
        assert(st.get(1) == Soft and st.get(2) == Soft),
        step or true,
      })
  }
}
