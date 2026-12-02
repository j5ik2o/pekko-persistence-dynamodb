// -*- mode: Bluespec; -*-
/**
 * Physical-copy and bounded-BatchGetItem model for PPD #1070.
 *
 * This complements delete_gsi_lag.qnt, which owns Head, tail, interior-hole, and prefix
 * exploration. This model fixes the bounded interior discovery at three abstract sequence
 * numbers and makes the two derivable physical keys explicit. A BatchGetItem round carries
 * at most two sequence numbers and therefore at most four physical keys.
 *
 * Source correspondence:
 *   - DeleteDiscovery.scala: GSI-observed confirmations and missing-row probe targets
 *   - DeleteDiscoveryBudget.scala: separate confirmation, probe, request, key, and retry budgets
 *   - JournalRowStore.scala: current/legacy keys, per-key classification, unprocessed keys
 *   - delete_gsi_lag_test.qnt: the other discovery regions and JournalHead behavior
 *
 * The model abstracts SDK rendering and item encoding. It covers the safety decision that no
 * sequence number is resolved until every required physical key is resolved. Unprocessed and
 * failed keys remain Unknown. Budget failures cannot mutate either copy.
 */
module delete_gsi_lag_batch {
  pure val N = 3
  pure val BATCH_SEQUENCE_LIMIT = 2
  pure val nums: Set[int] = 1.to(N)

  type RowSt = Live | Soft | Tombstone | Absent
  type Mode = SoftMode | HardMode
  type Copy = Current | Legacy
  type Key = (int, Copy)
  type Phase = Start | Probing | ReadyToExecute | Succeeded | Failed
  type Ver = Fixed | UnobservedLegacyAsAbsent | UnprocessedAsAbsent | NoBatchBudgetCaps | HighestRowAbsent

  type Store = {
    current: int -> RowSt,
    legacy: int -> RowSt,
  }

  type Visibility = {
    current: int -> bool,
    legacy: int -> bool,
  }

  type Limits = {
    sequenceAttempts: int,
    physicalCalls: int,
    processedKeys: int,
    batchRetries: int,
    unknownRetries: int,
  }

  type Discovery = {
    pending: Set[int],
    unknown: Set[int],
    unprocessedUnknown: Set[int],
    failedUnknown: Set[int],
    resolvedKeys: Set[Key],
    discoveredKeys: Set[Key],
    processedKeys: Set[Key],
    retriesBySeq: int -> int,
    // First attempts on GSI-observed sequences; probe attempts and every retry use sequenceAttempts.
    visibleRangeAttempts: int,
    sequenceAttempts: int,
    physicalCalls: int,
    batchRetries: int,
    sawUnprocessedRetry: bool,
    sawUnknownRetry: bool,
  }

  var ver: Ver
  var mode: Mode
  var legacyEnabled: bool
  var faults: bool
  var limits: Limits
  var initialStore: Store
  var store: Store
  var visibility: Visibility
  var observedKeys: Set[Key]
  var discovery: Discovery
  var phase: Phase
  var failReason: str

  pure def rowStOf(s: str): RowSt =
    if (s == "L") Live
    else if (s == "S") Soft
    else if (s == "T") Tombstone
    else Absent

  pure def maxOfSet(xs: Set[int]): int =
    xs.fold(0, (acc, x) => if (x > acc) x else acc)

  pure def isEligibleForHard(r: RowSt): bool = r == Live or r == Tombstone

  pure def isDeleted(r: RowSt): bool = r == Soft or r == Tombstone

  pure def expectedKeys(hasLegacy: bool, s: int): Set[Key] =
    if (hasLegacy) Set((s, Current), (s, Legacy)) else Set((s, Current))

  pure def stateAt(t: Store, k: Key): RowSt =
    if (k._2 == Current) t.current.get(k._1) else t.legacy.get(k._1)

  pure def visibleAt(v: Visibility, k: Key): bool =
    if (k._2 == Current) v.current.get(k._1) else v.legacy.get(k._1)

  pure def requiredKeys(v: Ver, hasLegacy: bool, observed: Set[Key], s: int): Set[Key] =
    expectedKeys(hasLegacy, s).filter(k =>
      v != UnobservedLegacyAsAbsent or k._2 != Legacy or observed.contains(k)
    )

  pure def requestedFor(
    v: Ver,
    hasLegacy: bool,
    observed: Set[Key],
    batch: Set[int]
  ): Set[Key] =
    batch.map(s => requiredKeys(v, hasLegacy, observed, s)).flatten()

