// -*- mode: Bluespec; -*-
/** Deterministic physical-copy and BatchGetItem scenarios for PPD #1070. */
module delete_gsi_lag_batch_test {
  import delete_gsi_lag_batch.* from "./delete_gsi_lag_batch"

  pure def rows(s1: RowSt, s2: RowSt, s3: RowSt): int -> RowSt =
    Map(1 -> s1, 2 -> s2, 3 -> s3)

  pure def vis(v1: bool, v2: bool, v3: bool): int -> bool =
    Map(1 -> v1, 2 -> v2, 3 -> v3)

  pure def caps(
    sequenceAttempts: int,
    physicalCalls: int,
    processedKeys: int,
    batchRetries: int,
    unknownRetries: int
  ): Limits = {
    sequenceAttempts: sequenceAttempts,
    physicalCalls: physicalCalls,
    processedKeys: processedKeys,
    batchRetries: batchRetries,
    unknownRetries: unknownRetries,
  }

  pure val openCaps: Limits = caps(10, 10, 6, 4, 2)

  action setup(
    v: Ver,
    m: Mode,
    hasLegacy: bool,
    hasFaults: bool,
    chosenLimits: Limits,
    current: int -> RowSt,
    legacy: int -> RowSt,
    currentVis: int -> bool,
    legacyVis: int -> bool
  ): bool = {
    val initial = { current: current, legacy: legacy }
    all {
      ver' = v,
      mode' = m,
      legacyEnabled' = hasLegacy,
      faults' = hasFaults,
      limits' = chosenLimits,
      initialStore' = initial,
      store' = initial,
      visibility' = { current: currentVis, legacy: legacyVis },
      observedKeys' = Set(),
      discovery' = {
        pending: Set(),
        unknown: Set(),
        unprocessedUnknown: Set(),
        failedUnknown: Set(),
        resolvedKeys: Set(),
        discoveredKeys: Set(),
        processedKeys: Set(),
        retriesBySeq: nums.mapBy(_ => 0),
        visibleRangeAttempts: 0,
        sequenceAttempts: 0,
        physicalCalls: 0,
        batchRetries: 0,
        sawUnprocessedRetry: false,
        sawUnknownRetry: false,
      },
      phase' = Start,
      failReason' = "none",
    }
  }

  run softDeleteReadsBothPhysicalCopiesTest =
    setup(
      Fixed, SoftMode, true, false, openCaps,
      rows(Soft, Absent, Absent), rows(Live, Absent, Absent),
      vis(true, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set(), Set()))
      .then(batchReadWith(Set(2, 3), Set(), Set()))
      .then(finishProbing)
      .then(executeDelete)
      .expect(
        phase == Succeeded and store.current.get(1) == Soft and store.legacy.get(1) == Soft and
        Set((1, Current), (1, Legacy)).subseteq(discovery.resolvedKeys) and wDualCopyCaught
      )

  run visibleLiveDoesNotHideUnobservedLegacyTest =
    setup(
      Fixed, SoftMode, true, false, openCaps,
      rows(Live, Absent, Absent), rows(Live, Absent, Absent),
      vis(true, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set(), Set()))
      .then(batchReadWith(Set(2, 3), Set(), Set()))
      .then(finishProbing)
      .then(executeDelete)
      .expect(
        phase == Succeeded and store.current.get(1) == Soft and store.legacy.get(1) == Soft and
        discovery.resolvedKeys.contains((1, Current)) and discovery.resolvedKeys.contains((1, Legacy)) and
        noLaggingLiveMissed
      )

  run hardDeleteReadsSoftOnlySequenceAndKeepsTrueHighestTest =
    setup(
      Fixed, HardMode, true, false, openCaps,
      rows(Live, Soft, Live), rows(Absent, Live, Absent),
      vis(true, true, true), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1, 2), Set(), Set()))
      .then(batchReadWith(Set(3), Set(), Set()))
      .then(finishProbing)
      .then(executeDelete)
      .expect(
        phase == Succeeded and store.current.get(1) == Absent and store.current.get(2) == Soft and
        store.current.get(3) == Tombstone and store.legacy.get(2) == Absent and
        noLaggingLiveMissed and tombstoneAtTrueHighest
      )

  run maximumBatchAndPhysicalKeyBoundaryTest =
    setup(
      Fixed, SoftMode, true, false, openCaps,
      rows(Live, Live, Live), rows(Absent, Absent, Absent),
      vis(false, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1, 2), Set(), Set()))
      .then(batchReadWith(Set(3), Set(), Set()))
      .then(finishProbing)
      .then(executeDelete)
      .expect(
        phase == Succeeded and discovery.sequenceAttempts == 3 and discovery.physicalCalls == 2 and
        discovery.processedKeys.size() == 6 and noLaggingLiveMissed and
        boundedBatchSequenceAttempts and boundedBatchPhysicalCalls and boundedBatchProcessedKeys
      )

  run unprocessedLegacyKeyIsRetriedAndRecoveredTest =
    setup(
      Fixed, SoftMode, true, true, openCaps,
      rows(Absent, Absent, Absent), rows(Live, Absent, Absent),
      vis(false, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set(), Set((1, Legacy))))
      .then(batchReadWith(Set(1), Set(), Set()))
      .then(batchReadWith(Set(2, 3), Set(), Set()))
      .then(finishProbing)
      .then(executeDelete)
      .expect(
        phase == Succeeded and store.legacy.get(1) == Soft and discovery.physicalCalls == 3 and
        discovery.batchRetries == 1 and discovery.retriesBySeq.get(1) == 1 and
        wUnprocessedRetriedAndRecovered and noUnresolvedUnknownOnSuccess
      )

  run unknownPhysicalKeyIsRetriedAndRecoveredTest =
    setup(
      Fixed, SoftMode, true, true, openCaps,
      rows(Absent, Absent, Absent), rows(Live, Absent, Absent),
      vis(false, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set((1, Current)), Set()))
      .then(batchReadWith(Set(1), Set(), Set()))
      .then(batchReadWith(Set(2, 3), Set(), Set()))
      .then(finishProbing)
      .then(executeDelete)
      .expect(
        phase == Succeeded and store.legacy.get(1) == Soft and discovery.physicalCalls == 3 and
        discovery.batchRetries == 1 and discovery.retriesBySeq.get(1) == 1 and
        wUnknownRetriedAndRecovered and noUnresolvedUnknownOnSuccess
      )

  run persistentUnknownFailsWithoutMutationTest =
    setup(
      Fixed, SoftMode, true, true, caps(10, 10, 6, 4, 1),
      rows(Absent, Absent, Absent), rows(Live, Absent, Absent),
      vis(false, false, false), vis(true, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set((1, Legacy)), Set()))
      .then(batchReadWith(Set(1), Set((1, Legacy)), Set()))
      .then(failOnUnknownCap)
      .expect(phase == Failed and failReason == "unknownCap" and noMutationOnDiscoveryFailure)

  run sequenceAttemptBudgetFailsWithoutMutationTest =
    setup(
      Fixed, SoftMode, false, false, caps(1, 10, 6, 4, 2),
      rows(Live, Live, Absent), rows(Absent, Absent, Absent),
      vis(false, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set(), Set()))
      .then(failOnSequenceAttemptBudget)
      .expect(phase == Failed and failReason == "sequenceAttemptBudget" and noMutationOnDiscoveryFailure)

  run physicalCallBudgetFailsWithoutMutationTest =
    setup(
      Fixed, SoftMode, false, false, caps(10, 1, 6, 4, 2),
      rows(Live, Live, Absent), rows(Absent, Absent, Absent),
      vis(true, true, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set(), Set()))
      .then(failOnPhysicalCallBudget)
      .expect(phase == Failed and failReason == "physicalCallBudget" and noMutationOnDiscoveryFailure)

  run processedKeyBudgetFailsWithoutMutationTest =
    setup(
      Fixed, SoftMode, true, false, caps(10, 10, 2, 4, 2),
      rows(Live, Live, Absent), rows(Absent, Absent, Absent),
      vis(false, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(failOnProcessedKeyBudgetWith(Set(1, 2)))
      .expect(phase == Failed and failReason == "processedKeyBudget" and noMutationOnDiscoveryFailure)

  run batchRetryBudgetFailsWithoutMutationTest =
    setup(
      Fixed, SoftMode, true, true, caps(10, 10, 6, 1, 2),
      rows(Live, Live, Absent), rows(Absent, Absent, Absent),
      vis(true, true, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1, 2), Set((1, Current), (2, Current)), Set()))
      .then(failOnBatchRetryBudget)
      .expect(phase == Failed and failReason == "batchRetryBudget" and noMutationOnDiscoveryFailure)

  /** Visible-range attempts and keys use range-proportional allowances, not the fixed probe allowances. */
  run visibleRangeBeyondProbeAttemptBudgetTest =
    setup(
      Fixed, SoftMode, false, false, caps(1, 10, 1, 4, 2),
      rows(Live, Live, Live), rows(Absent, Absent, Absent),
      vis(true, true, true), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set(), Set()))
      .then(batchReadWith(Set(2), Set(), Set()))
      .then(batchReadWith(Set(3), Set(), Set()))
      .then(finishProbing)
      .then(executeDelete)
      .expect(
        phase == Succeeded and discovery.visibleRangeAttempts == 3 and discovery.sequenceAttempts == 0 and
        discovery.processedKeys.size() == 3 and noLaggingLiveMissed and noUnresolvedUnknownOnSuccess and
        boundedBatchSequenceAttempts and boundedBatchProcessedKeys
      )

  /** Observed confirmations do not enlarge the fixed allowance available to missing-row probes. */
  run visibleRangeDoesNotRaiseProbeBudgetTest =
    setup(
      Fixed, SoftMode, false, false, caps(1, 10, 3, 4, 2),
      rows(Live, Live, Live), rows(Absent, Absent, Absent),
      vis(true, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set(), Set()))
      .then(batchReadWith(Set(2), Set(), Set()))
      .then(failOnSequenceAttemptBudget)
      .expect(
        phase == Failed and failReason == "sequenceAttemptBudget" and
        discovery.visibleRangeAttempts == 1 and discovery.sequenceAttempts == 1 and noMutationOnDiscoveryFailure
      )

  /** A retry of an observed sequence uses the independent retry and fixed-attempt allowances. */
  run visibleRangeUnknownRetryUsesIndependentBudgetTest =
    setup(
      Fixed, SoftMode, false, true, caps(1, 10, 3, 1, 1),
      rows(Live, Live, Live), rows(Absent, Absent, Absent),
      vis(true, true, true), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set((1, Current)), Set()))
      .then(batchReadWith(Set(1), Set(), Set()))
      .then(batchReadWith(Set(2, 3), Set(), Set()))
      .then(finishProbing)
      .then(executeDelete)
      .expect(
        phase == Succeeded and discovery.visibleRangeAttempts == 3 and discovery.sequenceAttempts == 1 and
        discovery.batchRetries == 1 and discovery.retriesBySeq.get(1) == 1 and
        wUnknownRetriedAndRecovered and noUnresolvedUnknownOnSuccess
      )

  run highestRowAbsentViolatesTombstoneInvariantTest =
    setup(
      HighestRowAbsent, HardMode, true, false, openCaps,
      rows(Live, Live, Live), rows(Live, Live, Live),
      vis(true, true, true), vis(true, true, true)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1, 2), Set(), Set()))
      .then(batchReadWith(Set(3), Set(), Set()))
      .then(finishProbing)
      .then(succeedWithHighestAbsent)
      .expect(
        phase == Succeeded and store.current.get(3) == Absent and store.legacy.get(3) == Absent and
        noLaggingLiveMissed and not(tombstoneAtTrueHighest)
      )

  run unobservedLegacyAsAbsentReproducesBugTest =
    setup(
      UnobservedLegacyAsAbsent, SoftMode, true, false, openCaps,
      rows(Soft, Absent, Absent), rows(Live, Absent, Absent),
      vis(true, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(2, 3), Set(), Set()))
      .then(finishProbing)
      .then(executeDelete)
      .expect(phase == Succeeded and store.legacy.get(1) == Live and not(noLaggingLiveMissed))

  run unprocessedAsAbsentReproducesBugTest =
    setup(
      UnprocessedAsAbsent, SoftMode, true, true, openCaps,
      rows(Soft, Absent, Absent), rows(Live, Absent, Absent),
      vis(true, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set(), Set((1, Legacy))))
      .then(batchReadWith(Set(2, 3), Set(), Set()))
      .then(finishProbing)
      .then(executeDelete)
      .expect(phase == Succeeded and store.legacy.get(1) == Live and not(noLaggingLiveMissed))

  run noBudgetCapsExceedsIndependentRequestBudgetsTest =
    setup(
      NoBatchBudgetCaps, SoftMode, false, false, caps(1, 1, 1, 4, 2),
      rows(Live, Live, Live), rows(Absent, Absent, Absent),
      vis(false, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1, 2), Set(), Set()))
      .then(batchReadWith(Set(3), Set(), Set()))
      .expect(
        not(boundedBatchSequenceAttempts) and not(boundedBatchPhysicalCalls) and
        not(boundedBatchProcessedKeys)
      )

  run noBudgetCapsExceedsRetryBudgetsTest =
    setup(
      NoBatchBudgetCaps, SoftMode, false, true, caps(10, 10, 6, 0, 0),
      rows(Live, Absent, Absent), rows(Absent, Absent, Absent),
      vis(false, false, false), vis(false, false, false)
    )
      .then(gsiQuery)
      .then(batchReadWith(Set(1), Set((1, Current)), Set()))
      .then(batchReadWith(Set(1), Set((1, Current)), Set()))
      .expect(not(boundedBatchRetries) and not(boundedUnknownRetries))
}
