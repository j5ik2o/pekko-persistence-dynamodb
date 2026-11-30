# M11.6 — hard-delete transaction boundary

For #1004, stage 4b-2, this decision refines the ordinary v1 wiring decision in [the design](README.md#ordinary-v1-wiring-decision). The parent is `7e9729381403e34ac137daa10c533cd5c3e231cf`. The estimate for this correction is 3 against 5 for stage 4b-2.

## Prepare and execute

1. In the standard hard-delete path, freeze the ordered union of current, derivable legacy and physically indexed keys for the **one highest event**. Use the configured journal table, composite key attributes and columns. Deduplicate resolver/index overlap by physical identity before classification. Freeze the resulting set separately from read results. A retry after a classified cancellation reads that entire set again.
2. Read each key strongly. Pass `HardDeletePlan.prepare(table, columns, pid, seq, known, observations)` the frozen keys and full images or explicit absence. Define the package-internal neutral types in base so journal-base and both bindings can use them. Neither SDK types nor a dependency on journal-base belongs in base. Only the hard-delete path produces plans in product code. A caller supplies neither a keeper, condition, update language, list of actions, nor a second table.
3. Require an exact bijection between approved physical keys and observations. Match the table and both configured key attributes, independent of map insertion order. Reject duplicates, missing/extra observations, mismatched image keys, wrong pid/sequence, malformed rows or failed reads. Preserve the candidate's typed ownership failures. Key membership for an absent row comes from the frozen set; absence becomes a condition in the same transaction. Build slots in frozen order even if reads finish out of order.
4. Derive the entire immutable plan from these inputs. A single known key uses the existing conditional operation. Multiple keys require 2–100 distinct slots, a 400 KiB bound per known image/planned item and the 4 MiB aggregate bound. Include unknown attributes, use the existing size estimator and a Long sum, and cover the encoded tombstone/updated item when it can be larger than the read image. Check limits before any mutation. The actual selected transport enforces its own lower limit. Never truncate, split or accept a caller's claimed capability.
5. Use the package-internal `HardDeleteExecutor.run(adapter, plan)` and an internal transport that accepts only that validated plan. Ordinary non-DAX v1 admits exactly two slots. Ordinary v2 admits the bounded multi-key plan. Missing transport or either DAX binding fails before sending. Keep the baseline `DdbClientAdapter` implementable with its four methods. Keep generic v1 transactions rejected and JournalHead gated on generic ordinary v2 support. In the standard v1/v2 journal bindings, wrap the existing adapter once using its package-internal `forHardDelete` accessor. The private wrapper delegates public operations and close to the same client and implements the internal transport. Keep the public adapters' constructors and parent lists identical: their full `extends DdbClientAdapter` declarations appear in the baseline. Snapshot, state, custom and JournalHead-only paths need no new public member. A profile bit alone cannot grant the special v1 transport.
6. Make the plan final with no case-class copy, raw-slot constructor, factory or raw-slot executor. JVM visibility matters: the trial's Scala-private constructor taking a vector was **public in bytecode**. Its Java constructor test failed. Derive and validate slots inside construction from domain inputs, including for any bridge visible to Java. Only the validated plan may enter the SDK sender. There is no transport overload accepting either a generic transaction or a vector of internal slots.

### Allowed plans

| Highest-row observations | Derived transaction |
| --- | --- |
| All absent | Conditional Put of the encoded empty tombstone on the current key and absence checks on all other keys. |
| Live, with no retained row | Empty the selected live row with the existing same-event/live condition. Check the observed state of every other key. If copies remain, strongly reclassify before cleanup. |
| Existing payload-bearing soft row, or an empty tombstone | Prefer the soft row. Check the keeper, every additional soft row and every absent key. Delete only matching live copies or surplus empty tombstones, with their observed-state conditions. |
| Keeper plus only absences or other soft rows | Check every slot atomically, including the keeper. Retain all soft images byte for byte. |

