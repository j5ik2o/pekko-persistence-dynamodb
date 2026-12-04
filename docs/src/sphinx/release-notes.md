# Release notes

## Manual releases

After the owner approves a release, confirm that the selected commit's CI has passed, then create the tag and GitHub release from that exact commit:

```bash
git ls-remote --tags origin "refs/tags/v1.5.0" "refs/tags/v1.5.0^{}"
gh release create v1.5.0 --target <SHA> --generate-notes
```

Replace `v1.5.0` and `<SHA>` with the approved version and commit. If `git ls-remote` exits with a status other than 0, stop: a failed lookup also prints no rows. If it exits with 0 and returns no rows, continue. For a lightweight tag, compare the SHA on its row with `<SHA>`; for an annotated tag, compare the SHA on the `^{}` row. Continue only on a match; otherwise stop. `--target` selects the commit only when `gh release create` creates a missing tag. Confirm that the `publish` workflow succeeds. Tag pushes publish the artifacts to Maven Central automatically. After the new version is on Maven Central, set `mimaPreviousVersion` in `build.sbt` to that version in a pull request, and remove the `mimaBinaryIssueFilters` entries for changes that the new version contains. MiMa in CI compares each published module with that version, so do not set it before the artifacts resolve.

## Unreleased

### JournalHead updates

JournalHead updates require the stored head and event sequence numbers and the optional revision to be whole numbers between zero and `Long.MaxValue`. Updating an event at the maximum revision fails before the transaction. Existing string-based journal item size methods keep their signatures and arithmetic. Deprecation will accompany a public replacement.

In the store-private `ObservedHead.Event`, the sequence number now uses `SequenceNumber`. The journal-base MiMa exceptions for its constructor, `apply`, `copy`, `sequenceNr`, `copy$default$1`, and Scala 3's `_1` expire when the comparison baseline includes this change.

### Physical key validation

Version 2.0.0 allowed callers to construct journal, snapshot, and durable state
`PartitionKey` and `SortKey` values from null, an empty string, or an oversized
string. These inputs now throw `IllegalArgumentException` at construction,
including through `copy`. The limit applies to the final key in UTF-8 bytes:
2,048 for a partition key and 1,024 for a sort key. Every previously legal key
retains its exact value, including keys at either limit.

`PersistenceIdKeyParts.checkedKey` and `PersistenceIdKeyParts.legacyPartitionKey`
are JVM implementation details callable from Java. They are outside the supported public API.

## 2.0.0

```{admonition} Pekko 2.0.0, Java 17+, Scala 2.13 / 3, and SLF4J 2.0.x
:class: warning

pekko-persistence-dynamodb 2.0.0 targets Apache Pekko 2.0.0 only (#1080, #1081). Align all Pekko core modules on the
classpath (`pekko-actor`, `pekko-stream`, `pekko-persistence`, `pekko-cluster`, and the rest that Pekko releases
together), including transitive dependencies, to 2.0.x. Projects with their own version numbers, such as Pekko HTTP and
Pekko Connectors, need a release compatible with Pekko 2.0.0: `pekko.fail-mixed-versions = on` stops `ActorSystem`
startup when mixed Pekko versions are present.

- **Java**: 17 or later (compiled with `-release:17`; CI tests Java 17, 21, and 25). Java 8 and Java 11 are no longer
  supported.
- **Scala**: 2.13.18 or later and Scala 3 (tested with 3.6.4). Scala 2.12 is no longer supported. Users who need
  Pekko 1.x, Java 8/11, or Scala 2.12 should stay on the `1.5.x` line (`release-1.5.x`).
- **SLF4J**: raised to `2.0.20` (`2.0.x`), as required by Pekko 2.0.0.
```

```{admonition} Binary incompatibility in pekko-persistence-dynamodb-journal-base (MiMa against 1.5.0)
:class: warning

`pekko-persistence-dynamodb-journal-base` 2.0.0 is not binary compatible with 1.5.0 (#1068). The field
`JournalPluginConfig.queueOverflowStrategy` changed type from `org.apache.pekko.stream.OverflowStrategy` to
`com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.QueueOverflowStrategy`, because Pekko 2.0 removed
`OverflowStrategy.dropNew`. The configuration key `queue-overflow-strategy` still accepts the same string values; only
code that constructs or reads `JournalPluginConfig` directly must be recompiled and updated to `QueueOverflowStrategy`.

All six MiMa exclusions recorded in `build.sbt` against 1.5.0 are in `pekko-persistence-dynamodb-journal-base`:

- `com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig.apply` (`IncompatibleMethTypeProblem`)
- `com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig.copy` (`IncompatibleMethTypeProblem`)
- `com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig.this` (`IncompatibleMethTypeProblem`)
- `com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig.queueOverflowStrategy` (`IncompatibleResultTypeProblem`)
- `com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig.copy$default$30` (`IncompatibleResultTypeProblem`)
- `com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig._30` (`IncompatibleResultTypeProblem`)

The other 12 published modules have no MiMa binary incompatibilities against 1.5.0 on Scala 2.13 and 3.
```

### Stored data compatibility

The stored row format, table keys, indexes, protobuf envelopes, and serializers of the journal, snapshot, and durable
state plugins do not change in 2.0.0. Read/write compatibility with rows written by published 1.0.59, 1.3.0, and 1.4.0
JARs is verified by `ReleasedRowsMigrationSpec`.

If your application writes events using Pekko 2.0's `FilteredPayload` (serializer ID 34), rolling back to Pekko 1.x
cannot deserialize those rows.

### Write queue and `queue-overflow-strategy = "dropnew"`

