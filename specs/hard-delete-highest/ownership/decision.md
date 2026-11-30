# Lower delete key ordering and client ownership

The test baseline is `71604726f96301867168d7394cece3668f29ede3`. Its production sources equal `f58756c1b039a6e4d6e8691b016cb514292e9073`. Keep the highest-before-lower order, guarded writes, retained images, single-attempt wire tests and published interfaces of the earlier decision.

## Physical keys

For each observed sequence number, project each indexed, current and eligible legacy key once to table and canonical key attributes. Keep a set of observed identities and a set of all identities. Check membership in these sets when choosing whether to perform the preliminary strong read. Hash lookup must distinguish unequal keys with the same hash. A number can have many distinct indexed copies even when its two resolvers can produce only two keys.

Order the unique lower keys by the table and the actual typed components of the composite key. Compare the attribute names and their values separately, preserving component boundaries. A tie must mean physical equality. The input order of the GSI is not an ordering contract. Sorting distinct keys can cost O(n log n). Repeatedly scanning every key already collected or every observed key for each send can cost O(n²) before or during a delete. Measure key comparisons and normalizations on fixed sets of distinct string keys. Include an input reversal using two different composite keys with identical printed forms. Timing and request counts alone cannot distinguish these algorithms.

## Binding selection

Only a standard non-DAX journal binding that owns the ordinary client it created may arrange a dedicated one-attempt client. Pass that capability through an internal construction path. The public driver constructor accepts an arbitrary supplied SDK client and cannot establish its provenance from the configured factory class name. A configured DAX binding also has ordinary factory names in its configuration. When an observed lower number needs a one-attempt client, either unqualified path must reject before the highest mutation, issue zero writes and construct zero dedicated clients. Retain the existing highest-only, ordinary retry and wrapper controls.

## Resource lifetime

The owner of the dedicated path must close all resources it creates. Keep the ordinary SDK's existing shutdown contract and preserve the caller's ownership of borrowed HTTP clients and executors. In v2 an HTTP client supplied to the SDK builder needs a separate owner. An event loop group supplied to Netty's builder also needs a separate owner, including when its thread count was explicitly configured. Passing an event loop group builder transfers construction and lifecycle to the HTTP client. Other ownership models must show equivalent cleanup.

Test normal disposal and failure during construction. Close every successfully created private resource, also when another close fails. When building the SDK fails after HTTP construction, unwind that partially acquired HTTP pool and any owned executor. A factory must also unwind an ordinary SDK it has created if it cannot return a driver to its caller. Do not close separately borrowed ordinary resources on that failure. A private client need not be allocated for an unused lower path. Measure initialized resources independently of socket EOF. A pool can exist before its first network request. The pre-existing ordinary v2 HTTP connection baseline is separate.

The three new aislop diagnostics on the production candidate must be fixed without modifying CI configuration or its accepted findings. They concern the sizes of WriteJournalDaoImpl and V2JournalRowWriteDriver and a narrative comment in JournalRowStore. Real AWS, real DAX, arbitrary third-party SDK settings, billed capacity and migration of retained same-table soft rows remain unverified.

The v2 owner must start its rollback scope as soon as it acquires the dedicated HTTP client. That scope covers extension callbacks (including credentials-provider creation), configuration and SDK construction. On a lazy acquisition failure, release the HTTP pool and any owned group immediately. Keep the live driver's ordinary SDK usable until disposal, leave borrowed resources open and send no lower Delete.

An admitted lower delete may still be running when the journal disposes its DAO and then its driver. Resolve closure and acquisition of the private transport under the same synchronization boundary. Distinguish never acquired, acquired and permanently closed. If closure wins, both first acquisition and reacquisition must fail before a lower Delete. If acquisition wins, dispose the owned resources exactly once. An earlier confirmed highest tombstone remains intact in either case.