  pure def gsiObservedSeqs(observed: Set[Key]): Set[int] = observed.map(k => k._1)

  // A first attempt on an observed sequence has a range-proportional allowance. Missing-row
  // probes and every retry, including a retry of an observed sequence, share the fixed allowance.
  pure def visibleFirstAttempts(observed: Set[Key], unknown: Set[int], batch: Set[int]): Set[int] =
    batch.filter(s => gsiObservedSeqs(observed).contains(s) and not(unknown.contains(s)))

  pure def fixedBudgetAttempts(observed: Set[Key], unknown: Set[int], batch: Set[int]): Set[int] =
    batch.exclude(visibleFirstAttempts(observed, unknown, batch))

  pure def visibleKeyAllowance(v: Ver, hasLegacy: bool, observed: Set[Key]): Set[Key] =
    requestedFor(v, hasLegacy, observed, gsiObservedSeqs(observed))

  pure def visibleProcessedKeys(observed: Set[Key], processed: Set[Key]): Set[Key] =
    processed.filter(k => gsiObservedSeqs(observed).contains(k._1))

  pure def probeProcessedKeys(observed: Set[Key], processed: Set[Key]): Set[Key] =
    processed.exclude(visibleProcessedKeys(observed, processed))

  pure def availableTargets(d: Discovery): Set[int] =
    if (d.unknown.size() > 0) d.unknown else d.pending

  pure def batchChoices(targets: Set[int]): Set[Set[int]] =
    targets.powerset().filter(b => b.size() > 0 and b.size() <= BATCH_SEQUENCE_LIMIT)