For two keys these rules generate Check + Put, Check + Update, Check + Delete and Check + Check, in either slot order as dictated by the frozen keys. Physical identity, table, event identity and conditions must agree even when custom column names are used. For every valid classification there is one slot per key. Every rejected plan makes zero SDK mutation calls. Preserve the existing shared three-rejection budget, cancellation-slot ordering, handling of lost responses and confirmed-highest-before-lower ordering. These are the existing state transitions in the fixed Quint model.

## Public and internal transaction shapes

Keep the public sealed `TransactItem` leaves Put, Update and Delete. A real consumer matching these three compiles on the old input with match-analysis warnings promoted to errors. It fails on the candidate, **including with the fourth leaf marked package-private**. Registering a public addition or changing only its visibility would ship that source regression.

Use a separate sealed internal `HardDeleteSlot` with final ConditionCheck, PutTombstone, EmptyLive and DeleteCopy leaves. The private planner lowers those slots to the internal rendered Check/Put/Update/Delete algebra. The generic planner still handles the original public cases. Keep the retry budget private in the store companion. The public API baseline needs no edit. Adapt the in-memory transaction fixture and scripted transport to consume the internal plan for hard delete and exercise its conditions atomically; a consumer implementation of public `run` must never receive an unfamiliar public subtype. Preserve the existing tests' refusal counters, cancellation indices, full-image and send-order assertions when adapting these test doubles.

| Original schema failure at 7e972938 (50/53 passed) | Disposition |
| --- | --- |
| ApiCompatibilitySpec | Remove five public additions: one raw-vector method in each of the trait and two bindings, the public ConditionCheck leaf, and the retry budget constant. Keep the existing exact baseline comparison. |
| OperationCaseListSpec, neutral | Preserve exact public three-leaf and finality checks. Add a separate exact four-leaf check for the private neutral algebra. |
| OperationCaseListSpec, rendered | Explicitly include ConditionCheck and keep exact equality and finality. |

With the final expectations, the candidate passes 51/54. The three reds are the baseline additions, the extra public leaf, and the absent private root. The rendered check passes. Adding Check to both former lists alone gave 52/53 but failed the downstream strict-compilation control.

## Request cost and controls

The original cost workload persists three events, saves a snapshot, updates event 3, soft-deletes 1 and hard-deletes through 2. Its lower row already holds a payload-bearing soft delete. Keep that workload and all its other cost and recovery assertions. The candidate's actor recovery plus delete used four Query requests in every placement. With one known key it used one strong journal Get and one conditional Update. With two it used two strong journal Gets and one transaction updating the occupied key while checking absence at the other. Assert the keys, table, conditions, request order, one to four Queries, and exact Get and mutation counts for both row placements. A second workload puts a live lower row under event 2 and observes the committed tombstone when the SDK receives the lower conditional Delete.

| Same test input | Result on Scala 2.13.18 / JDK 17 |
| --- | --- |
| Original request test on main d216e6e3; prior fixed assertion on e7e173aa and 7e972938 | Main passed its original test. Both later versions failed the added standalone Update expectation in the independent product review. |
| Revised cost test, fixed old e7e173aaae8a86cc9dc2d3c763413057fc48fd1a | Red, zero of the two required strong reads before the first mutation. |
| Revised cost test, candidate 7e972938 | Green for both placements and both single-key controls, including live lower deletion. Two-key difference from the one-key control is one more Get, one transaction, one fewer standalone Update. |
| Same candidate with the Check dropped in the v2 SDK renderer | Red, one SDK transaction slot instead of two. |
| External consumer, candidate versus old | Candidate's four-method implementation compiles; the arbitrary entries, check constructor and public budget produce five unexpected compile successes. Old passes the six consumer tests. The strict three-case match fails on the candidate before tests execute. |
| HardDeleteBoundarySpec, candidate | Compile-red for the missing internal plan/column/transport contract. Lint stops on the same test compilation; the formatting and module-boundary checks pass. The SDK-spy tests run against the isolated typed trial. Production qualification still requires both real binding paths. |

