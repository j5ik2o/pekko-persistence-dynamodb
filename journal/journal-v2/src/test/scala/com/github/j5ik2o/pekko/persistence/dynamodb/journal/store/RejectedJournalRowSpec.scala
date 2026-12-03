/*
 * Copyright 2026 Junichi Kato
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.store

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.BackoffConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{
  AttributeMap,
  CapabilityProfile,
  ClientVariant,
  DdbClientAdapter,
  DdbValue,
  Operation,
  OperationResult,
  RowKey,
  TransactItem
}
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.v2.V2ClientAdapter
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.DuplicateJournalEventsException
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.JournalSchema
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ JournalPluginContext, JournalRow }
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ConfigHelper, DockerAssignedPort, DynamoDBContainerHelper }
import com.typesafe.config.ConfigFactory
import org.scalacheck.Gen
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks
import software.amazon.awssdk.auth.credentials.{ AwsBasicCredentials, StaticCredentialsProvider }
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.{ AttributeValue, DeleteItemRequest, ScanRequest }

import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.{ Failure, Success, Try }

object RejectedJournalRowSpec extends DockerAssignedPort {

  /** What the key of one row of the write holds before the write. */
  sealed trait KeyState
  object KeyState {

    /** No row. The write puts its row there. */
    case object Empty extends KeyState

    /** The row of another persistence id that shares the key (#1009). */
    final case class OtherId(deleted: Boolean) extends KeyState

    /** The event of the same persistence id and sequence number, written by another write. With `sameBytes` its message
      * bytes are those of this write but its `ordering` differs, as a `PersistentRepr` serializer without the
      * writerUuid gives in another millisecond: the design compares the bytes and the `ordering` (W-S) or a
      * `write-token` (W-T), so both options refuse it.
      */
    final case class OtherWrite(deleted: Boolean, sameBytes: Boolean) extends KeyState

    /** The event of the same persistence id and sequence number with the message bytes and the `ordering` of this
      * write, written by another write before it: the set U* of the #1026 design. W-S would take it for this write; the
      * owner chose W-T, whose `write-token` tells it from this write, so it is an event of another write. With
      * `anotherToken` the row carries the valid `write-token` that the other write put, a token of its own and not the
      * one of this write; without it the row carries none, as a row of a release before the token does.
      */
    final case class SameBytesAndOrdering(anotherToken: Boolean) extends KeyState
  }

  /** What happens to the PutItem of one row on its way (the sets F_resend and F_put of the #1026 design). */
  sealed trait PutFault
  object PutFault {

    /** The PutItem reaches DynamoDB and its response comes back. */
    case object NoFault extends PutFault

    /** DynamoDB applies the first PutItem but its response is lost: the plugin sees a failure, and the write backoff
      * (`RestartSource`) sends the same request again.
      */
    case object LoseFirst extends PutFault

    /** The SDK sends the same request twice, as its own retry does after a lost response (it retries whatever
      * `write-backoff` says), and the plugin sees only the result of the second one.
      */
    case object SdkRetry extends PutFault

    /** DynamoDB applies the first PutItem, and the response to it and to every resend is lost: the resends do not
      * return (P10b).
      */
    case object LoseEvery extends PutFault
  }

  /** One row of the write: what its key holds, and what happens to its PutItem. */
  final case class RowCase(state: KeyState, fault: PutFault) {
    def loseFirstResponse: Boolean = fault == PutFault.LoseFirst
  }

  final case class WriteCase(firstSequenceNr: Long, rows: Vector[RowCase]) {
    def sequenceNrs: Vector[Long] = rows.indices.map(firstSequenceNr + _).toVector
    def at(state: KeyState => Boolean): Vector[Long] =
      rows.zip(sequenceNrs).collect { case (row, seq) if state(row.state) => seq }
  }

  /** What a key holds, as the fields that a write must not change. */
  final case class Stored(
      persistenceId: String,
      sequenceNr: Long,
      deleted: Boolean,
      message: Vector[Byte],
      ordering: Long
  )

  /** The rows that a write case seeds and the rows that it writes, and the outcome after the write. */
  final case class Played(
      persistenceId: String,
      otherIdOf: Map[Long, String],
      seeded: Map[Long, Stored],
      written: Map[Long, Stored],
      result: Try[Long],
      lostResponses: Set[Long],
      after: Map[Long, Option[Stored]],
      seededTokens: Map[Long, Vector[Byte]] = Map.empty,
      tokensAfter: Map[Long, Option[Vector[Byte]]] = Map.empty,
      retriedBySdk: Set[Long] = Set.empty,
      lostDeleteResponses: Int = 0,
      lostDeleteKeys: Set[RowKey] = Set.empty,
      deleteAttempts: Map[RowKey, Int] = Map.empty,
      lostExceptions: Map[Long, ResponseLost] = Map.empty,
      deleteOutcomes: Map[RowKey, DeleteOutcome] = Map.empty
  )

  /** The response to a request of the row `sequenceNr` (none for a DeleteItem) was lost after DynamoDB applied it. */
  final class ResponseLost(val sequenceNr: Option[Long], detail: String)
      extends RuntimeException(s"the response was lost: $detail")

  final class ReadFailed(detail: String) extends RuntimeException(s"the read failed: $detail")

  /** The final outcome of a DeleteItem for a key, after any resend by the write backoff: the response came back, or it
    * was lost with the `ResponseLost` the adapter surfaced. A successful resend overwrites a lost first response, so
    * the outcome is what the undo of the key observed in the end.
    */
  sealed trait DeleteOutcome {
    def isLost: Boolean
  }
  object DeleteOutcome {

    /** DynamoDB applied the DeleteItem and its response came back. */
    case object Returned extends DeleteOutcome {
      def isLost: Boolean = false
    }

    /** DynamoDB applied the DeleteItem and its response was lost; `exc` is the instance the adapter surfaced. */
    final case class Lost(exc: ResponseLost) extends DeleteOutcome {
      def isLost: Boolean = true
    }
  }
}

/** Issue #1026: a new event is written with `attribute_not_exists(pkey)`, and each row that the condition rejected is
  * classified by a strongly consistent read of its key. These tests check that classification by its result and by the
  * rows in the table, on DynamoDB Local, without the way the design tells a retry of this write from another write
  * (`write-token`, the message bytes, or a client request token):
  *
  *   - the key holds a row of another persistence id: the write fails with `KeyConflict`;
  *   - the key holds the row that this write put there, and the response was lost: the retry counts as written;
  *   - the key holds the event of the same id and sequence number from another write: the write fails with
  *     `DuplicateJournalEventsException` and the row stays as it was;
  *   - the key cannot be read again: the write fails with `KeyConflict`, with the failed read suppressed in it.
  *
  * A soft delete (`deleted = true`) rewrites the event of the same id as before, and is neither classified nor undone.
  * When rows of more than one class refuse the write, `DuplicateJournalEventsException` wins, then the `KeyConflict` of
  * the lowest sequence number. A retry of this write is made by losing the response to a PutItem that DynamoDB applied,
  * so the write backoff sends the same request again. Another write is a row seeded before the write, with another
  * message, or with the same message bytes and another `ordering`.
  */