  action initWith(versions: Set[Ver], modes: Set[Mode]): bool = {
    nondet v = versions.oneOf()
    nondet m = modes.oneOf()
    nondet hasLegacy = Set(false, true).oneOf()
    nondet hasFaults = Set(false, true).oneOf()
    nondet restrictive = Set(false, true).oneOf()
    nondet rawCurrent = nums.setOfMaps(Set("L", "S", "T", "A")).oneOf()
    nondet rawLegacy = nums.setOfMaps(Set("L", "S", "T", "A")).oneOf()
    nondet rawCurrentVis = nums.setOfMaps(Set(false, true)).oneOf()
    nondet rawLegacyVis = nums.setOfMaps(Set(false, true)).oneOf()
    val currentMap = nums.mapBy(s => rowStOf(rawCurrent.get(s)))
    val legacyMap = nums.mapBy(s => if (hasLegacy) rowStOf(rawLegacy.get(s)) else Absent)
    val initial = { current: currentMap, legacy: legacyMap }
    val chosenLimits =
      if (restrictive) {
        sequenceAttempts: 1,
        physicalCalls: 1,
        processedKeys: 2,
        batchRetries: 1,
        unknownRetries: 1,
      } else {
        sequenceAttempts: 6,
        physicalCalls: 6,
        processedKeys: 6,
        batchRetries: 2,
        unknownRetries: 2,
      }
    all {
      ver' = v,
      mode' = m,
      legacyEnabled' = hasLegacy,
      faults' = hasFaults,
      limits' = chosenLimits,
      initialStore' = initial,
      store' = initial,
      visibility' = {
        current: nums.mapBy(s => currentMap.get(s) != Absent and rawCurrentVis.get(s)),
        legacy: nums.mapBy(s => hasLegacy and legacyMap.get(s) != Absent and rawLegacyVis.get(s)),
      },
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

  action init: bool = initWith(Set(Fixed), Set(SoftMode, HardMode))

  action initUnobservedLegacyAsAbsent: bool =
    initWith(Set(UnobservedLegacyAsAbsent), Set(SoftMode, HardMode))

  action initUnprocessedAsAbsent: bool =
    initWith(Set(UnprocessedAsAbsent), Set(SoftMode, HardMode))

  action initNoBatchBudgetCaps: bool =
    initWith(Set(NoBatchBudgetCaps), Set(SoftMode, HardMode))

  action initHighestRowAbsent: bool =
    initWith(Set(HighestRowAbsent), Set(HardMode))

  /** The GSI observes each visible physical copy independently. */
  action gsiQuery: bool = {
    val allKeys = nums.map(s => expectedKeys(legacyEnabled, s)).flatten()
    val observed = allKeys.filter(k => visibleAt(visibility, k))
    val fullyDeleted = nums.filter(s =>
      val required = requiredKeys(ver, legacyEnabled, observed, s)
      required.forall(k => observed.contains(k) and isDeleted(stateAt(store, k)))
    )
    val targets =
      if (mode == SoftMode) nums.filter(s => not(fullyDeleted.contains(s)))
      else nums
    all {
      phase == Start,
      observedKeys' = observed,
      discovery' = { ...discovery, pending: targets },
      phase' = if (targets.size() == 0) ReadyToExecute else Probing,
      ver' = ver,
      mode' = mode,
      legacyEnabled' = legacyEnabled,
      faults' = faults,
      limits' = limits,
      initialStore' = initialStore,
      store' = store,
      visibility' = visibility,
      failReason' = failReason,
    }
  }

  /**
   * One explicitly chosen batch response. Unknown and unprocessed keys are disjoint from the
   * keys conclusively resolved by this response. Retrying a sequence never erases the copies
   * that earlier rounds resolved.
   */
  action batchReadWith(batch: Set[int], unknownKeys: Set[Key], unprocessedKeys: Set[Key]): bool = {
    val available = availableTargets(discovery)
    val requested = requestedFor(ver, legacyEnabled, observedKeys, batch)
    val retrySeqs = batch.intersect(discovery.unknown)
    val effectivelyUnknown =
      if (ver == UnprocessedAsAbsent) unknownKeys else unknownKeys.union(unprocessedKeys)
    val confirmedNow = requested.exclude(unknownKeys.union(unprocessedKeys))
    val resolvedNow = requested.exclude(effectivelyUnknown)
    val visibleNow = visibleFirstAttempts(observedKeys, discovery.unknown, batch)
    val fixedNow = fixedBudgetAttempts(observedKeys, discovery.unknown, batch)
    val nextProcessed = discovery.processedKeys.union(requested)
    val nextResolved = discovery.resolvedKeys.union(resolvedNow)
    val resolvedSeqs = batch.filter(s =>
      requiredKeys(ver, legacyEnabled, observedKeys, s).subseteq(nextResolved)
    )
    val unresolvedSeqs = batch.exclude(resolvedSeqs)
    val nextUnknown = discovery.unknown.exclude(batch).union(unresolvedSeqs)
    val unprocessedNow = batch.filter(s =>
      ver != UnprocessedAsAbsent and requiredKeys(ver, legacyEnabled, observedKeys, s).intersect(unprocessedKeys).size() > 0
    )
    val failedNow = batch.filter(s =>
      requiredKeys(ver, legacyEnabled, observedKeys, s).intersect(unknownKeys).size() > 0
    )
    val nextRetries = retrySeqs.fold(discovery.retriesBySeq, (acc, s) => acc.set(s, acc.get(s) + 1))
    all {
      phase == Probing,
      batchChoices(available).contains(batch),
      unknownKeys.subseteq(requested),
      unprocessedKeys.subseteq(requested),
      faults or (unknownKeys.size() == 0 and unprocessedKeys.size() == 0),
      ver == NoBatchBudgetCaps or discovery.sequenceAttempts + fixedNow.size() <= limits.sequenceAttempts,
      ver == NoBatchBudgetCaps or
        discovery.visibleRangeAttempts + visibleNow.size() <= gsiObservedSeqs(observedKeys).size(),
      ver == NoBatchBudgetCaps or discovery.physicalCalls < limits.physicalCalls,
      ver == NoBatchBudgetCaps or
        visibleProcessedKeys(observedKeys, nextProcessed).size() <= visibleKeyAllowance(ver, legacyEnabled, observedKeys).size(),
      ver == NoBatchBudgetCaps or probeProcessedKeys(observedKeys, nextProcessed).size() <= limits.processedKeys,
      ver == NoBatchBudgetCaps or discovery.batchRetries + retrySeqs.size() <= limits.batchRetries,
      ver == NoBatchBudgetCaps or retrySeqs.forall(s => discovery.retriesBySeq.get(s) < limits.unknownRetries),
      discovery' = {
        pending: discovery.pending.exclude(resolvedSeqs),
        unknown: nextUnknown,
        unprocessedUnknown: discovery.unprocessedUnknown.exclude(batch).union(unprocessedNow),
        failedUnknown: discovery.failedUnknown.exclude(batch).union(failedNow),
        resolvedKeys: nextResolved,
        discoveredKeys: discovery.discoveredKeys.union(
          confirmedNow.filter(k => stateAt(store, k) != Absent)
        ),
        processedKeys: nextProcessed,
        retriesBySeq: nextRetries,
        visibleRangeAttempts: discovery.visibleRangeAttempts + visibleNow.size(),
        sequenceAttempts: discovery.sequenceAttempts + fixedNow.size(),
        physicalCalls: discovery.physicalCalls + 1,
        batchRetries: discovery.batchRetries + retrySeqs.size(),
        sawUnprocessedRetry: discovery.sawUnprocessedRetry or retrySeqs.intersect(discovery.unprocessedUnknown).size() > 0,
        sawUnknownRetry: discovery.sawUnknownRetry or retrySeqs.intersect(discovery.failedUnknown).size() > 0,
      },
      phase' = phase,
      failReason' = failReason,
      ver' = ver,
      mode' = mode,
      legacyEnabled' = legacyEnabled,
      faults' = faults,
      limits' = limits,
      initialStore' = initialStore,
      store' = store,
      visibility' = visibility,
      observedKeys' = observedKeys,
    }
  }