The review at `ppd-200-s4b2-review/target/s4b2-product-review/REPORT.md` supplies the independent actor and DynamoDB Local comparison. Candidate: 41/41 fixed regressions and 16/16 in each of four hard-delete TCK suites (64 TCK cases). Old: 17/41 and 24 expected failures. This change adds tests and revises one cost expectation. It changes no product or TCK source, no fixed-41 assertion, and no public documentation. These results apply to the fixed candidate. After implementation, repeat the same 41 and TCK on the new SHA. Also repeat the complete neutral suite after moving the in-memory and scripted transports to the private contract.

DAX multi-key, v1 with three or more keys, actual AWS/DAX service behavior, SDK automatic retries, undiscoverable keys and byte-exact service limits remain outside qualification. Migration of the candidate's retained soft pair in the same table, and migration paths for rejected configurations, remain unverified.

The new focused run on the unchanged v1 product passed all 10 sync/async restart cases, including ambiguous responses. The isolated trial passed 19 boundary tests plus five exact shape checks on each of Scala 2.12.21, 2.13.18 and 3.6.4. Scanning the isolated base and base-v1 sources with the repository API scanner found zero baseline additions or removals there. The two untouched candidate additions in v2 and journal-base still appeared. The constructor check first failed on the raw-vector JVM bridge and passed after moving validation into construction. A strict external three-case matcher compiled against the isolated algebra. The v2 spec had the same SHA-256 on all three revised-cost runs: `82c694d536635a89461dcc29fbe8e7a250638af0dbc03f0086aca64997667f2b`.

The writer's logs are in `target/ci-red` in this worktree. Use `schema-confirm.log`, `final-public.log`, `candidate-strict.log`, `private-strict.log`, `final-old-public.log` and `final-type-red.log` for the boundary reds. Compare `final-v2.log`, `final-old.log` and `final-no-check.log` for cost. The positive controls are in `v1-positive.log`, `qualified-trial.log` (all three Scala versions). The new design still requires the Home coordinator's independent design review before muse implements it.

## Reproduction

From this correction branch, use JDK 17. Run one sbt command at a time, below the load ceiling of 50. Each Docker suite uses its own in-memory DynamoDB Local container and dynamic port.

```sh
sbt -batch 'schema-check/test'
sbt -batch 'example/testOnly *HardDeletePublicApiSpec'
sbt -batch 'set example / Test / scalacOptions += "-Wconf:cat=other-match-analysis:error"' 'example/testOnly *HardDeletePublicApiSpec'
sbt -batch 'base-v1/testOnly *HardDeleteBoundarySpec'
sbt -batch 'journal-v2/testOnly *PersistenceIdKeySpec -- -z "grow only by the conditional requests"'
sbt -batch 'journal-v1/testOnly *PersistenceIdKeySpec -- -z "finish a multi-key hard delete across actor restart"'
```

For the old control, extract `git archive e7e173aa` into a fresh directory and overlay just the v2 PersistenceIdKeySpec and external consumer test from this branch. For the no-Check control, repeat with `7e972938` and filter out `RenderedTransactItem.ConditionCheck` immediately before the v2 renderer maps the slots into the SDK request. Run the same cost command. The independent review's `candidate.commands` starts with the four fixed-41 commands and names all four TCK suites.

The isolated patch below exercises construction, rejection before the SDK, rendering and transmission of Check + Update for ordinary v1. It covers the type experiment in base and base-v1 only. The other plan combinations and both actor bindings have separate prior product evidence. To reproduce the experiment in a disposable directory:

```sh
repo=$(pwd)
trial=$(mktemp -d)
git archive 7e972938 | tar -x -C "$trial"
(cd "$trial" && git apply "$repo/specs/hard-delete-highest/boundary-trial.patch")
spec=$(rg --files base/base-v1 | rg '/HardDeleteBoundarySpec.scala$')
cp "$spec" "$trial/$spec"
dest="$trial/base/base-v1/src/test/scala/trial"
mkdir -p "$dest"
cp $(rg --files schema-check | rg '/(CompiledSubtypes|OperationCaseListSpec).scala$') "$dest"
(cd "$trial" && sbt -batch 'base-v1/testOnly *HardDeleteBoundarySpec *OperationCaseListSpec')
```