final class RejectedJournalRowSpec
    extends AnyWordSpec
    with Matchers
    with ScalaCheckDrivenPropertyChecks
    with BeforeAndAfterAll
    with DynamoDBContainerHelper {
  import RejectedJournalRowSpec._

  override lazy val dynamoDBPort: Int      = RejectedJournalRowSpec.dynamoDBPort
  override lazy val controller             = RejectedJournalRowSpec.controller
  override val legacyJournalTable: Boolean = false

  private val timeout   = 60.seconds
  private val idCounter = new AtomicInteger(0)

  private lazy val config = ConfigHelper.config(
    Some("journal-reference"),
    legacyConfigFormat = false,
    legacyJournalMode = false,
    dynamoDBHost = "localhost",
    dynamoDBPort = dynamoDBPort,
    clientVersion = ClientVersion.V2.toString,
    clientType = ClientType.Sync.toString,
    softDelete = true,
    headEnabled = false
  )

  private implicit lazy val system: ActorSystem = ActorSystem("rejected-journal-row-spec", config)

  private lazy val pluginContext = JournalPluginContext(
    system,
    JournalPluginConfig.fromConfig(system.settings.config.getConfig("j5ik2o.dynamo-db-journal"))
  )

  private lazy val schema: JournalSchema = JournalSchema.fromPluginConfig(pluginContext.pluginConfig)

  private lazy val v2Client: DynamoDbClient = DynamoDbClient
    .builder()
    .endpointOverride(URI.create(dynamoDBEndpoint))
    .region(Region.AP_NORTHEAST_1)
    .credentialsProvider(
      StaticCredentialsProvider.create(AwsBasicCredentials.create(dynamoDBAccessKeyId, dynamoDBSecretAccessKey))
    )
    .build()

  /** Reaches DynamoDB Local without a fault: seeds and reads rows. */
  private lazy val direct: DdbClientAdapter =
    new V2ClientAdapter(ClientVariant.V2, None, Some(v2Client), system.dispatcher)

  private val writeBackoff: BackoffConfig = BackoffConfig(
    sourceConfig = ConfigFactory.empty(),
    enabled = true,
    minBackoff = 1.millis,
    maxBackoff = 5.millis,
    randomFactor = 0.0,
    maxRestarts = 3
  )

  private val readBackoff: BackoffConfig = writeBackoff.copy(enabled = false)

  /** Applies every request, and replaces the response to the first PutItem of each listed (persistence id, sequence
    * number) in `lose` with a failure after DynamoDB applied it. The PutItem may be sent as a one-item transaction too.
    * The first PutItem of each one in `sdkRetried` is sent twice, and only the second result comes back. Every GetItem
    * of a key in `unreadable` fails without reaching DynamoDB. With `loseDeletes`, the response to the first DeleteItem
    * of each key is lost after DynamoDB applied it. The response to every PutItem of each one in `loseEvery` is lost
    * after DynamoDB applied it.
    */
  private final class LosingResponses(
      lose: Set[(String, Long)],
      unreadable: Set[RowKey] = Set.empty,
      sdkRetried: Set[(String, Long)] = Set.empty,
      loseDeletes: Boolean = false,
      loseEvery: Set[(String, Long)] = Set.empty
  ) extends DdbClientAdapter {
    private val lost             = ConcurrentHashMap.newKeySet[(String, Long)]()
    private val sentTwice        = ConcurrentHashMap.newKeySet[(String, Long)]()
    private val lostDeletes      = ConcurrentHashMap.newKeySet[RowKey]()
    private val deletesSent      = new ConcurrentHashMap[RowKey, AtomicInteger]()
    private val lostResponsesMap = new ConcurrentHashMap[Long, ResponseLost]()
    private val deleteOutcomeMap = new ConcurrentHashMap[RowKey, DeleteOutcome]()

    private def setOf[A](values: java.util.Set[A]): Set[A] = {
      val builder = Set.newBuilder[A]
      values.forEach(entry => builder += entry)
      builder.result()
    }

    def lostResponses: Set[(String, Long)] = setOf(lost)

    def retriedBySdk: Set[(String, Long)] = setOf(sentTwice)

    def lostDeleteResponses: Set[RowKey] = setOf(lostDeletes)

    /** The last `ResponseLost` instance the adapter surfaced for the row, keyed by sequence number. With `LoseEvery`
      * the write backoff retries and loses again, so the last instance is the one the store reports as the row's cause.
      */
    def lostExceptions: Map[Long, ResponseLost] = {
      val builder = Map.newBuilder[Long, ResponseLost]
      lostResponsesMap.forEach((seq, exc) => builder += seq -> exc)
      builder.result()
    }

    /** How many times each key was sent a DeleteItem, a resend by the write backoff included. */
    def deleteAttempts: Map[RowKey, Int] = {
      val builder = Map.newBuilder[RowKey, Int]
      deletesSent.forEach((key, count) => builder += key -> count.get())
      builder.result()
    }

    /** The final outcome of the DeleteItem of each key: the last response that came back or was lost. */
    def deleteOutcomes: Map[RowKey, DeleteOutcome] = {
      val builder = Map.newBuilder[RowKey, DeleteOutcome]
      deleteOutcomeMap.forEach((key, outcome) => builder += key -> outcome)
      builder.result()
    }

    override val capabilities: CapabilityProfile = direct.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = {
      val target = putItemOf(operation).flatMap(eventOf).filter(lose.contains)
      val twice  = putItemOf(operation).flatMap(eventOf).filter(sdkRetried.contains)
      operation match {
        case Operation.Delete(_, key, _) =>
          deletesSent.computeIfAbsent(key, _ => new AtomicInteger(0)).incrementAndGet()
          ()
        case _ => ()
      }
      operation match {
        case Operation.Get(_, key, _) if unreadable(key) =>
          Source.failed(new ReadFailed(key.toString))
        case Operation.Delete(_, key, _) =>
          if (loseDeletes && lostDeletes.add(key)) {
            direct.run(operation).flatMapConcat { result =>
              val exc = new ResponseLost(None, s"delete $key $result")
              deleteOutcomeMap.put(key, DeleteOutcome.Lost(exc))
              Source.failed(exc)
            }
          } else {
            direct.run(operation).map { result =>
              deleteOutcomeMap.put(key, DeleteOutcome.Returned)
              result
            }
          }
        case _ =>
          (twice, putItemOf(operation).flatMap(eventOf).filter(loseEvery.contains)) match {
            case (Some(event), _) if sentTwice.add(event) =>
              direct.run(operation).flatMapConcat(_ => direct.run(operation))
            case (_, Some(event)) =>
              direct.run(operation).flatMapConcat { result =>
                val exc = new ResponseLost(Some(event._2), s"every $event $result")
                lostResponsesMap.put(event._2, exc)
                Source.failed(exc)
              }
            case _ => runPut(operation, target)
          }
      }
    }

    private def runPut(operation: Operation, target: Option[(String, Long)]): Source[OperationResult, NotUsed] = {
      target match {
        case Some(event) if lost.add(event) =>
          direct.run(operation).flatMapConcat { result =>
            val exc = new ResponseLost(Some(event._2), s"$event $result")
            lostResponsesMap.put(event._2, exc)
            Source.failed(exc)
          }
        case _ =>
          direct.run(operation)
      }
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = direct.queryAll(query)

    override def close(): Unit = ()

    private def putItemOf(operation: Operation): Option[AttributeMap] = operation match {
      case Operation.Put(_, item, _)                                     => Some(item)
      case Operation.TransactWrite(Vector(TransactItem.Put(_, item, _))) => Some(item)
      case _                                                             => None
    }

    private def eventOf(item: AttributeMap): Option[(String, Long)] =
      for {
        pid <- item.get(schema.persistenceId).collect { case DdbValue.Str(value) => value }
        seq <- item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong }
      } yield pid -> seq
  }

  private def storeOver(adapter: DdbClientAdapter, writeBackoff: BackoffConfig = writeBackoff): JournalRowStore =
    new JournalRowStore(
      schema = schema,
      partitionKeyResolver = pluginContext.partitionKeyResolver,
      sortKeyResolver = pluginContext.sortKeyResolver,
      adapter = adapter,
      queryBatchSize = pluginContext.pluginConfig.queryBatchSize,
      consistentRead = true,
      batchWriteLimit = 25,
      readBackoffConfig = readBackoff,
      writeBackoffConfig = writeBackoff,
      headConfig = None
    )

  private lazy val directStore = storeOver(direct)

  override def afterStartContainers(): Unit = {
    super.afterStartContainers()
    createTable()
  }

  override def beforeStopContainers(): Unit = {
    deleteTable()
    super.beforeStopContainers()
  }

  /** The container starts again for each test on the same port, so the client and the system live for the suite. */
  override protected def afterAll(): Unit = {
    try {
      v2Client.close()
      Await.result(system.terminate(), timeout)
    } finally super.afterAll()
  }

  private def await[T](source: Source[T, NotUsed]): T = Await.result(source.runWith(Sink.last), timeout)

  private def uniqueId(name: String): String = s"rejected-$name-${idCounter.incrementAndGet()}"

  private def keyOf(persistenceId: String, sequenceNr: Long): RowKey =
    directStore.keyCodec.keyOf(
      PersistenceId(persistenceId),
      SequenceNumber(sequenceNr),
      pluginContext.partitionKeyResolver,
      pluginContext.sortKeyResolver
    ) match {
      case Right(key)  => key
      case Left(error) => fail(s"cannot build the key of $persistenceId/$sequenceNr: $error")
    }

  private def bytes(text: String): Array[Byte] = text.getBytes(StandardCharsets.UTF_8)

  private def row(persistenceId: String, sequenceNr: Long, message: String, deleted: Boolean = false, ordering: Long) =
    JournalRow(PersistenceId(persistenceId), SequenceNumber(sequenceNr), deleted, bytes(message), ordering)

  private def storedOf(row: JournalRow): Stored =
    Stored(row.persistenceId.asString, row.sequenceNumber.value, row.deleted, row.message.toVector, row.ordering)

  /** Puts `row` under the key of (`keyId`, `keySequenceNr`) without a condition, as another write did before, with the
    * `write-token` of that write when `token` is given.
    */
  private def seed(keyId: String, keySequenceNr: Long, row: JournalRow, token: Option[Vector[Byte]]): Unit = {
    val item = directStore.rowCodec.encode(row, keyOf(keyId, keySequenceNr), token)
    await(direct.run(Operation.Put(schema.table, item, None))) shouldBe OperationResult.Written(1)
    ()
  }

  private def readKey(persistenceId: String, sequenceNr: Long): Option[Stored] =
    await(direct.run(Operation.Get(schema.table, keyOf(persistenceId, sequenceNr), consistentRead = true))) match {
      case OperationResult.Item(item) =>
        item.map(values =>
          directStore.rowCodec.decode(values) match {
            case Right(decoded) => storedOf(decoded)
            case Left(error)    => fail(s"cannot decode the row of $persistenceId/$sequenceNr: $error")
          }
        )
      case other => fail(s"unexpected result of a GetItem: $other")
    }

  /** The `write-token` of the row under the key, read as the table keeps it; `decode` does not read it. */
  private def readToken(persistenceId: String, sequenceNr: Long): Option[Vector[Byte]] =
    await(direct.run(Operation.Get(schema.table, keyOf(persistenceId, sequenceNr), consistentRead = true))) match {
      case OperationResult.Item(item) =>
        item.flatMap(_.get(schema.writeToken)).map {
          case DdbValue.Bin(bytes) => bytes
          case other               => fail(s"the write-token of $persistenceId/$sequenceNr is not binary: $other")
        }
      case other => fail(s"unexpected result of a GetItem: $other")
    }

  /** A token of another write, made as the store makes the token of a write: 16 bytes of a random UUID. */
  private def tokenOfAnotherWrite(): Vector[Byte] = {
    val uuid   = UUID.randomUUID()
    val buffer = ByteBuffer.allocate(16)
    buffer.putLong(uuid.getMostSignificantBits)
    buffer.putLong(uuid.getLeastSignificantBits)
    buffer.array().toVector
  }

  private def write(store: JournalRowStore, rows: Seq[JournalRow]): Try[Long] =
    Try(Await.result(store.write(rows).runWith(Sink.last), timeout))

  /** Empties the journal table. With the default keys every `rejected-pbt-N` id has the sort key `pbt-<sequence
    * number>` and one of the 1,024 partition keys, so a row that an earlier case of a property seeded or wrote can sit
    * under a key that a later case expects empty, and the later write is refused by it as by a row of another id.
    */
  private def clearJournal(): Unit = {
    val table    = schema.table.value
    val keyNames = Seq(schema.partitionKey.value, schema.sortKey.value)
    val keys     = Vector.newBuilder[java.util.Map[String, AttributeValue]]
    v2Client.scanPaginator(ScanRequest.builder().tableName(table).consistentRead(true).build()).items().forEach {
      item =>
        val key = new java.util.HashMap[String, AttributeValue]()
        keyNames.foreach(name => key.put(name, item.get(name)))
        keys += key
    }
    keys.result().foreach(key => v2Client.deleteItem(DeleteItemRequest.builder().tableName(table).key(key).build()))
  }

  private def play(
      writeCase: WriteCase,
      unreadable: Set[Long] = Set.empty,
      softDeletes: Set[Long] = Set.empty,
      loseDeletes: Boolean = false,
      writeBackoffEnabled: Boolean = true
  ): Played = {
    clearJournal()
    val pid       = uniqueId("pbt")
    val ordering  = System.currentTimeMillis()
    val sequences = writeCase.sequenceNrs
    val written = sequences.map { seq =>
      seq -> row(pid, seq, s"this-write-$pid-$seq", deleted = softDeletes(seq), ordering = ordering)
    }.toMap
    val otherIdOf = sequences.map(seq => seq -> s"$pid-other-$seq").toMap
    val seededRows = writeCase.rows.zip(sequences).flatMap { case (rowCase, seq) =>
      rowCase.state match {
        case KeyState.Empty =>
          None
        case KeyState.OtherId(deleted) =>
          Some(seq -> row(otherIdOf(seq), seq, s"other-id-$seq", deleted, ordering - 1))
        case KeyState.OtherWrite(deleted, false) =>
          Some(seq -> row(pid, seq, s"other-write-$pid-$seq", deleted, ordering - 1))
        case KeyState.OtherWrite(deleted, true) =>
          Some(seq -> written(seq).copy(deleted = deleted, ordering = ordering - 1))
        case KeyState.SameBytesAndOrdering(_) =>
          Some(seq -> written(seq).copy())
      }
    }
    val seededTokens = writeCase.rows
      .zip(sequences).collect { case (RowCase(KeyState.SameBytesAndOrdering(true), _), seq) =>
        seq -> tokenOfAnotherWrite()
      }.toMap
    seededRows.foreach { case (seq, seeded) => seed(pid, seq, seeded, seededTokens.get(seq)) }

    def eventsWith(fault: PutFault): Set[(String, Long)] =
      writeCase.rows.zip(sequences).collect { case (rowCase, seq) if rowCase.fault == fault => pid -> seq }.toSet
    val adapter = new LosingResponses(
      eventsWith(PutFault.LoseFirst),
      unreadable.map(seq => keyOf(pid, seq)),
      eventsWith(PutFault.SdkRetry),
      loseDeletes,
      eventsWith(PutFault.LoseEvery)
    )
    val result = write(storeOver(adapter, writeBackoff.copy(enabled = writeBackoffEnabled)), sequences.map(written))
    Played(
      persistenceId = pid,
      otherIdOf = otherIdOf,
      seeded = seededRows.map { case (seq, seeded) => seq -> storedOf(seeded) }.toMap,
      written = written.map { case (seq, w) => seq -> storedOf(w) },
      result = result,
      lostResponses = adapter.lostResponses.map(_._2),
      after = sequences.map(seq => seq -> readKey(pid, seq)).toMap,
      seededTokens = seededTokens,
      tokensAfter = sequences.map(seq => seq -> readToken(pid, seq)).toMap,
      retriedBySdk = adapter.retriedBySdk.map(_._2),
      lostDeleteResponses = adapter.lostDeleteResponses.size,
      lostDeleteKeys = adapter.lostDeleteResponses,
      deleteAttempts = adapter.deleteAttempts,
      lostExceptions = adapter.lostExceptions,
      deleteOutcomes = adapter.deleteOutcomes
    )
  }

  private def isOtherId(state: KeyState): Boolean = state.isInstanceOf[KeyState.OtherId]

  /** An event of the same persistence id and sequence number from another write. Under W-T a row of U* is one too: its
    * `write-token` is not the one of this write.
    */
  private def isOtherWrite(state: KeyState): Boolean =
    state.isInstanceOf[KeyState.OtherWrite] || state.isInstanceOf[KeyState.SameBytesAndOrdering]

  /** The failure that the design gives when rows were refused: `DuplicateJournalEventsException` with the sequence
    * numbers of every event of another write when there is one, otherwise the `KeyConflict` of the row of another id
    * with the lowest sequence number.
    */
  private def expectRejected(writeCase: WriteCase, played: Played): Unit =
    expectRefusal(played, writeCase.at(isOtherWrite).toSet, writeCase.at(isOtherId))

  private def expectRefusal(played: Played, duplicates: Set[Long], conflicts: Seq[Long]): Unit =
    played.result match {
      case Failure(duplicate: DuplicateJournalEventsException) if duplicates.nonEmpty =>
        duplicate.persistenceId shouldBe played.persistenceId
        duplicate.sequenceNrs.distinct.size shouldBe duplicate.sequenceNrs.size
        duplicate.sequenceNrs.toSet shouldBe duplicates
      case Failure(conflict: JournalRowStoreException.KeyConflict) if duplicates.isEmpty && conflicts.nonEmpty =>
        conflict.persistenceId shouldBe played.persistenceId
        conflict.sequenceNr shouldBe conflicts.min
        conflict.conflictingPersistenceId shouldBe Some(played.otherIdOf(conflicts.min))
      case other =>
        fail(
          s"expected DuplicateJournalEventsException at $duplicates, else KeyConflict at ${conflicts.headOption}, " +
          s"got $other"
        )
    }

  /** Every row that another write put there is unchanged: the write replaces no row, of its own id or another, and a
    * row seeded with the `write-token` of another write keeps that token.
    */
  private def expectSeededRowsUnchanged(played: Played, except: Set[Long] = Set.empty): Unit = {
    played.seeded.foreach { case (seq, seeded) =>
      if (!except(seq)) withClue(s"the row seeded under sequence number $seq: ") {
        played.after(seq) shouldBe Some(seeded)
      }
    }
    played.seededTokens.foreach { case (seq, token) =>
      if (!except(seq)) withClue(s"the write-token of the row seeded under sequence number $seq: ") {
        played.tokensAfter(seq) shouldBe Some(token)
      }
    }
  }

  /** The fault was injected: each row whose response the case loses had a request applied and its response lost. */
  private def expectLostAsPlanned(writeCase: WriteCase, played: Played): Unit =
    played.lostResponses shouldBe writeCase.sequenceNrs
      .zip(writeCase.rows)
      .collect { case (seq, rowCase) if rowCase.loseFirstResponse => seq }
      .toSet

  private def expectNoRowOfAFailedWrite(writeCase: WriteCase, played: Played): Unit =
    writeCase.at(_ == KeyState.Empty).foreach { seq =>
      withClue(s"the key of sequence number $seq, empty before the failed write: ") {
        played.after(seq) shouldBe None
      }
    }

  /** The result and the table of a write case without a row of U* (`SameBytesAndOrdering`). */
  private def expectClassified(writeCase: WriteCase, played: Played): Unit = {
    expectLostAsPlanned(writeCase, played)
    expectSeededRowsUnchanged(played)
    if (writeCase.at(state => isOtherId(state) || isOtherWrite(state)).isEmpty) {
      played.result shouldBe Success(writeCase.rows.size.toLong)
      writeCase.sequenceNrs.foreach(seq => played.after(seq) shouldBe Some(played.written(seq)))
    } else {
      expectRejected(writeCase, played)
      expectNoRowOfAFailedWrite(writeCase, played)
    }
  }

  private def emptyKey: RowCase   = RowCase(KeyState.Empty, PutFault.NoFault)
  private def retriedKey: RowCase = RowCase(KeyState.Empty, PutFault.LoseFirst)
  private def otherIdKey: RowCase = RowCase(KeyState.OtherId(deleted = false), PutFault.NoFault)
  private def otherWriteKey: RowCase =
    RowCase(KeyState.OtherWrite(deleted = false, sameBytes = false), PutFault.NoFault)
  private def softDeletedOtherWrite: RowCase =
    RowCase(KeyState.OtherWrite(deleted = true, sameBytes = false), PutFault.NoFault)
  private def sameBytesOtherWrite: RowCase =
    RowCase(KeyState.OtherWrite(deleted = false, sameBytes = true), PutFault.NoFault)

  private def scenario(rows: RowCase*): WriteCase = WriteCase(firstSequenceNr = 1L, rows.toVector)

  private def failureOf(played: Played): Throwable =
    played.result match {
      case Failure(cause) => cause
      case Success(count) => fail(s"expected the write to fail, but it wrote $count rows")
    }

  "a new event whose key holds a row of another persistence id" should {

    "fail with KeyConflict and keep the other id's row" in {
      val writeCase = scenario(otherIdKey)
      val played    = play(writeCase)
      expectClassified(writeCase, played)
      failureOf(played) shouldBe a[JournalRowStoreException.KeyConflict]
    }
  }

  "a new event whose PutItem was applied but whose response was lost" should {

    "count as written when the write backoff sends it again" in {
      val writeCase = scenario(retriedKey)
      val played    = play(writeCase)
      expectClassified(writeCase, played)
      played.result shouldBe Success(1L)
    }

    "count as written in a persistAll whose other rows go to empty keys" in {
      val writeCase = scenario(emptyKey, retriedKey, emptyKey, retriedKey)
      expectClassified(writeCase, play(writeCase))
    }

    /** The SDK retries a request whose response was lost whatever `write-backoff` says, and the retry of a PutItem that
      * DynamoDB applied is refused by the row that it put there. The plugin sees only that refusal, and must count the
      * row as written (F_resend, P10a). main passes this test: its condition lets the retry rewrite the row.
      *
      * Quint: `lostResponseRetryNewOnTest` (and `lostResponseRetryOldTest`), invariants `noLossAcked` and
      * `rejectOnlyOnTaken`.
      */
    "count as written when the SDK sends it again and sees the refusal of the retry" in {
      val writeCase = scenario(emptyKey, RowCase(KeyState.Empty, PutFault.SdkRetry))
      val played    = play(writeCase)
      played.retriedBySdk shouldBe Set(2L)
      expectClassified(writeCase, played)
      played.result shouldBe Success(2L)
    }
  }

  "a new event whose key holds the event of the same persistence id and sequence number from another write" should {

    "fail with DuplicateJournalEventsException and keep that event" in {
      val writeCase = scenario(otherWriteKey)
      val played    = play(writeCase)
      expectClassified(writeCase, played)
      failureOf(played) shouldBe a[DuplicateJournalEventsException]
    }

    "fail with DuplicateJournalEventsException and keep the event when it is soft deleted" in {
      val writeCase = scenario(softDeletedOtherWrite)
      val played    = play(writeCase)
      expectClassified(writeCase, played)
      played.after(1L).map(_.deleted) shouldBe Some(true)
    }

    "fail with DuplicateJournalEventsException when the event has the same bytes in another millisecond" in {
      val writeCase = scenario(sameBytesOtherWrite)
      val played    = play(writeCase)
      expectClassified(writeCase, played)
      failureOf(played) shouldBe a[DuplicateJournalEventsException]
    }

    "fail and leave none of the new rows of a persistAll whose later event repeats a stored one" in {
      val writeCase = scenario(emptyKey, emptyKey, otherWriteKey)
      expectClassified(writeCase, play(writeCase))
    }

    "fail and leave none of the new rows of a persistAll longer than batch-write-item-limit" in {
      val writeCase = scenario((Vector.fill(26)(emptyKey) :+ otherWriteKey) ++ Vector.fill(3)(emptyKey): _*)
      expectClassified(writeCase, play(writeCase))
    }
  }

  "a write whose rejected rows fall into different classes" should {

    "fail with DuplicateJournalEventsException and undo the retried row when both meet in one call" in {
      val writeCase = scenario(retriedKey, otherWriteKey, emptyKey)
      val played    = play(writeCase)
      expectClassified(writeCase, played)
      failureOf(played) shouldBe a[DuplicateJournalEventsException]
      played.after(1L) shouldBe None
    }

    "fail with DuplicateJournalEventsException and keep both rows when a row of another id comes first" in {
      val writeCase = scenario(otherIdKey, otherWriteKey, emptyKey)
      val played    = play(writeCase)
      expectClassified(writeCase, played)
      failureOf(played) shouldBe a[DuplicateJournalEventsException]
    }

    "fail with the KeyConflict of the lowest sequence number when several rows of other ids refuse it" in {
      val writeCase = scenario(emptyKey, otherIdKey, emptyKey, otherIdKey)
      val played    = play(writeCase)
      expectClassified(writeCase, played)
      failureOf(played).asInstanceOf[JournalRowStoreException.KeyConflict].sequenceNr shouldBe 2L
    }

    "fail with KeyConflict and undo the retried row when a retried row and a row of another id meet in one call" in {
      val writeCase = scenario(retriedKey, otherIdKey)
      val played    = play(writeCase)
      expectClassified(writeCase, played)
      failureOf(played) shouldBe a[JournalRowStoreException.KeyConflict]
    }

    "fail and keep the event of another write when its rejection loses the response and is sent again" in {
      val writeCase = scenario(emptyKey, otherWriteKey.copy(fault = PutFault.LoseFirst))
      val played    = play(writeCase)
      expectClassified(writeCase, played)
      failureOf(played) shouldBe a[DuplicateJournalEventsException]
    }
  }

  /** The design attaches the failed GetItem to the `KeyConflict` with `addSuppressed`: `KeyConflict` passes a null
    * cause to `RuntimeException`, so `initCause` would throw, and a constructor with a cause would widen the public
    * API.
    */
  private def suppressed(failure: Throwable): Vector[Throwable] = failure.getSuppressed.toVector

  "a rejected row whose key cannot be read again" should {

    "fail with KeyConflict without the other id, with the failed read suppressed, and keep the stored row" in {
      val writeCase = scenario(otherWriteKey)
      val played    = play(writeCase, unreadable = Set(1L))
      expectSeededRowsUnchanged(played)
      failureOf(played) match {
        case conflict: JournalRowStoreException.KeyConflict =>
          conflict.persistenceId shouldBe played.persistenceId
          conflict.sequenceNr shouldBe 1L
          conflict.conflictingPersistenceId shouldBe None
          suppressed(conflict).exists(_.isInstanceOf[ReadFailed]) shouldBe true
        case other => fail(s"expected KeyConflict, got $other")
      }
    }

    /** The response to the first PutItem is lost, the resend is refused by the row that it put there, and the read of
      * the key fails, so the row is `Unread` though the key holds it. The second row is written. The write fails with
      * the `KeyConflict` of 1 and undoes both rows: an `Unread` row is undone with the condition on its `write-token`.
      * main lets the resend rewrite the row and succeeds; a fix that does not undo `Unread` rows leaves row 1.
      *
      * Quint: `lostResponseUnreadNewOnTest` (and `lostResponseUnreadNoUnreadUndoTest`), invariant
      * `noLeftoverAfterFailedCall`; witness `wUnreadUndone`.
      */
    "undo its own row too when the resend after a lost response is refused and the read fails" in {
      val writeCase = scenario(retriedKey, emptyKey)
      val played    = play(writeCase, unreadable = Set(1L))
      expectLostAsPlanned(writeCase, played)
      failureOf(played) match {
        case conflict: JournalRowStoreException.KeyConflict =>
          conflict.sequenceNr shouldBe 1L
          conflict.conflictingPersistenceId shouldBe None
          suppressed(conflict).exists(_.isInstanceOf[ReadFailed]) shouldBe true
        case other => fail(s"expected KeyConflict, got $other")
      }
      played.after(1L) shouldBe None
      played.after(2L) shouldBe None
    }

    "fail with DuplicateJournalEventsException when another row of the call is an event of another write" in {
      val writeCase = scenario(otherIdKey, otherWriteKey)
      val played    = play(writeCase, unreadable = Set(1L))
      expectSeededRowsUnchanged(played)
      failureOf(played) match {
        case duplicate: DuplicateJournalEventsException => duplicate.sequenceNrs shouldBe Seq(2L)
        case other                                      => fail(s"expected DuplicateJournalEventsException, got $other")
      }
    }
  }

  "a new event whose key holds a row of another write with its bytes and its ordering (U*)" should {

    /** W-T: the row has the message bytes and the `ordering` of this write, as a `PersistentRepr` serializer without
      * the writerUuid and the same millisecond give, but not its `write-token`. The write fails and keeps it. Under W-S
      * both writes would report the event as written. main rewrites it and succeeds. The review of #1055 (the third
      * review) asks for a row that carries a valid `write-token` of the other write too: a write that took any token as
      * its own would count that row as written. The row keeps the token it had, and an old row without a token stays
      * without one.
      *
      * Quint: `markBlindTest` (the version `MarkBlind`), invariant `noDoubleAck`.
      */
    for ((anotherToken, carrying) <- Seq(true -> "the token of the other write", false -> "no token, as an old row")) {
      s"fail with DuplicateJournalEventsException and keep the row, which carries $carrying" in {
        val writeCase = scenario(RowCase(KeyState.SameBytesAndOrdering(anotherToken), PutFault.NoFault))
        val played    = play(writeCase)
        expectClassified(writeCase, played)
        failureOf(played) shouldBe a[DuplicateJournalEventsException]
        played.tokensAfter(1L) shouldBe played.seededTokens.get(1L)
      }

      /** W-T: another row of the call is refused by a row of another id, so the write fails and undoes what it put. The
        * row of U* was not put by this write, and stays. Under W-S the undo would delete it; main rewrites it and then
        * deletes it in the undo of the `KeyConflict`, because its message bytes match.
        *
        * Quint: `markBlindUndoTest` (the version `MarkBlind`), invariant `noLossAcked`.
        */
      s"keep the row, which carries $carrying, when another row of the call fails the write" in {
        val writeCase =
          scenario(RowCase(KeyState.SameBytesAndOrdering(anotherToken), PutFault.NoFault), otherIdKey)
        val played = play(writeCase)
        expectClassified(writeCase, played)
        failureOf(played) shouldBe a[DuplicateJournalEventsException]
        played.tokensAfter(1L) shouldBe played.seededTokens.get(1L)
      }
    }
  }

  "a soft delete, which rewrites an event of the same id with deleted = true," should {

    "rewrite the event, as before" in {
      val writeCase = scenario(sameBytesOtherWrite)
      val played    = play(writeCase, softDeletes = Set(1L))
      played.result shouldBe Success(1L)
      played.after(1L) shouldBe Some(played.written(1L))
    }

    "be neither classified nor undone when a new event of the same call is refused" in {
      val writeCase = scenario(sameBytesOtherWrite, otherWriteKey)
      val played    = play(writeCase, softDeletes = Set(1L))
      failureOf(played) match {
        case duplicate: DuplicateJournalEventsException => duplicate.sequenceNrs shouldBe Seq(2L)
        case other                                      => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      played.after(1L) shouldBe Some(played.written(1L))
      played.after(2L) shouldBe Some(played.seeded(2L))
    }
  }

  private val keyStates: Gen[KeyState] = Gen.frequency(
    6 -> Gen.const(KeyState.Empty),
    1 -> Gen.oneOf(true, false).map(KeyState.OtherId(_)),
    2 -> (for {
      deleted <- Gen.oneOf(true, false)
      sameBytes <- Gen.oneOf(true, false)
    } yield KeyState.OtherWrite(deleted, sameBytes))
  )

  private val loseFirstOrNot: Gen[PutFault] = Gen.frequency(3 -> PutFault.NoFault, 1 -> PutFault.LoseFirst)

  private def rowCases(states: Gen[KeyState], faults: Gen[PutFault]): Gen[RowCase] =
    for {
      state <- states
      fault <- faults
    } yield RowCase(state, fault)

  private def writeCases(states: Gen[KeyState], faults: Gen[PutFault] = loseFirstOrNot): Gen[WriteCase] =
    for {
      first <- Gen.choose(1L, 1000L)
      size <- Gen.frequency(4 -> Gen.choose(1, 4), 2 -> Gen.choose(5, 24), 1 -> Gen.choose(25, 30))
      allFree <- Gen.frequency(1 -> true, 3 -> false)
      rows <- Gen.listOfN(size, rowCases(if (allFree) Gen.const(KeyState.Empty) else states, faults))
    } yield WriteCase(first, rows.toVector)

  "the classification of rejected rows" should {

    "give the result and the table of the design for any mix of keys and lost responses" in {
      forAll(writeCases(keyStates), minSuccessful(60)) { writeCase =>
        val played = play(writeCase)
        withClue(s"$writeCase -> ${played.result}: ") {
          expectClassified(writeCase, played)
        }
      }
    }

    /** P10a (I4) of the #1026 design, the set of writes whose every resend returns: a lost response is sent again by
      * the write backoff (`LoseFirst`) or by the SDK (`SdkRetry`), and the first DeleteItem of an undo may lose its
      * response too, which the write backoff sends again. The result and the table are those of the same write without
      * the lost responses. The other set, P10b, where a resend does not return, is checked by the property of P10b.
      *
      * Quint: `lostResponseRetryNewOnTest`, invariants `noOverwrite`, `noLossAcked`, `rejectOnlyOnTaken`, and
      * `noLeftoverAfterFailedCall`; witness `wSucceededAfterResend`. main fails it where a key holds an event of
      * another write, which it replaces.
      */
    "give the result and the table of the write without the lost responses when every resend returns (P10a)" in {
      val faults = Gen.frequency(4 -> PutFault.NoFault, 2 -> PutFault.LoseFirst, 2 -> PutFault.SdkRetry)
      forAll(writeCases(keyStates, faults), Gen.oneOf(true, false), minSuccessful(60)) { (writeCase, loseDeletes) =>
        val played = play(writeCase, loseDeletes = loseDeletes)
        withClue(s"$writeCase, lose deletes $loseDeletes -> ${played.result}: ") {
          expectClassified(writeCase, played)
          played.retriedBySdk shouldBe writeCase.sequenceNrs
            .zip(writeCase.rows)
            .collect { case (seq, rowCase) if rowCase.fault == PutFault.SdkRetry => seq }
            .toSet
          if (loseDeletes && played.result.isFailure && writeCase.at(_ == KeyState.Empty).nonEmpty) {
            withClue("the undo lost the response to a DeleteItem: ") {
              played.lostDeleteResponses should be > 0
            }
          }
          played.lostDeleteKeys.foreach { key =>
            withClue(s"the DeleteItem of $key lost its response, and the write backoff sent it again: ") {
              played.deleteAttempts.getOrElse(key, 0) should be >= 2
            }
          }
        }
      }
    }

    /** U* under W-T (the owner's choice): a row of another write with the message bytes and the `ordering` of this
      * write is still an event of another write, because its `write-token` differs. Every key state, U* among them, and
      * every lost response give the result and the table of `expectClassified`; W-S would count a row of U* as written
      * and undo it (the version `MarkBlind` of the Quint model), so this property fails under W-S.
      *
      * Quint: `markBlindTest` and `markBlindUndoTest` (the version `MarkBlind`), invariants `noDoubleAck` and
      * `noLossAcked`. main fails it where it replaces a row.
      */
    "refuse a row of U* as an event of another write, as W-T tells it by its write-token" in {
      val withUStar = Gen.frequency(5 -> keyStates, 2 -> Gen.oneOf(true, false).map(KeyState.SameBytesAndOrdering(_)))
      forAll(writeCases(withUStar), minSuccessful(40)) { writeCase =>
        val played = play(writeCase)
        withClue(s"$writeCase -> ${played.result}: ") {
          expectClassified(writeCase, played)
        }
      }
    }

    /** P10 of the #1026 design, without exclusions: any PutItem may lose its response once (`LoseFirst`), be sent twice
      * by the SDK (`SdkRetry`), or lose the response to every resend (`LoseEvery`); the first DeleteItem of an undo may
      * lose its response; `write-backoff` is on or off. The inputs split by name:
      *
      *   - P10a, every resend returns: the result and the table of `expectClassified`, as without the lost responses;
      *   - P10b, some resend does not return (`LoseEvery`, or `LoseFirst` without `write-backoff`): that row is
      *     `Failed`, so the write fails and leaves the table as before it, though the PutItem was applied; the failure
      *     is the `DuplicateJournalEventsException` or `KeyConflict` of the rows refused with an answer, else the lost
      *     response of the lowest such row.
      *
      * Quint: `landedButFailedNewOnTest` (a response lost for good) and `lostResponseRetryNewOnTest`, invariants
      * `noLeftoverAfterFailedCall`, `noOverwrite`, and `noLossAcked`. main fails it in P10b, where it leaves the rows
      * of the failed write, and where it replaces a row.
      */
    "give the result of P10a when every resend returns, and fail with the table as before in P10b" in {
      val faults = Gen.frequency(
        3 -> PutFault.NoFault,
        2 -> PutFault.LoseFirst,
        1 -> PutFault.SdkRetry,
        2 -> PutFault.LoseEvery
      )
      forAll(writeCases(keyStates, faults), Gen.oneOf(true, false), Gen.oneOf(true, false), minSuccessful(60)) {
        (writeCase, writeBackoffEnabled, loseDeletes) =>
          val played  = play(writeCase, loseDeletes = loseDeletes, writeBackoffEnabled = writeBackoffEnabled)
          val faultOf = writeCase.sequenceNrs.zip(writeCase.rows).toMap
          val unanswered = writeCase.sequenceNrs.filter { seq =>
            val fault = faultOf(seq).fault
            fault == PutFault.LoseEvery || (fault == PutFault.LoseFirst && !writeBackoffEnabled)
          }
          withClue(s"$writeCase, write-backoff $writeBackoffEnabled, lose deletes $loseDeletes -> ${played.result}: ") {
            if (unanswered.isEmpty) {
              expectClassified(writeCase, played)
            } else {
              expectSeededRowsUnchanged(played)
              expectNoRowOfAFailedWrite(writeCase, played)
              val answered   = writeCase.sequenceNrs.filterNot(unanswered.contains)
              val duplicates = answered.filter(seq => isOtherWrite(faultOf(seq).state))
              val conflicts  = answered.filter(seq => isOtherId(faultOf(seq).state))
              if (duplicates.nonEmpty || conflicts.nonEmpty) expectRefusal(played, duplicates.toSet, conflicts)
              else {
                // #1059: a single unanswered row whose undo succeeds reports the lost `ResponseLost` itself; more than
                // one unanswered row, or an undo whose delete ultimately fails, wraps the lowest lost response so the
                // reused exception instances are never mutated. The wrapper's cause is the same instance as the lowest
                // lost response, and its suppressed causes are the other lost responses and the failed undo deletes.
                val undoFailed    = played.deleteOutcomes.values.exists(_.isLost)
                val expectWrapped = unanswered.size > 1 || undoFailed
                played.result match {
                  case Failure(lost: ResponseLost) =>
                    expectWrapped shouldBe false
                    lost.sequenceNr shouldBe Some(unanswered.min)
                    lost.getSuppressed shouldBe empty
                    lost should be theSameInstanceAs played.lostExceptions(unanswered.min)
                  case Failure(wrapped) if wrapped.getCause.isInstanceOf[ResponseLost] =>
                    expectWrapped shouldBe true
                    val cause = wrapped.getCause.asInstanceOf[ResponseLost]
                    cause.sequenceNr shouldBe Some(unanswered.min)
                    cause.getSuppressed shouldBe empty
                    cause should be theSameInstanceAs played.lostExceptions(unanswered.min)
                    val others = suppressed(wrapped)
                    others should not be empty
                    others.forall(_ ne cause) shouldBe true
                    others.distinct.size shouldBe others.size
                    // A DeleteItem whose response was lost in the end is the undo failure the store suppressed, and it
                    // is the same instance the adapter surfaced.
                    val failedUndo = played.deleteOutcomes.collect { case (_, DeleteOutcome.Lost(exc)) => exc }
                    failedUndo.foreach(exc => others.exists(_ eq exc) shouldBe true)
                  case other => fail(s"expected the lost response of ${unanswered.min}, got $other")
                }
              }
            }
          }
      }
    }

    /** A deterministic check of the #1059 wrapping: the lost `ResponseLost` is reported as itself when the undo
      * succeeds and no other row lost its response, and is wrapped (reference-identical as the cause) otherwise. Each
      * of these fails when the store wraps a single lost response with a successful undo, or returns the lost response
      * directly when another row lost its response or the undo delete failed. The single-row cases also tell apart the
      * undo of a DeleteItem that succeeds on the first try, one whose first response is lost and retried, and one that
      * fails in the end, by the number of DeleteItems and the final outcome the adapter recorded.
      */
    "report the lost response itself, reference-identical, when the undo delete succeeds on the first try" in {
      val writeCase = scenario(RowCase(KeyState.Empty, PutFault.LoseEvery))
      val played    = play(writeCase, loseDeletes = false, writeBackoffEnabled = true)
      val key       = keyOf(played.persistenceId, 1L)
      played.deleteAttempts(key) shouldBe 1
      played.deleteOutcomes(key) shouldBe DeleteOutcome.Returned
      played.result match {
        case Failure(lost: ResponseLost) =>
          lost.sequenceNr shouldBe Some(1L)
          lost.getSuppressed shouldBe empty
          lost should be theSameInstanceAs played.lostExceptions(1L)
        case other => fail(s"expected the direct lost response of 1, got $other")
      }
    }

    "report the lost response itself when the undo delete loses its first response and the retry succeeds" in {
      val writeCase = scenario(RowCase(KeyState.Empty, PutFault.LoseEvery))
      val played    = play(writeCase, loseDeletes = true, writeBackoffEnabled = true)
      val key       = keyOf(played.persistenceId, 1L)
      played.deleteAttempts(key) shouldBe 2
      played.deleteOutcomes(key) shouldBe DeleteOutcome.Returned
      played.result match {
        case Failure(lost: ResponseLost) =>
          lost.sequenceNr shouldBe Some(1L)
          lost.getSuppressed shouldBe empty
          lost should be theSameInstanceAs played.lostExceptions(1L)
        case other => fail(s"expected the direct lost response of 1, got $other")
      }
    }

    "wrap the lowest lost response, reference-identical as the cause, for more than one unanswered row" in {
      val writeCase = scenario(
        RowCase(KeyState.Empty, PutFault.LoseEvery),
        RowCase(KeyState.Empty, PutFault.LoseEvery)
      )
      val played = play(writeCase, loseDeletes = false, writeBackoffEnabled = true)
      played.result match {
        case Failure(wrapped) if wrapped.getCause.isInstanceOf[ResponseLost] =>
          val cause = wrapped.getCause.asInstanceOf[ResponseLost]
          cause.sequenceNr shouldBe Some(1L)
          cause.getSuppressed shouldBe empty
          cause should be theSameInstanceAs played.lostExceptions(1L)
          suppressed(wrapped) should have size 1
          suppressed(wrapped).head should be theSameInstanceAs played.lostExceptions(2L)
        case other => fail(s"expected the wrapped lost response of 1, got $other")
      }
    }

    "wrap the lowest lost response with the failed undo delete when the undo of one unanswered row fails" in {
      val writeCase = scenario(RowCase(KeyState.Empty, PutFault.LoseEvery))
      val played    = play(writeCase, loseDeletes = true, writeBackoffEnabled = false)
      val key       = keyOf(played.persistenceId, 1L)
      played.deleteAttempts(key) shouldBe 1
      played.deleteOutcomes(key) shouldBe a[DeleteOutcome.Lost]
      val deleteExc = played.deleteOutcomes(key).asInstanceOf[DeleteOutcome.Lost].exc
      played.result match {
        case Failure(wrapped) if wrapped.getCause.isInstanceOf[ResponseLost] =>
          val cause = wrapped.getCause.asInstanceOf[ResponseLost]
          cause.sequenceNr shouldBe Some(1L)
          cause.getSuppressed shouldBe empty
          cause should be theSameInstanceAs played.lostExceptions(1L)
          // the failed undo delete is a lost response without a sequence number, and the same instance the adapter
          // surfaced
          suppressed(wrapped) should have size 1
          val deleteLost = suppressed(wrapped).head.asInstanceOf[ResponseLost]
          deleteLost.sequenceNr shouldBe None
          deleteLost should be theSameInstanceAs deleteExc
        case other => fail(s"expected the wrapped lost response of 1 with a failed undo, got $other")
      }
    }
  }
}