- `queue-overflow-strategy = "dropnew"` keeps the same meaning in 2.0.0, and you do not need to change your
  configuration (#1068, #1081).
- Because Pekko 2.0 removed `OverflowStrategy.dropNew`, `dropnew` now runs on Pekko's `Source.queue(n)`
  (`BoundedSourceQueue`). The 1.5.x deprecation notice warning (`DropNewNotice`) is removed.
- Under concurrent write bursts that exceed `write-parallelism`, the number of accepted writes before overflow can be
  lower than in 1.x. Increase `queue-buffer-size` if your workload needs extra headroom.
- `queue-buffer-size = 0` with `dropnew` is read as `1`, because `BoundedSourceQueue` cannot hold 0 elements. Overflow
  fails the write with `JournalWriteQueueFullException` containing the message
  `queue-buffer-size = 0, which pekko-persistence-dynamodb 2.0.0 reads as 1 with queue-overflow-strategy = "dropnew"`.
- When the write queue is disposed or closed, `QueueOfferResult.Failure(t)` is mapped to
  `JournalWriteQueueClosedException(t)` with the original cause preserved.
- A negative `queue-buffer-size` (when `queue-enable = true`) is rejected at configuration load with
  `IllegalArgumentException`.
- The other five strategies (`drophead`, `droptail`, `dropbuffer`, `fail`, `backpressure`) continue to work on Pekko's
  deprecated `Source.queue(bufferSize, overflowStrategy)` API.

### Replay settings and Pekko 2.0 behavior changes

- **`replay-batch-size`** (default `512`): in Pekko 2.0, this setting is both the journal query batch size and the width
  of Pekko's replay window (`ReplayMessagesWithBatching`), so one window is read in one batch. A value of `0` or less
  fails journal actor creation with `IllegalArgumentException` (enforced by both Pekko 2.0 `AsyncWriteJournal` and
  `ReplayBatchSizeSetting`).
- **`replay-batch-refresh-interval`** (#1069, #1082): fixes windowed replay stalls by reading missing sequence numbers
  from the base table with strongly consistent reads (`StrongRowReads`) so deleted prefixes and gaps finish recovery
  while lagging index entries are still awaited.
  - Recovery fails with `IllegalStateException` if waiting exceeds `recovery-event-timeout` (default 30 seconds when
    unset) or if re-reads of unreadable (`Unknown`) rows exceed `4 * replay-batch-size`.
  - Tables whose `partition-key-resolver-class-name` or `sort-key-resolver-class-name` changed after rows were written
    (without migrating those rows) are not covered, because strong reads query the base table under the current key
    resolvers.
  - Setting `replay-batch-refresh-interval` with a custom driver factory whose driver does not implement
    `StrongRowReads` fails journal startup with `IllegalArgumentException`.
  - Setting `replay-batch-refresh-interval` with `journal-row-driver-wrapper-class-name` logs a startup warning because
    strong reads go directly to the underlying driver, not through the wrapper.
  - Known limitation: if the end of the replay range is a deleted row (`deleted = true`) and an earlier undeleted row
    (for example, one left behind by an interrupted `deleteMessagesTo` or index lag during deletion, tracked in
    [#1070](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1070)) is not yet visible in the index, recovery
    can succeed without waiting for or delivering that row.
- **Pekko 2.0 runtime behavior**: Pekko 2.0 replays events in windows (`ReplayMessagesWithBatching`), stops a persistent
  actor if an exception is thrown while handling `RecoveryCompleted`, and changes the default `replay-dispatcher`
  behavior. Review the Apache Pekko 2.0 migration guide if you customize `replay-dispatcher` or `RecoveryCompleted`
  error handling.

### Default key resolvers and issue #1009

The default key resolvers (`PartitionKeyResolver$PersistenceIdBased` and `SortKeyResolver$PersistenceIdWithSeqNr`) stay
unchanged in 2.0.0 so existing tables continue to read and write without forced migration. If your `persistenceId`
values contain `persistence-id-separator` (default `-`) two or more times, or if the separator is a regular expression
metacharacter such as `|`, two `persistenceId`s can still map to the same key and fail with `KeyConflict` (#1009). Use
`PlainTextPersistenceIdBased` and `PlainTextPersistenceIdWithSeqNr` together with the key migration tools
(`JournalKeyMigration` and `SnapshotKeyMigration`) to eliminate key collisions; see
{ref}`The new key format <key-format-change>` and {ref}`Moving the old rows <key-migration>`.

(hard-delete-release-decision)=

### Hard delete compatibility and SDK Builder / HTTP Customizer SPI

In 2.0.0, hard delete (`soft-delete = false`) preserves the highest sequence number of a `persistenceId` when every
event is deleted by retaining the highest deleted row as an empty tombstone (#1004, #1073, #1077). Lower rows are
deleted through a dedicated one-attempt (`retry = 0`) SDK client created lazily on the first lower delete so a lost
acknowledgement cannot silently resend a `DeleteItem`.

Upgrade, rollback, and stream notes:

- **Upgrade order**: upgrade through `1.5.x` before `2.0.0` if you rely on rolling upgrades with the `write-token`
  write guard. Before enabling hard deletes for roles that use multiple known highest keys, apply the
  {ref}`journal table IAM change <hard-delete-highest-iam>` (`dynamodb:ConditionCheckItem` on the journal table ARN).
- **Rollback**: older releases ignore empty tombstone rows (`deleted = true`, no message) on replay and keep their
  sequence number on highest-sequence-number reads, but rolling back removes the tombstone guard for new hard deletes.
- **DynamoDB Streams**: turning the highest row into an empty tombstone emits a `MODIFY` record rather than a `REMOVE`
  record on DynamoDB Streams.

Direct users of `WriteJournalDao.deleteMessages` receive a count. A persistent actor receives
`DeleteMessagesSuccess` or `DeleteMessagesFailure` with the requested upper bound. Pekko's
`asyncDeleteMessagesTo` maps a successful DAO result to `Unit`. A retained highest tombstone,
multiple physical copies of one event, and a Delete whose acknowledgement was lost can therefore
affect DAO and actor callers differently.

The following comparisons use identical inputs on DynamoDB Local. The baseline is `e7e173aa`,
the reviewed PR revision is `533a0b69`, and the measured product candidate is `8994a4c0`. Counts of physical deletes exclude the highest row
when it becomes an empty tombstone. Requests include the DAO's reads and mutations and exclude
test setup and independent observations. Billed read and write units were not measured.

| Input and measurement | Baseline | Reviewed PR | Revised product candidate |
| --- | --- | --- | --- |
| Single known key per number, live 5, 6, 10, normal reply | DAO 3, three physical deletes, 4 requests | DAO 2, two physical deletes, 6 requests, highest retained | DAO 2, two physical deletes, 5 requests (one Query, one Get, one Update, two Deletes) |
| Same input, connection lost after Local deletes 5 | DAO 3, three physical deletes, 5 requests, including a second Delete of 5 | DAO 1, two physical deletes, 8 requests, including a second Delete of 5 and a strong Get | DAO failure after 4 requests. One Delete committed, 6 untouched, highest retained |
| Explicit repeat after the lost reply | DAO 0, 1 request | DAO 0, 3 requests | DAO 1, 3 requests (one Query, one Get, one Delete of 6) |
| Index shows current 5 and 10, an omitted legacy 5 is live | DAO 2, three physical deletes, 1 Query and 4 Deletes | DAO 1, one physical delete, 2 Queries, 2 strong Gets, 1 highest transaction and 1 Delete. Legacy 5 survives | DAO 2, both copies of 5 removed. One Query, three strong Gets, one highest transaction and two Deletes |
| Same index, legacy 5 absent | DAO 2, two physical deletes, 5 requests | DAO 1, one physical delete, 6 requests | DAO 1, current 5 removed. One Query, three strong Gets, one highest transaction and one Delete |
| Same index, legacy 5 has a soft-deleted payload | DAO 2, three physical deletes including the soft row, 5 requests | DAO 1, one physical delete, 6 requests. All soft attributes survive | DAO 1, current 5 removed, complete soft image retained. Same 6 requests as for an absent legacy key |
| Standard driver with a custom SDK factory, one key per number, live 5 and 10 | DAO 2, one Query and two Deletes, both rows gone | DAO 1, two Queries, one strong Get, one Update and one Delete. Highest retained | UnsupportedOperationException after one Query, zero mutations, both complete images retained |
| Same factory with only live 10 | DAO 1, one Query and one Delete | DAO 0, two Queries, one strong Get and one Update. Highest retained | DAO 0, one Query, one strong Get, one Update. Highest retained |

When the hidden legacy key for 5 held a foreign owner, a different sequence number or a malformed
payload, both revisions returned success and deleted the subsequent 6. The old DAO returned 3 and
the reviewed DAO returned 2. Only the old revision deleted the malformed image. In a separate v1
actor test a response handler lost the committed reply with plugin backoff enabled and SDK retries
disabled. Both revisions reported initial success. A retry through 10 after actor restart failed on
the old revision (last sequence number 0) and succeeded on the reviewed revision (highest retained).

In 2.0.0, a Delete with an unknown outcome fails the initial call and stops before sending the next lower Delete; the
caller can retry explicitly. A multi-key hard delete fails before mutation on a DAX multi-key path, for more than two
known ordinary v1 highest keys, or for a plan beyond its action or size limit
([PR #1077](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1077)).

With a custom SDK factory that cannot guarantee one attempt, the standard driver refuses a lower-row hard delete after
reading the index (`UnsupportedOperationException`, zero mutations, all rows preserved). A highest-only request and
ordinary `PutItem` and `Query` calls still use that factory.

To support custom credentials, HTTP/TLS/proxy settings, alternate v2 HTTP clients, and v1 async `ExecutorFactory`
without replacing the default factory, 2.0.0 adds the
{ref}`SDK Builder and HTTP Customizer SPI <sdk-builder-http-customizer>` (#1079): six optional keys under
`dynamo-db-client` (`v1.{sync,async}-client-builder-customizer-class-name`,
`v2.{sync,async}.http-client-builder-provider-class-name`, and `v2.{sync,async}.client-builder-customizer-class-name`).
Across all four ordinary v1/v2 sync/async bindings on DynamoDB Local, tests verified:

- Standard custom credentials (STS `SessionCredentials` sending `x-amz-security-token`) and standard HTTP settings
  on both ordinary `PutItem`/`Query` calls (retries preserved) and dedicated lower-row hard deletes (one attempt on
  reply loss).
- Custom HTTP forward-proxy routing and builder customization through the six SPI keys, with post-customizer retry
  enforcement neutralizing retry re-enablement attempts and releasing dedicated HTTP clients (v2) and `ExecutorService`
  (v1 async) on disposal.
- Immediate rollback (closing the newly built v2 HTTP client) when a second credentials acquisition fails during
  dedicated one-attempt client construction while keeping the ordinary client usable.
- Continued fail-before-mutation refusal (`UnsupportedOperationException`, zero writes, all rows preserved) when a
  black-box `*ClientFactory` is configured even alongside the new customizer keys.

Accepted 2.0.0 boundaries (outside the single-attempt lower-delete guarantee or unverified on live AWS):

- Arbitrary black-box `*ClientFactory` implementations (including subclasses of `*ClientFactory$Default`), which fail
  lower hard deletes before mutation with `UnsupportedOperationException`.
- Pre-built SDK clients passed directly to `V1JournalRowWriteDriver` / `V2JournalRowWriteDriver` constructors (fail
  lower hard deletes before mutation).
- DAX (`v1-dax` / `v2-dax`) configurations (fail lower hard deletes before mutation).
- `journal-row-driver-wrapper-class-name`, which keeps the legacy delete flow with a startup warning and provides no
  single-attempt guarantee.
- Direct DI container instance injection (bridge through an `ActorSystem` `Extension` from a customizer or provider
  class if needed).
- v2 `SdkPlugin` registered via `builder.addPlugin(...)` on the dedicated one-attempt client (rejected with
  `IllegalArgumentException` while unwinding the HTTP client).
- Live AWS authorization, billing, DAX, live corporate proxies and mTLS, other SDK retry configurations, keys outside
  the observed or derivable set, and migration of two retained payload-bearing soft rows in one table (verified on
  DynamoDB Local only).

## 1.5.0

```{admonition} A change of the default behavior: a new journal event is written only into a key that holds no row
:class: warning

With the JournalHead disabled (the default), a write that follows a stale highest sequence number, read through the
`persistence-id` index or the query cache of DAX, used to replace the stored event without a trace. It now fails with
`DuplicateJournalEventsException`: Pekko calls `onPersistFailure`, the actor stops, and the stored event stays. The
actor recovers again when it is restarted. DAX users should read {ref}`DAX and journal writes <journal-write-dax>`
before they upgrade.

Each new journal event carries a new attribute, `write-token` (about 27 bytes per row). It is not a key, and the table
and index definitions do not change. 1.5.0 reads the rows of older releases as before, and releases up to 1.4.0 read
the rows of 1.5.0 and ignore `write-token`. The journal fails with an `IllegalArgumentException` when its actor is
created if `columns-def.write-token-column-name` is empty or equals the name of another journal column; the defaults
are not affected.

Nodes of 1.4.0 or earlier keep the old condition, so while they run next to nodes of 1.5.0, their writes can still
replace stored events, and after a rollback the guard is gone. Upgrade every node before you run the key migration
tools (see the compatibility item below and {ref}`journal writes <journal-write-condition>`).
```

```{admonition} Pekko 1.7.1 and Scala 2.13.18
:class: warning

pekko-persistence-dynamodb 1.5.0 pulls in Pekko 1.7.1. Align the other Pekko core modules on the class path
(pekko-actor, pekko-stream, pekko-persistence, pekko-cluster and the rest that Pekko releases together),
including the ones that other libraries pull in transitively, to 1.7.1. Projects with their own version
numbers, such as Pekko HTTP and Pekko Connectors, need a release that is compatible with Pekko 1.7.1, not
1.7.1 itself: Pekko has long refused to start an ActorSystem when components of different versions are
present (`pekko.fail-mixed-versions = on`, already the default in 1.1.1), and that failure appears when the
ActorSystem starts, not at compile time. Users of Scala 2.13 need Scala 2.13.18 or later, whatever build
tool they use. Users of Scala 2.12 and Scala 3 can keep their Scala version. The upgrade of Pekko and Scala
needs no migration of stored data. Separately, each new journal event that 1.5.0 writes carries the `write-token`
attribute; see the warning above. Java stays at 8 or later, and Scala stays at 2.12, 2.13, and 3.
```

- Pekko 1.7.1 and Scala 2.13.18 / 2.12.21 (#1054): the library now builds and is tested against Pekko 1.7.1, with
  Scala 2.13.18, 2.12.21, and 3.6.4. The CI job names no longer carry the Scala patch version.
- Pekko 1.7.1 (#1054): `queue-overflow-strategy = "dropnew"` keeps working with the same meaning in
  pekko-persistence-dynamodb 1.5.x and 2.0.0, and you do not need to change it. Pekko deprecates
  `OverflowStrategy.dropNew`, which this value uses in 1.x, so the journal logs a notice that says so; 2.0.0 will use
  `Source.queue(n)`, which Pekko documents as having the same semantics. The values are now compared in the root
  locale, so `"FAIL"` is also accepted under a Turkish or Azerbaijani default locale, and a value with a dotted capital
  `İ`, which only those locales accepted, is now refused.
- Changed (#1054): `replay-batch-size` of 0 or less now fails with an `IllegalArgumentException` when the journal
  actor is created, as it reads its config, and when a migration tool reads its config. Persistent actors that use the
  journal then do not finish their recovery, and the log shows the exception. In 1.4.x, 0 made a replay never finish,
  and a negative value could replay no events although events existed.
- Changed (#1026): the journal now fails with an `IllegalArgumentException` when its journal actor is created, as it
  reads its config, if `columns-def.write-token-column-name` (default `"write-token"`) is empty or equals the name of
  one of the eight other journal columns (`partition-key-column-name`, `sort-key-column-name`,
  `persistence-id-column-name`, `sequence-nr-column-name`, `deleted-column-name`, `message-column-name`,
  `ordering-column-name`, `tags-column-name`), compared case-sensitively. This happens before anything is written or
  read, also in a service that only replays events, and `JournalKeyMigration`, `JournalHeadMigration`, and
  `JournalHeadPreflight` stop in the same way when they read the config. The defaults are not affected; only a
  configuration that already names one of its journal columns `"write-token"`, or that sets an empty name, is refused.
  A `JournalSchema` that you build yourself with the constructor or the `apply` of ten arguments, or a
  `JournalColumnsDefConfig` that you build yourself, is refused in the same way when it is built. The message names
  the keys under `j5ik2o.dynamo-db-journal`, for example `the column of columns-def.message-column-name and the column
  of columns-def.write-token-column-name have the same name "write-token"; set columns-def.write-token-column-name to
  another name`, or `the columns-def.write-token-column-name is empty; set columns-def.write-token-column-name to the
  name of a column of its own`. Set `write-token-column-name` to a name that no other column uses.

- Key migration tools (#1028): `--max-rate` must be a finite number of at least 0.001; a lower value made the rate
  limiter stop pacing after its first request, and `Infinity` did not limit at all. A row under an unknown key names
  the default format locale among the possible causes, and `--reverse --verify` says that it checks the shared keys of
  1.3.0 only for the `persistenceId`s that the table holds rows of.
- Key migration tools (#1028): the dry-run plays the rounds of `--execute` instead of a graph of its own, so it no
  longer counts a copy as merged when the row that its target waits for does not move, or a row as moved after a
  row that stays because its copy under the target key has other contents. Without a rejection of DynamoDB (400 KB)
  or a row that the tool gives up, it gives the rows that `--execute` moves, merges, and leaves; with them,
  `--execute` moves fewer. The dry-run checks each target key once, however many rows need it (it used to check it once for each of
  them); a copy of the same row under a target key is still read again to compare the two copies, one request for
  each copy. `--execute`
  no longer groups every pending row again in each round, so a run where many rows need one key (such as a
  `--reverse` of many `persistenceId`s that share their key of 1.3.0) costs about one step per row.
- Binary compatibility of `pekko-persistence-dynamodb-base-v2` (#1044): the classes
  `KeyMigration.Occupant`, `KeyMigration.Free`, `KeyMigration.SameRow`, `KeyMigration.OtherRow`, and
  `KeyMigration.OtherItem` are removed. They were private to `object KeyMigration` (the view of a target key of the
  old dry-run), so no code outside it could name them; MiMa lists them, and the build accepts the change.
- Key migration tools (#1041): `--segments` and `--parallelism` must be whole numbers from 1 to 1000. The scan of the
  moves and of the dry-run starts one thread for each segment at once, and the rows are then moved or checked with up
  to `--parallelism` threads, so a larger value could exhaust the memory of the JVM while it starts the threads.
- Journal writes (#1026), a change of the default behavior: with the JournalHead disabled (the default), a new event is
  written only into a key that holds no row. A write that follows a stale highest sequence number, read through the
  eventually consistent `persistence-id` index or the query cache of DAX, used to replace the stored event without a
  trace; it now fails with `DuplicateJournalEventsException`, as with the JournalHead enabled. A row of another
  `persistenceId` fails it with `KeyConflict`, as before, and so does a row of the same `persistenceId` at another
  sequence number, which only a sort key resolver of your own that ignores the sequence number gives and which used to
  be replaced. Pekko calls `onPersistFailure`, the actor stops, and the stored event stays; the actor recovers again
  when it is restarted. Replays still read the index, so a recovery can still miss events. The JournalHead path does
  not change. See {ref}`journal writes <journal-write-condition>`.
- Journal writes (#1026): with the JournalHead disabled, the `AtomicWrite`s of one call of `asyncWriteMessages` go in
  one write, and a failed write deletes every new event that it may have written, also when a `PutItem` failed for a
  reason other than the condition (it used to fail at the first failure and leave the rows that were written). The
  failure is reported once every row has a result, so it can come later. A refused row costs one strongly consistent
  `GetItem` and a deleted row one conditional `DeleteItem`; a write that succeeds sends the same requests as before. A
  failed write now reaches DynamoDB Streams and Kinesis Data Streams as an insert and a remove of each deleted row.
- Stored rows (#1026): each new journal event carries the attribute `write-token`, a 16-byte Binary value that marks
  the row of one write, about 27 bytes per row. The plugin uses it only while the write runs, to count a row that a
  resent request already wrote as written and to delete only its own rows in an undo. Its name is
  `columns-def.write-token-column-name`. A soft delete rewrites a row without it. It is not a key, and the table and
  index definitions do not change; it appears in the stream records, and in the `persistence-id` index when the index
  projects all attributes.
- Compatibility with older releases (#1026): 1.5.0 reads the rows of every older release as before, and releases up to
  1.4.0 read the rows of 1.5.0 and ignore `write-token`. Nodes of 1.4.0 or earlier keep the old condition, so while they
  run next to nodes of 1.5.0, their writes can still replace stored events; upgrade every node before you run the key
  migration tools. After a rollback, the guard is gone. The public API adds
  `JournalColumnsDefConfig.writeTokenColumnName`, `JournalSchema.writeToken`, and
  `JournalRowCodec.encode(row, key, writeToken)`, and keeps the existing `apply`, `copy`, and `encode`. The factory
  `JournalSchema(tableName, journalRowsIndexName, columns)` and `JournalSchema.fromPluginConfig` carry the configured
  name; a `JournalSchema` made with the constructor of its ten attribute names, or with `copy`, carries the default
  name `write-token`.
- DAX users (#1026): a recovery that reads a highest sequence number from the query cache of DAX now makes the next
  write fail, and an actor that recovers, writes, and recovers again within the TTL of the query cache (5 minutes by
  default), for example after a passivation or a rebalance, fails on every recovery until the cached result expires,
  also without a key migration. A cached empty result does this to a new `persistenceId` too. Set `query-ttl-millis` to
  0 in the parameter group of the DAX cluster of the journal, or restart the actor with a backoff longer than that TTL
  ({ref}`DAX and journal writes <journal-write-dax>`). DAX was not measured with this change. Sending these queries
  around DAX is tracked in [#1050](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1050).
- Timeouts (#1026): a failed write runs its `PutItem`s, the `GetItem`s of its refused rows, and the `DeleteItem`s of its
  undo one step after another, and with the default settings (no `api-call-timeout`, a Netty `read-timeout` of 30
  seconds) it can take longer than the `call-timeout` of the circuit breaker of Pekko (10 seconds). The actor then
  stops while the write runs, and a recovery on another node can replay rows that the undo deletes later. Set
  `api-call-timeout` (or the timeout of your `client-version`) explicitly, so that the longest requests of the three
  steps add up to less than `call-timeout`, and stop persistent actors in Cluster Sharding with a stop message of your
  own. {ref}`Journal writes <journal-write-condition>` gives the setting of each `client-version`.

## 1.4.0

```{admonition} Experimental key format and key migration tools; the defaults do not change
:class: warning

1.4.0 adds a new key format (the `PlainText` key resolvers) and the key migration tools that move the rows of 1.3.0 to
it. Both are experimental.

The defaults are those of 1.3.0. If you do not change your configuration, the keys and the stored rows stay as they are,
byte for byte, and no extra request is sent. This also holds when your configuration names the resolvers of 1.3.0,
`PartitionKeyResolver$PersistenceIdBased` and `SortKeyResolver$PersistenceIdWithSeqNr`, explicitly. The other settings
keep their names.

If you select the new resolvers and migrate, note these limits:

- The migration is offline. Every application that writes to or recovers from the tables must be stopped while it
  runs; `--execute` requires `--writers-stopped`.
- A move reaches DynamoDB Streams and Kinesis Data Streams as an insert and a remove, which a consumer can receive in
  either order, also after it resumes; a consumer identifies the events by `persistenceId` and sequence number, or
  rebuilds its data from the table. With a global table, run `--verify` in every region, compare its numbers of rows
  with the region that ran the tools, and wait for the replication, before the application starts in any.
- The `persistence-id` index is eventually consistent, so `--verify` only says that the rows matched when it checked
  them. {ref}`Before you start the application <key-migration-restart>` says what to do before the application starts.
- The resolvers and the tools were measured on DynamoDB Local only. They were not measured on DynamoDB in AWS or with
  DAX.
- No test has moved rows that the published JARs actually wrote. The keys of the releases are checked as fixed values
  that the key functions of the published sources give.
- With the JournalHead disabled (the default), stopping the application and running `--verify` twice, some minutes
  apart, lowers the risk that a recovery replaces a moved event, and does not remove it (#1026). The journal tool warns
  about it at the start.

{ref}`Moving the old rows <key-migration>` gives the steps. The follow-up work is tracked in
[#1026](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1026) (a guard on the write side against stale
reads of the index), [#1027](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1027) (a test with rows that
the published JARs wrote), [#1028](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1028) (the output and
the argument checks of the tools), and [#1014](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1014) (the
key format and the migration).

The 13 published modules are binary compatible with 1.3.0. MiMa against the 1.3.0 artifacts on Maven Central found no
problem in them for Scala 2.12, 2.13, and 3.
```

### Experimental: resolvers that give every persistence id a key of its own

The key resolvers that you have configured do not change: a `persistenceId` gets the same journal and snapshot keys as
in 1.3.0, byte for byte, and no extra request is sent. This holds for the defaults and for a configuration that names
`PartitionKeyResolver$PersistenceIdBased` and `SortKeyResolver$PersistenceIdWithSeqNr` explicitly, as the examples of
1.3.0 did.

The new `PartitionKeyResolver$PlainTextPersistenceIdBased` and `SortKeyResolver$PlainTextPersistenceIdWithSeqNr`, one
pair in `com.github.j5ik2o.pekko.persistence.dynamodb.journal` and one in
`com.github.j5ik2o.pekko.persistence.dynamodb.snapshot`, split a `persistenceId` at the first `persistence-id-separator`, matched as plain text (#1009,
#1014). You select them by these class names. Two `persistenceId`s no
longer get the same key, so the `persistenceId`s that fail with `KeyConflict` in 1.3.0 because they share a key can be
written, and so can `persistenceId`s that 1.3.0 could not write at all, such as `order-` or any `persistenceId` with the
separator `.`. When `skey` would exceed 1,024 bytes or `pkey` 2,048 bytes, its text is replaced with a marked SHA-256.

These resolvers are experimental. {ref}`The new key format <key-format-change>` describes them; before you select them:

- The rows of 1.3.0 keep their old keys until you move them with the key migration tools below. Until then, the
  resolvers still replay, delete, and update the old rows and load and delete their snapshots, next to the rows written
  under the new keys. For a `persistenceId` whose key changes, that costs extra conditional requests, which
  `legacy-keys-enabled = false` stops after the migration.
- They change the keys of `persistenceId`s that the 1.3.0 split, which read the separator as a regular expression,
  divided differently from the split at the first separator: with `-`, those that contain it two or more times; with
  `|`, nearly every one that contains it.
- Until the old rows are moved, a new key can be the old key of another `persistenceId`, for example `Order-` and
  `Order--23`, or `A|B` and `AB|98` with the separator `|`. Such a write fails with `KeyConflict` (with the JournalHead,
  `DuplicateJournalEventsException`), and the row of the other `persistenceId` stays as it is.
- They were measured on DynamoDB Local only, not on DynamoDB or with DAX.
- A later release is planned to make them the default.

### Experimental: key migration tools for the rows of 1.3.0

`com.github.j5ik2o.pekko.persistence.dynamodb.journal.migration.JournalKeyMigration` (`journal-v2`) and
`com.github.j5ik2o.pekko.persistence.dynamodb.snapshot.migration.SnapshotKeyMigration` (`snapshot-v2`), each run by its
`main`, move the journal and snapshot rows
that 1.3.0 wrote to the keys of the PlainText resolvers (#1014). You need them only after you select those resolvers;
with the default resolvers the keys do not change. The migration is offline: `--execute` requires
`--writers-stopped`, and every application that writes to or recovers from the tables must be stopped while it runs,
because the `persistence-id` index is updated asynchronously. Both tools run as a dry-run unless you pass `--execute`, move each
row in one `TransactWriteItems` (a conditional `Put` under the new key and a conditional `Delete` under the old key),
and can be run again after a stop. `--reverse` moves the rows back to the keys of 1.3.0 before a rollback, and lists the
rows that cannot go back. `--max-rate`, `--parallelism`, `--segments`, and `--persistence-id` limit the run; `--max-rate` also paces each page of
the scan and each read of the dry-run. Each tool warns at the start that it cannot check that the writers are stopped
(with `--execute`), that it does not go through DAX (with a DAX `client-version`), and, for the journal, that the
JournalHead is disabled. `--execute` exits with 1 when a
selected row is left. `--verify` checks the whole table and its `persistence-id` index, comparing the rows of each persistence id as
sums of 128 bits of their SHA-256 digests (a probabilistic comparison), and is
the check that the migration ends with; what it reports is what it observed, because the index is eventually
consistent, and the documentation says what to do before the application starts (#1026 tracks a guard on the write
side). The
tools do not swap rows that hold each other's new keys, and do not merge copies of the same row whose contents differ;
they list them. When two rows need the same key, the one that the dry-run names gets it; when that row does not reach
the key in a run (DynamoDB rejects it, or the tool gives up), the other row is not moved in that run, so a later run
ends as one uninterrupted run would. An item without a `persistence-id` string or a whole `sequence-nr` is listed as an
item that is not a row, and a move to its key is listed as blocked; `--verify` lists such items too, and does not
match while the table holds one (#1035). `--execute` also exits with 1 when it sees a sign of another writer. The rows
of issue #831 (`skey` is the sequence number alone in 19 digits, written up to 1.0.59) move too, also with the default resolvers. The dry-run lists the
`persistenceId`s that shared keys in 1.3.0 with the sequence numbers that have no row, which may be events that were
replaced up to 1.2.0; the tools cannot restore them. {ref}`Moving the old rows <key-migration>` gives the steps and the
cost measured on DynamoDB Local. The tools are experimental: DynamoDB and DAX were not measured, and they must run with
the default format locale of the application that wrote the rows.

## 1.3.0

```{admonition} Binary incompatibility in pekko-persistence-dynamodb-test
:class: warning

`pekko-persistence-dynamodb-test` 1.3.0 is not binary compatible with 1.2.0. A class that was compiled against the
1.2.0 version of this module and mixes in `DynamoDBContainerHelper` or `DockerControllerHelperUtil` fails with
`AbstractMethodError` when it runs with 1.3.0 without being compiled again. The cause is #922: the helper now
overrides `createDockerContainer`, `startDockerContainer`, `stopDockerContainer`, `removeDockerContainer`, and, on
Scala 3, `run`, and the compiler adds a method for each `super` call to the trait. Compile your test sources again with
1.3.0. A test library that was published compiled against 1.2.0 must be published again.

The other 12 published modules, which run in production, are binary compatible with 1.2.0. MiMa against the 1.2.0
artifacts on Maven Central found no problem in them for Scala 2.12, 2.13, and 3.
```

### A write no longer replaces the journal row or the snapshot of another persistence id

The default key resolvers of the journal and the snapshot store give two `persistenceId`s the same key when they
differ only after the second separator, or when the separator is a regular expression metacharacter such as `|`
(#1009). Up to 1.2.0, with the JournalHead disabled, the later write silently replaced the journal row of the other
`persistenceId`, and its events were lost; snapshots were replaced in every mode.

The keys are unchanged. Every journal write, delete, and in-place update, and every snapshot save and delete, now
carries a condition that the key holds no row or a row of the same `persistenceId`. A write that would replace the
row of another `persistenceId` fails with `JournalRowStoreException.KeyConflict` or `SnapshotStoreException.KeyConflict`,
which name both `persistenceId`s; the actor gets `onPersistFailure` or `SaveSnapshotFailure`. A delete leaves the
other row, and an in-place update is refused with `JournalHeadRowUpdateRejectedException`. Rewrites of rows of the
same `persistenceId`, such as a soft delete or a snapshot saved again at the same sequence number, work as before. With
the JournalHead enabled, a conflicting journal write keeps failing with `DuplicateJournalEventsException`.

A `persistenceId` that conflicts cannot write the sequence numbers whose keys another `persistenceId` holds. The
compatibility note in {ref}`Persistence id separator <persistence-id-separator>` describes the affected
`persistenceId`s and the workaround. Events and snapshots that earlier releases already replaced cannot be restored.

You can be affected if a `persistenceId` contains `persistence-id-separator` (default `-`) two or more times, such as
`shopping-cart-1`, or if the separator is a regular expression metacharacter such as `|`. Two such `persistenceId`s
share a key only when the parts before and after the first separator and their shard number also match. After the
upgrade, a conflict shows up as follows:

- A journal write with the JournalHead disabled fails with `JournalRowStoreException.KeyConflict`, and the actor
  stops through `onPersistFailure`.
- A journal write with the JournalHead enabled fails with `DuplicateJournalEventsException`, as in 1.2.0.
- A snapshot save fails with `SnapshotStoreException.KeyConflict`. The actor receives `SaveSnapshotFailure` and keeps
  running.

Until a later release fixes the key format, give new `persistenceId`s the separator at most once, and do not choose a
metacharacter as the separator of a new table. Do not change `persistence-id-separator` or the `persistenceId`s of
data that already exists: the keys change, and the earlier events and snapshots can no longer be found.

Because `BatchWriteItem` cannot carry a condition, the journal and the snapshot store now write and delete each row
with its own `PutItem` or `DeleteItem`, up to `batch-write-item-limit` (25) requests at a time. The consumed write
capacity is unchanged. A write of N events sends N requests instead of ⌈N/25⌉. The throughput of the plugin did not
change beyond the variation between runs. This was measured on DynamoDB Local only; the latency and the throttling of
DynamoDB itself were not measured. A throttled `PutItem` is retried by the AWS SDK, where a `BatchWriteItem` left unprocessed items for the
plugin to send again.

The IAM policy of the plugin must allow `dynamodb:PutItem` and `dynamodb:DeleteItem` on the journal and snapshot
tables, and `dynamodb:GetItem`, which reads the persistence id that holds a conflicting key. A policy that allowed only
`dynamodb:BatchWriteItem` for multi-row writes and for snapshot deletes fails with an access-denied error after the
upgrade. `dynamodb:BatchWriteItem` is no longer used.

A write whose event conflicts deletes the other new events of the same `persistAll` again, so a restarted actor does
not replay part of it.

`JournalRowStoreException.BatchWriteRetriesExhausted` and `SnapshotStoreException.BatchWriteRetriesExhausted` are no
longer raised by the stores. They remain in the API.

There is no setting to go back to `BatchWriteItem`.

A later release will change the key format so that the `persistenceId`s that conflict can be written, and will
provide a migration tool for the rows that already exist (#1014).

### JournalHead migration dry-run reports source details

The dry-run now defines a raised item as a journal or snapshot sequence ahead of the head. This can indicate writes
from nodes with head mode disabled, but it does not prove that cause. A serialization rejection creates no journal
row and does not cause a raised item. A later head-enabled write can move the head past earlier sequence gaps, so a
later dry-run may no longer reveal earlier mixed writes. The dry-run also lists and counts persistence ids found in
snapshots but not in the journal so operators can compare them with hard-delete history.
Snapshot-only ids are not treated as errors, and `--execute` behavior is unchanged.

### JournalHead migration can select persistence ids and report progress

`JournalHeadMigration` accepts `--persistence-id VALUE`, repeated, to migrate only the given persistence ids, and
`--progress` to print scan diagnostics to stderr (#939). See [JournalHead](journal-head.md) for the details. The
command now rejects unknown flags, extra positional arguments, and equals syntax such as `--persistence-id=value`
before it starts; earlier releases ignored them silently.

### DynamoDBContainerHelper uses a port that Docker assigns

`DynamoDBContainerHelper` in `pekko-persistence-dynamodb-test` now asks Docker for a free host port and reads it back
from the container, instead of choosing a port before the container starts (#922). Reading `dynamoDBPort` starts the
container. The helper starts the container once and keeps it while the suite runs, so the port does not change between
tests. `controller`, `dynamoDBEndpoint`, `dockerControllers`, and `waitPredicatesSettings` are now `lazy val`s; a
suite that overrides one of them must override it with a `lazy val`. See the binary incompatibility note at the top of
this section.

### The test module is covered by the public API check

The public declarations of `pekko-persistence-dynamodb-test` are now recorded in `schema-check/public-api-baseline.txt`, together with those of the other published modules. A change that removes or adds a public declaration in `DynamoDBContainerHelper`, `DockerControllerHelperUtil`, `DynamoDBLocalFixture`, `ConfigHelper`, or `RandomPortUtil` fails `ApiCompatibilitySpec` until the baseline is regenerated (#947).

The check reads the declarations written in PPD's sources. It has two limits for this module:

- Members inherited from docker-controller-scala are not recorded. Examples are `dockerControllers`, `dockerClient`, `disposeResources()`, and the eight `before/after*Containers` hooks. The check records the parent types in the `extends` clause, so replacing `DockerControllerHelper` or `DockerControllerSpecSupport` fails the check. A docker-controller-scala version change that alters the inherited members does not fail the check.
- Protected members are not recorded, as in the other modules. Examples are `dynamoDBClient`, `waitDynamoDBLocal`, and `createJournalTable`, which suites override or call.

Review a docker-controller-scala upgrade and a change to a protected member of the helper by hand.

### Docker Compose controller users must add s2util

The published `pekko-persistence-dynamodb-test` artifact no longer includes `org.seasar.util:s2util` through `docker-controller-scala`. Maven Central does not host `s2util`, so Central-only users could not resolve the `test` module (#942).

`DynamoDBContainerHelper` starts DynamoDB Local without `s2util`, so PPD's helper is unaffected. If you pass docker-controller-scala's `DockerComposeController` to `dockerControllers` to use Compose features, the controller may fail at runtime with `NoClassDefFoundError`.

To use Compose features, add `s2util` and the Seasar resolver to your build:

```scala
resolvers += "Seasar Repository" at "https://maven.seasar.org/maven2/"
libraryDependencies += "org.seasar.util" % "s2util" % "0.0.1"
```

### Unbounded batch-write retry flow is deprecated

`StreamWriteClient.recursiveBatchWriteItemFlow` in both `base-v1` and `base-v2` is now deprecated.
Its public signature and runtime behavior remain unchanged.
The flow resubmits unprocessed items for the configured table without a retry limit and accumulates responses until completion.
Persistent unprocessed items can therefore prevent completion and keep increasing memory use.

For ordinary journal and snapshot operations, use the existing shared stores, `JournalRowStore` and `SnapshotStore`.
For low-level operations, `adapter.run(Operation.BatchWrite(...))` reports unprocessed items as a failure with `BatchWriteUnprocessedItemsException`.
The caller must define an explicit bounded retry policy, including when to stop and how to handle exhaustion and partial writes.

`batchWriteItemFlow` does not resubmit unprocessed items and is not a bounded retry replacement.
Its optional `RestartFlow` backoff restarts the stream after failures but does not guarantee replay of the failed element.

### Java 11 is the documented minimum version

The README and the overview claimed Java 1.8+, while CI tested Java 11, 17, and 19. The product decision is to document the versions that CI tests, so the documents now name Java 11, 17, and 19. Java 8 is no longer a supported configuration.

The build still targets Java 8 bytecode, so an existing Java 8 deployment can run these artifacts. CI does not test that configuration.

The `schema-check` version check fails when the documented versions and the CI matrix disagree. To keep Java 8 support, add it to the matrix in `.github/workflows/ci.yml` and to both documents.