  action batchRead: bool = {
    nondet batch = batchChoices(availableTargets(discovery)).oneOf()
    val requested = requestedFor(ver, legacyEnabled, observedKeys, batch)
    nondet unknownKeys = (if (faults) requested.powerset() else Set(Set())).oneOf()
    nondet unprocessedKeys = (if (faults) requested.powerset() else Set(Set())).oneOf()
    batchReadWith(batch, unknownKeys, unprocessedKeys)
  }

  action finishProbing: bool = all {
    phase == Probing,
    discovery.pending.size() == 0,
    discovery.unknown.size() == 0,
    phase' = ReadyToExecute,
    discovery' = discovery,
    failReason' = failReason,
    ver' = ver,
    mode' = mode,
    legacyEnabled' = legacyEnabled,
    faults' = faults,
    limits' = limits,
    initialStore' = initialStore,
    store' = store,
    visibility' = visibility,
    observedKeys' = observedKeys,
  }

  action failOnUnknownCap: bool = all {
    phase == Probing,
    ver != NoBatchBudgetCaps,
    discovery.unknown.exists(s => discovery.retriesBySeq.get(s) >= limits.unknownRetries),
    phase' = Failed,
    failReason' = "unknownCap",
    discovery' = discovery,
    ver' = ver,
    mode' = mode,
    legacyEnabled' = legacyEnabled,
    faults' = faults,
    limits' = limits,
    initialStore' = initialStore,
    store' = store,
    visibility' = visibility,
    observedKeys' = observedKeys,
  }

  action failOnSequenceAttemptBudget: bool = all {
    phase == Probing,
    ver != NoBatchBudgetCaps,
    availableTargets(discovery).size() > 0,
    batchChoices(availableTargets(discovery)).forall(b =>
      discovery.sequenceAttempts + fixedBudgetAttempts(observedKeys, discovery.unknown, b).size() > limits.sequenceAttempts
    ),
    phase' = Failed,
    failReason' = "sequenceAttemptBudget",
    discovery' = discovery,
    ver' = ver,
    mode' = mode,
    legacyEnabled' = legacyEnabled,
    faults' = faults,
    limits' = limits,
    initialStore' = initialStore,
    store' = store,
    visibility' = visibility,
    observedKeys' = observedKeys,
  }

  action failOnPhysicalCallBudget: bool = all {
    phase == Probing,
    ver != NoBatchBudgetCaps,
    availableTargets(discovery).size() > 0,
    discovery.physicalCalls >= limits.physicalCalls,
    phase' = Failed,
    failReason' = "physicalCallBudget",
    discovery' = discovery,
    ver' = ver,
    mode' = mode,
    legacyEnabled' = legacyEnabled,
    faults' = faults,
    limits' = limits,
    initialStore' = initialStore,
    store' = store,
    visibility' = visibility,
    observedKeys' = observedKeys,
  }

  action failOnProcessedKeyBudgetWith(batch: Set[int]): bool = {
    val requested = requestedFor(ver, legacyEnabled, observedKeys, batch)
    val nextProcessed = discovery.processedKeys.union(requested)
    all {
      phase == Probing,
      ver != NoBatchBudgetCaps,
      batchChoices(availableTargets(discovery)).contains(batch),
      visibleProcessedKeys(observedKeys, nextProcessed).size() > visibleKeyAllowance(ver, legacyEnabled, observedKeys).size() or
        probeProcessedKeys(observedKeys, nextProcessed).size() > limits.processedKeys,
      phase' = Failed,
      failReason' = "processedKeyBudget",
      discovery' = discovery,
      ver' = ver,
      mode' = mode,
      legacyEnabled' = legacyEnabled,
      faults' = faults,
      limits' = limits,
      initialStore' = initialStore,
      store' = store,
      visibility' = visibility,
      observedKeys' = observedKeys,
    }
  }

