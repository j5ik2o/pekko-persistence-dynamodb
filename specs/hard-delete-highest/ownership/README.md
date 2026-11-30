# Reproduce the lower-delete ownership and ordering cases

With JDK 17, sbt and Docker available, run from the repository root:

```sh
bash specs/hard-delete-highest/ownership/run.sh
```

The runner compiles a test-only observer, adds it to one forked example suite, and uses a dedicated DynamoDB Local container and automatically assigned ports. The probe relies on the pinned SDK implementations. A change to a builder, method of acquiring a group, or ordinary factory must preserve the observation points or supply equivalent observations. Its failure injector acts at SDK construction. The separate HTTP response-loss suite covers network faults after a real commit.

The original 19 cases at `b4deaaf0` produced 5 passes and 14 failures on `71604726`. The table records those observations.

| Case | Expected and observed on the baseline |
| --- | --- |
| Reversed GSI keys | Both distinct compound keys are deleted once. Reversing the observed keys reverses their physical Delete order. The test requires the two traces to match. |
| 48 and 96 distinct copies | Across source construction and consumption, calls to AttributeMap.sorted and AttributeMap.equals grow from 7,296 to 28,416. Before consumption the counts are 3,624 and 14,160. The probe allows a factor of three plus 32 for doubling the input. A separate structural set on the same keys passes (154 and 298 calls). Request cardinality and key identity are checked independently. |
| Four configured DAX bindings and four public drivers with supplied SDK clients | Every case creates one private SDK, sends Query, GetItem, UpdateItem and DeleteItem, and returns 1. Each must preserve both images, reject the request and construct zero private clients. Only the transport of the DAX fixture is directed to Local. |
| Dispose without a lower request | Both v1 modes close their SDKs. The async executor stops. v2 sync closes its private SDK and HTTP pool. v2 async closes those two but leaves the explicitly sized private group running. All four send zero requests. A lazy implementation may avoid acquiring private resources entirely. |
| Dispose after an acknowledged lower Delete | v2 sync closes its private SDK and HTTP pool exactly once. v2 async closes both but leaves the private group running. Neither path closes the ordinary HTTP client separately. |
| Fail building a private SDK after acquiring the HTTP client | In both v2 modes the private HTTP client and the ordinary SDK the factory already acquired remain open. In async mode the private group remains running. The injecting probe requires the distinguished construction exception. |

The agent observes builder returns, resource identity and close calls in the fork. The test also inspects the actual Netty group and v1 executor states. It cleans up the fixtures after recording their state. On the public v2 constructor path the application supplies its own HTTP client and async group; that driver must propagate disposal to the supplied SDK exactly once and leave the borrowed HTTP client and group for their owner. Existing ordinary v2 HTTP connection retention has its own baseline in the example suite. No live AWS endpoint, DAX cache, billing or migration is exercised.

## Independent review additions

The expanded suite runs 31 cases against the same product. Seven pass and 24 fail. Two added controls pass, and the eight highest-only cases and two close-fault cases expose additional failures.

- With partition strings `Aa` and `BB` and identical sort and table, the canonical tuple hash collides. The tuples are unequal. Both physical Deletes are acknowledged, and separate strong reads confirm both rows are absent.
- The original projection count is retained. The agent additionally counts equality, comparison and hash operations on the marked string key components in Scala and journal code, including comparisons made by normalized tuples. With 48 and 96 keys the product makes 1,176 and 4,656 component operations during construction and the same numbers during execution. The test bounds growth in each phase. On already normalized input the set control uses 202 and 394 operations; rescanning the two vectors uses 2,256 and 9,120. No elapsed time enters these assertions. These observation points cover the pinned representation. If the candidate encodes key components differently, check the actual comparison sites and update the observer before using its result as evidence.
- Every DAX and caller-supplied path must finish a successful Query, throw `UnsupportedOperationException` for a required lower Delete, preserve both full images and create zero private resources. With only the highest row on one known key, each must return zero, retain the empty tombstone and also create no private resources. All eight highest-only calls on the candidate succeed after Query, Get and Update, but each allocates an unnecessary private SDK.
- On the pinned v2 SDK the agent injects the construction fault immediately after `syncClientConfiguration` or `asyncClientConfiguration` returns, before the dedicated SDK client constructor. The checks require an actual private HTTP client, and in async mode an actual one-thread group. If the factory already returned a driver before deferring the private construction, the suite also requires immediate cleanup of partially acquired private resources and a successful ordinary Query before disposal. The current product constructs eagerly, so only the eager rollback branch is exercised on that product.
- In a separate pair of v2 tests the agent throws once **after** the real private SDK close returns. The ordinary SDK and private HTTP receive no close on the pinned product; the async private group also stays live. A corrected owner must still release the other private resources and dispose the ordinary SDK according to its existing contract. The test records the actual injected failure independently of whether disposal reports or handles it.

The tracked Scala fixture is `LowerOwnershipSpec.scala.in`. The runner materializes it in `target/lower-ownership-probe/` for the isolated example test fork. The module-boundary scanner continues to check repository Scala sources with its original rules. Run the unmodified `schema-check/test` and `checkModuleBoundaries` alongside the probe.

## Partial construction and shutdown on 38e471f6

The previously fixed 31 cases pass on this product. Two other acquisition failures are measured by the same runner:

- A configured v2 credentials provider successfully supplies credentials for the ordinary SDK. On its second invocation it records the live private HTTP (also a one-thread group in async mode), then throws during the extension callback. Both tests require immediate private cleanup, untouched lower images, the committed highest tombstone, a successful subsequent ordinary Query and normal SDK shutdown.
- The v2 sync fixture starts a real queued DAO delete. A latch at entry to the private transport's run method pauses that request before acquiring the SDK. The fixture disposes the DAO and driver in journal shutdown order, releases the request, then observes the call result, HTTP trace, both row images and resource identities. It runs once with no private client and once with a previously acquired one. No application request starts after disposal. When the private client already exists, its SDK and HTTP pool must close exactly once before the latch is released.
