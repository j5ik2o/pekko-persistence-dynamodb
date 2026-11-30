# Hard delete and the recovered sequence number

Stage 4b-2 of [#1004](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1004) starts at `d216e6e3`, the merge of [#1073](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1073). The Scala regression tests are in commit `ec72e88e`. The design change in `design.patch` applies to the design.md with SHA-256 `15b4bf196f272c62d4c3ee4ad9ef4ba448b44f04cfcc87605d7a2557a9ec1b65`. Apply it with `patch -p1 < design.patch` in a directory containing a copy of that file.

The index supplies candidate keys. Before a mutation, a candidate can have become a soft-deleted row whose binary message is still present. The condition on the mutation must protect that message and every other attribute. If this row retains the highest number, checking that it still qualifies and removing another live copy must be atomic. A preceding strong read alone permits deletion of the last copy. An unavailable atomic operation, an unknown observation, or a foreign owner stops subsequent deletion.

## Executable specifications

| File | Coverage |
| --- | --- |
| `hardDeleteHighest.qnt` | The original model, including writes, recovery, failed writes and undo, two overlapping deletes, crashes, retries, legacy keys, and its negative controls. |
| `indexedDelete.qnt` | The physical rows for sequence 2 under two keys and sequence 1 under one key. The captured index page, strong-read snapshot, and current table can differ. Each mutation compares its immediate before and after images. H8 protects soft rows created after capture, including bytes and an opaque value representing the other attributes. |
| `indexedDelete_test.qnt` | Twenty deterministic traces cover highest, copy and lower-row preservation, keeper invalidation, incomplete or omitted candidates, foreign or malformed rows, a copy changing after classification, partial failure followed by retry, and a legacy row appearing after both strong reads. |

The combined run exercises the original designLeg invariants H1/H2/H3/H4/H6/H7/H8 alongside physical-row H8, foreign/malformed-row preservation, retaining sequence 2 during a mutation, avoiding new duplicates, preserving the soft keeper when removing its copy, and stopping on an unclassified failure. The two state machines sample independently. This checks both sets of invariants and makes no claim of a formal refinement proof. The original sequence-number model still supplies the write/recovery semantics. In the physical model the environment can change an owner, a sequence number, an attribute, or a row's existence between steps. The hard delete is accountable for its own effects on those rows. Index omission, incomplete candidates, and read failure have separate traces.

With Quint 0.32.0, typechecking passed and all 20 fixed traces passed. The combined run with seed `0x4b11` sampled 30,000 traces of up to 30 steps without a violation. The baseline `current` violated H1. The `unguarded` physical model violated H8. The commands and seeds are in `ci-runs.txt`. Run `quint test indexedDelete_test.qnt --seed 42` from this directory for the fixed traces.

### Copy becomes soft after the highest Update

At `2bac11a5f677bfbec385e701fbc49e7bd435a00f`, the new `copySoftensAfterUpdateTest` failed immediately after `copies`. Continuing through `rest` produced `done` with the original safety predicate true. Sequence 2 still had an empty tombstone and a soft copy with bytes `[7, 1]` and attribute value 99. Sequence 1 was absent.

In the revised trace the copy transaction rejects the changed target. A classified cancellation re-enters `inspect` with the original index. The subsequent transaction verifies the soft keeper and deletes the old tombstone together. Only then does the lower row disappear. The other fixed schedules cover missing cancellation reasons, an unclassifiable row on reread, loss of the newly selected keeper, preservation of both distinct soft rows, and three rejected copy attempts. Keeping both existing soft rows preserves the data on which migration can report Conflict.

The combined run includes `copyResolved` at the boundary between copy cleanup and lower deletion. Substituting the old `copies` action made that property false on the fixed schedule while the lower row was still present. The two negative-control commands in `ci-runs.txt` also found violations of H1 and H8 respectively.

## DynamoDB Local condition trial

`retained_row_trial.py` uses boto3 against a **private local DynamoDB port** and creates a uniquely named trial table. It supplies the captured keys directly to reproduce an interleaving without depending on GSI propagation time. It compares stored maps, including binary values, tags, a write marker and creation metadata. To run it, start a dedicated DynamoDB Local instance and execute `python retained_row_trial.py PORT` with boto3 installed.

| Fixed input | Prior condition | Revised condition |
| --- | --- | --- |
| Soft highest, soft copy, soft lower, soft keeper plus live copy | 4 failed | 4 passed |
| Keeper removed before copy deletion, transaction unavailable, copy softens after classification | 3 failed | 3 passed |
| Read failure, missing body | 2 failed | 2 passed |
| Foreign highest row, partial delete followed by retry | 2 passed | 2 passed |
| Copy becomes soft after Update, complete or missing cancellation reasons | 2 failed | 2 passed |

The two post-Update Local trials observed cancellation reasons in request order, `None` for the keeper check and `ConditionalCheckFailed` for the copy Delete. With the complete response, the trial reread both keys and observed the soft row alone before sending the lower Delete. Injecting an empty reason list preserved both highest rows and sent zero lower requests. The revised trial passed all 16 scenarios and the lower GSI retry.

In the stale-highest Scala fixture the underlying Update replaced the seven bytes of `payload` with an empty Binary. The copy Delete removed all seven bytes along with the row. The standard driver on DynamoDB Local removed a lower soft-deleted row with an 86-byte serialized message. When the current soft keeper was removed immediately before deleting its live copy, the old operation removed that copy as well. The revised trial's transaction rejected the operation and preserved the copy and the lower row. It also checked the copy's state in the transaction before marking a different row when classification could have become stale.

The trial isolates the conditions and checks orderly lower deletes with a fresh GSI query on retry. The Scala tests separately cover a bounded fallback Put after positive absence checks, reclassification after rejection, and real undo ordering. The repository's current transactional capability matrix admits v2. The binding must fail a path requiring atomic verification if it cannot perform that verification. The prototype exercises this failure with an injected unavailable transaction. Independent comparison of the design with the eventual SDK bindings remains due before enabling the new path.

## Independent-review revisions

The four findings were reproduced against `f62a0e216cdc0a391e0e1d7e97bbbacef82e7cc4`, including the tests from `ec72e88ea64232115016d9610c04900979a4c640`. The design patch applies to a private copy of the original specified above. Stage 4b-2 retains its initial estimate of 5, including both ordinary v2 SDK paths and the DAO retry.

| Finding | Before | Revised contract and observation |
| --- | --- | --- |
| Known alternate key | Both keys read absent, then another writer installs the retained row. The conditional Put on the current key alone succeeds and leaves two rows. An Update on a previously live current key can also create an unnecessary tombstone. | Freeze the union of all indexed and derivable keys before mutation. The Local trials for late Put and Update cancel the transaction, preserve the entire retained row, create zero tombstones, and leave the lower row intact. Reclassification removes only the live copy. Both fixed Put schedules are executable in Quint. |
| Atomic capability | The current v2 driver issued zero keeper transactions on both SDK paths. Ordinary v1 reported successful deletion on two distinct known keys. The current DAO also accepted 102 seeded rows including 101 copies of the highest event. | M11 specifies the neutral check, planner, renderers, profiles, action limits and positional cancellation reasons. Local executes Check + Delete, Update or Put. The Scala tests intercept the real v2 sync/async commands and enforce their keys, the stored maps, and zero lower deletes on failure. A v1 SDK handler counts mutations. Unit cases exercise the two DAX profiles and incomplete, unrecognized and all-None cancellation reasons. |
| Transaction fixture | The old fixture returned TransactionCommitted(2) for an Update followed by a Delete with a false condition. | The same fixture test now observes a rejection at slot 1, both original maps, and a committed full update and removal when both conditions hold. An isolated compilation of the proposed ConditionCheck constructor exercised keeper rejection and success. Replace the test-only product extractor with the typed constructor upon wiring. Multi-key fallback tests inject cancellation at the Put slot of TransactWrite. |
| Partial delete and retry | The old DAO reported success after a lower row lost its message. The old lower Delete also removed the entire 86-byte serialized soft event. | With each queue setting the regression requires an empty highest tombstone at the first lower Delete, row 1 absent before Delete 2, and no request for row 3 after Delete 2 fails. Retry must delete row 3 under a newly indexed, non-resolver key. The isolated Local lower-row trial reproduced the old deletion through row 3 and the revised stop and retry using a new GSI page. |

Run the focused Scala regressions on the unwired product with these commands (the integration suites allocate their own Local ports).

```sh
sbt -batch 'journal-base/testOnly *JournalRowStoreSpec'
sbt -batch 'journal-v1/testOnly *PersistenceIdKeySpec -- -z "multi-key hard delete"'
sbt -batch 'journal-v2/testOnly *PersistenceIdKeySpec -- -z "retained soft row atomically" -z "lower delete fails" -z "lower indexed candidate" -z "oversized known key" -z "unindexed legacy key"'
```

On Scala 2.13.18 the store suite passed 65 and failed 19. The filtered v1 case and all 16 filtered v2 cases failed on their assertions or the missing fallback. All three suites completed. The revised Local trial passed 14 highest/copy/lower scenarios plus the GSI retry. The four hard-delete TCK suites are unchanged from the baseline below.

**Historical compatibility question (resolved below).** Existing v1 tests for changed resolver keys expect a successful hard delete even when K has multiple keys. Keeping those expectations together with the current v1 capability requires a product decision. A single distinct key can still use conditional Update or Put. The current profiles also reject multi-key operations on DAX. The known-key contract cannot cover an undiscoverable key written by another resolver. When several existing soft rows hold different payloads, all retain their original attributes and migration can still report a conflict. Any change to that saved-data policy needs separate approval.

## Baseline Scala results

The filtered hard-delete TCK reproduced `RecoverySuccess(0)` where it expected `RecoverySuccess(5)` before editing the repository tests. The following counts are from the regression runs on Scala 2.13.18, with one result per test. Expected failures belong to the product changes still to be implemented.

| Scope | Passed | Failed |
| --- | ---: | ---: |
| Four hard-delete TCK suites, v1/v2 sync/async, including refresh on v2 sync | 60 | 4 |
| JournalRowStoreSpec | 65 | 11 |
| v2 PersistenceIdKeySpec | 35 | 14 |
| v2 JournalKeyMigrationSpec, JournalHeadSpec, JournalHeadMigrationSpec and PersistenceIdKeyConflictSpec | 60 | 13 |
| v1 PersistenceIdKeySpec and PersistenceIdKeyConflictSpec | 30 | 5 |
| Four hard-delete example Counter suites | 0 | 4 |
| Wrapper/custom-driver fallback and queue controls | 23 | 0 |
| **Total** | **273** | **51** |

One opt-in JournalHead migration performance probe was canceled because C4_PERF was unset. The v1 key-conflict suite, v1 sync Counter and v2 key suite each completed individually after a transient Docker port-discovery abort. The schema checks passed 53/53, lint passed, and the affected test sources compiled on Scala 2.12.21, 2.13.18 and 3.6.4. The original head-only migration fixture explicitly removes the retained tombstone to continue exercising migration of a table left by older deployments.

The worker's full logs are under `target/s4b2/evidence/` in its worktree. The tests exercise the selected suites. The complete CI matrix and the independent design/implementation comparison belong to the integration step.

## Ordinary v1 wiring decision

A standard non-DAX v1 driver may confirm **two distinct known keys for one journal event** through its internal hard-delete capability. Derive the actions from the frozen set of indexed and derivable keys, the configured journal table, pid, sequence number and strong-read classifications. Validate the whole set before the first mutation. Never accept a caller-provided transaction, put two actions on the same key, or split a set to fit. Single-key operations keep their existing conditional path. Generic v1 transactions and both DAX profiles retain their existing capability checks. JournalHead still requires ordinary v2.

| Evidence | Scope |
| --- | --- |
| Fixed trial `78e704560d9181abf1ab8d692c65e7f251063026`, separately reproduced against Local 3.3.2 | Both SDK paths sent Check + Put, Check + Delete and Check + Check. A late soft row, missing keeper or softened target cancelled the pair. Both soft images survived, including different tags, and KeyMigration still reported Conflict. A 410 KiB Put failed at the service. |
| `v1-local/HighestUpdate.java` on Local 3.3.2 | Both SDK paths cancelled Check + Update on a late soft row and preserved both images. On absence the Update emptied the binary and removed tags and write-token. Checking that empty tombstone and deleting its live copy committed. An extra absence check at slot 3 cancelled the Delete atomically, then allowed it after removal. This single three-key schedule does not qualify three-key planning. An SDK response hook threw after a committed pair with SDK retries disabled; a strong Get returned the committed image. |

Service-only boundary probes committed 100 actions and rejected 101, and committed ten 390 KiB payloads and rejected eleven. Both rejected requests returned HTTP 400 ValidationException and left all candidate Put keys absent. The two-key product limit applies before these service limits.

Run `sbt -batch 'export journal-v1/Test/fullClasspath'` then `bash specs/hard-delete-highest/v1-local/run.sh` from the repository root (JDK 11+). The probe creates a private in-memory container on a dynamic loopback port. Its partition key stands for the entire physical key. Product suites must also establish the exact composite keys on the configured table.

For release review, previously successful multi-key deletes can now fail before mutation on DAX, a standard binding lacking this private capability, more than two known v1 keys, or a known action/size overflow. An unclassified cancellation or ambiguous response stops lower deletes. A lost response can follow a committed highest operation; an explicit retry must rediscover the range. Keep both pre-existing soft rows and their migration conflict. A resolver key outside the known set remains outside the guarantee. Wrapper/custom-driver legacy fallback, ordinary writes and soft delete keep their existing contracts.

Accept wiring when the product DAO proves the pair shapes, exact maps, lower-send order, shared three-attempt ceiling, recovery and retry for both SDK paths and queue settings, with existing TCK, generic-capability and JournalHead controls passing. SDK automatic retries, actual lost network responses, byte-exact aggregate-size boundaries, real AWS and real DAX have not been qualified by the Local probe.
