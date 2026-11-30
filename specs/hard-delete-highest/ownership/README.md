# Reproduce the lower-delete ownership and ordering cases

With JDK 17, sbt and Docker available, run from the repository root:

```sh
bash specs/hard-delete-highest/ownership/run.sh
```

The runner compiles a test-only observer, adds it to one forked example suite, and uses a dedicated DynamoDB Local container and automatically assigned ports. The probe relies on the pinned SDK implementations. A change to a builder, method of acquiring a group, or ordinary factory must preserve the observation points or supply equivalent observations. Its failure injector acts at SDK construction. The separate HTTP response-loss suite covers network faults after a real commit.

At baseline `71604726`, 5 of the 19 cases pass and 14 fail:

| Case | Expected and observed on the baseline |
| --- | --- |
| Reversed GSI keys | Both distinct compound keys are deleted once. Reversing the observed keys reverses their physical Delete order. The test requires the two traces to match. |
| 48 and 96 distinct copies | Across source construction and consumption, calls to AttributeMap.sorted and AttributeMap.equals grow from 7,296 to 28,416. Before consumption the counts are 3,624 and 14,160. The probe allows a factor of three plus 32 for doubling the input. A separate structural set on the same keys passes (154 and 298 calls). Request cardinality and key identity are checked independently. |
| Four configured DAX bindings and four public drivers with supplied SDK clients | Every case creates one private SDK, sends Query, GetItem, UpdateItem and DeleteItem, and returns 1. Each must preserve both images, reject the request and construct zero private clients. Only the transport of the DAX fixture is directed to Local. |
| Dispose without a lower request | Both v1 modes close their SDKs. The async executor stops. v2 sync closes its private SDK and HTTP pool. v2 async closes those two but leaves the explicitly sized private group running. All four send zero requests. A lazy implementation may avoid acquiring private resources entirely. |
| Dispose after an acknowledged lower Delete | v2 sync closes its private SDK and HTTP pool exactly once. v2 async closes both but leaves the private group running. Neither path closes the ordinary HTTP client separately. |
| Fail building a private SDK after acquiring the HTTP client | In both v2 modes the private HTTP client and the ordinary SDK the factory already acquired remain open. In async mode the private group remains running. The injecting probe requires the distinguished construction exception. |

The agent observes builder returns, resource identity and close calls in the fork. The test also inspects the actual Netty group and v1 executor states. It cleans up the fixtures after recording their state. On the public v2 constructor path the application supplies its own HTTP client and async group; that driver must propagate disposal to the supplied SDK exactly once and leave the borrowed HTTP client and group for their owner. Existing ordinary v2 HTTP connection retention has its own baseline in the example suite. No live AWS endpoint, DAX cache, billing or migration is exercised.