  action failOnProcessedKeyBudget: bool = {
    nondet batch = batchChoices(availableTargets(discovery)).oneOf()
    failOnProcessedKeyBudgetWith(batch)
  }

  action failOnBatchRetryBudget: bool = all {
    phase == Probing,
    ver != NoBatchBudgetCaps,
    discovery.unknown.size() > 0,
    discovery.batchRetries + discovery.unknown.size() > limits.batchRetries,
    phase' = Failed,
    failReason' = "batchRetryBudget",
    discovery' = discovery,
    ver' = ver,
    mode' = mode,
    legacyEnabled' = legacyEnabled,
    faults' = faults,
    limits' = limits,
    initialStore' = initialStore,
    store' = store,
    visibility' = visibility,
    observedKeys' = observedKeys,
  }

  /** Negative control: report success after deleting every copy, including the true highest row. */
  action succeedWithHighestAbsent: bool = all {
    phase == ReadyToExecute,
    ver == HighestRowAbsent,
    nums.exists(s => isEligibleForHard(initialStore.current.get(s)) or isEligibleForHard(initialStore.legacy.get(s))),
    store' = { current: nums.mapBy(_ => Absent), legacy: nums.mapBy(_ => Absent) },
    phase' = Succeeded,
    failReason' = failReason,
    ver' = ver,
    mode' = mode,
    legacyEnabled' = legacyEnabled,
    faults' = faults,
    limits' = limits,
    initialStore' = initialStore,
    visibility' = visibility,
    observedKeys' = observedKeys,
    discovery' = discovery,
  }

  /** Both physical copies of every observed or discovered eligible sequence are executed. */
  action executeDelete: bool = {
    val observedCandidates = observedKeys.filter(k =>
      if (mode == SoftMode) stateAt(store, k) == Live else isEligibleForHard(stateAt(store, k))
    ).map(k => k._1)
    val discoveredCandidates = discovery.discoveredKeys.filter(k =>
      if (mode == SoftMode) stateAt(store, k) == Live else isEligibleForHard(stateAt(store, k))
    ).map(k => k._1)
    val candidates = observedCandidates.union(discoveredCandidates)
    val eligibleSeqs = nums.filter(s =>
      candidates.contains(s) and
        (isEligibleForHard(store.current.get(s)) or isEligibleForHard(store.legacy.get(s)))
    )
    val highest = maxOfSet(eligibleSeqs)
    val nextCurrent =
      if (mode == SoftMode) {
        nums.mapBy(s =>
          if (candidates.contains(s) and store.current.get(s) == Live) Soft else store.current.get(s)
        )
      } else if (highest == 0) store.current
      else {
        nums.mapBy(s =>
          if (s == highest and isEligibleForHard(store.current.get(s))) Tombstone
          else if (s < highest and eligibleSeqs.contains(s) and isEligibleForHard(store.current.get(s))) Absent
          else store.current.get(s)
        )
      }
    val nextLegacy =
      if (mode == SoftMode) {
        nums.mapBy(s =>
          if (candidates.contains(s) and store.legacy.get(s) == Live) Soft else store.legacy.get(s)
        )
      } else if (highest == 0) store.legacy
      else {
        nums.mapBy(s =>
          if (s == highest and isEligibleForHard(store.legacy.get(s))) Tombstone
          else if (s < highest and eligibleSeqs.contains(s) and isEligibleForHard(store.legacy.get(s))) Absent
          else store.legacy.get(s)
        )
      }
    all {
      phase == ReadyToExecute,
      store' = { current: nextCurrent, legacy: nextLegacy },
      phase' = Succeeded,
      failReason' = failReason,
      discovery' = discovery,
      ver' = ver,
      mode' = mode,
      legacyEnabled' = legacyEnabled,
      faults' = faults,
      limits' = limits,
      initialStore' = initialStore,
      visibility' = visibility,
      observedKeys' = observedKeys,
    }
  }

  action step: bool = any {
    gsiQuery,
    batchRead,
    finishProbing,
    failOnUnknownCap,
    failOnSequenceAttemptBudget,
    failOnPhysicalCallBudget,
    failOnProcessedKeyBudget,
    failOnBatchRetryBudget,
    succeedWithHighestAbsent,
    executeDelete,
  }

  /** I1: no current or legacy Live copy remains after success. */
  val noLaggingLiveMissed: bool =
    phase == Succeeded implies
      nums.forall(s => store.current.get(s) != Live and store.legacy.get(s) != Live)

  /** I2: hard delete chooses the true highest eligible sequence across both copies. */
  val tombstoneAtTrueHighest: bool =
    (phase == Succeeded and mode == HardMode) implies {
      val eligible = nums.filter(s =>
        isEligibleForHard(initialStore.current.get(s)) or isEligibleForHard(initialStore.legacy.get(s))
      )
      if (eligible.size() == 0) store == initialStore
      else {
        val highest = maxOfSet(eligible)
        eligible.forall(s =>
          (not(isEligibleForHard(initialStore.current.get(s))) or
            (if (s == highest) store.current.get(s) == Tombstone else store.current.get(s) == Absent)) and
          (not(isEligibleForHard(initialStore.legacy.get(s))) or
            (if (s == highest) store.legacy.get(s) == Tombstone else store.legacy.get(s) == Absent))
        )
      }
    }

  /** I3: body-carrying Soft copies survive, and Soft mode never turns Live into Absent. */
  val softBodyPreserved: bool =
    nums.forall(s =>
      (initialStore.current.get(s) == Soft implies store.current.get(s) == Soft) and
      (initialStore.legacy.get(s) == Soft implies store.legacy.get(s) == Soft) and
      (mode == SoftMode implies
        (initialStore.current.get(s) == Live implies Set(Live, Soft).contains(store.current.get(s))) and
        (initialStore.legacy.get(s) == Live implies Set(Live, Soft).contains(store.legacy.get(s))))
    )

  /** I4: success cannot leave an unresolved sequence or physical key. */
  val noUnresolvedUnknownOnSuccess: bool =
    phase == Succeeded implies
      discovery.pending.size() == 0 and discovery.unknown.size() == 0

  /** I5: every discovery failure leaves both physical maps unchanged. */
  val noMutationOnDiscoveryFailure: bool =
    phase == Failed implies store == initialStore

  val boundedBatchSequenceAttempts: bool =
    discovery.sequenceAttempts <= limits.sequenceAttempts and
      discovery.visibleRangeAttempts <= gsiObservedSeqs(observedKeys).size()

  val boundedBatchPhysicalCalls: bool =
    discovery.physicalCalls <= limits.physicalCalls

  val boundedBatchProcessedKeys: bool =
    visibleProcessedKeys(observedKeys, discovery.processedKeys).size() <=
      visibleKeyAllowance(ver, legacyEnabled, observedKeys).size() and
    probeProcessedKeys(observedKeys, discovery.processedKeys).size() <= limits.processedKeys

  val boundedBatchRetries: bool =
    discovery.batchRetries <= limits.batchRetries

  val boundedUnknownRetries: bool =
    nums.forall(s => discovery.retriesBySeq.get(s) <= limits.unknownRetries)

  val wBatchSucceeded: bool =
    phase == Succeeded and discovery.physicalCalls > 0

  val wVisibleRangeBeyondProbeBudget: bool =
    phase == Succeeded and discovery.visibleRangeAttempts > limits.sequenceAttempts

  val wDualCopyCaught: bool =
    phase == Succeeded and legacyEnabled and nums.exists(s =>
      initialStore.current.get(s) == Soft and initialStore.legacy.get(s) == Live and
      discovery.resolvedKeys.contains((s, Current)) and discovery.resolvedKeys.contains((s, Legacy)) and
      store.legacy.get(s) != Live
    )

  val wUnprocessedRetriedAndRecovered: bool =
    phase == Succeeded and discovery.sawUnprocessedRetry

  val wUnknownRetriedAndRecovered: bool =
    phase == Succeeded and discovery.sawUnknownRetry

  val wFailedOnUnknownCap: bool =
    phase == Failed and failReason == "unknownCap"

  val wFailedOnSequenceAttemptBudget: bool =
    phase == Failed and failReason == "sequenceAttemptBudget"

  val wFailedOnPhysicalCallBudget: bool =
    phase == Failed and failReason == "physicalCallBudget"

  val wFailedOnProcessedKeyBudget: bool =
    phase == Failed and failReason == "processedKeyBudget"

  val wFailedOnBatchRetryBudget: bool =
    phase == Failed and failReason == "batchRetryBudget"
}
