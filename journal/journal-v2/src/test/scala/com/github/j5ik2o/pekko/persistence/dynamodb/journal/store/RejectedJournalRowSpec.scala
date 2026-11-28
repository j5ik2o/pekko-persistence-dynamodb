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

import java.net.URI
import java.nio.charset.StandardCharsets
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
      * write, written by another write before it: the set U* of the #1026 design. W-S takes it for this write and W-T
      * for another, so only the properties that hold under both are checked for it.
      */
    case object SameBytesAndOrdering extends KeyState
  }

  /** One row of the write: what its key holds, and whether the response to the first PutItem is lost. A lost response
    * means DynamoDB applied the request but the plugin sees a failure, and the write backoff sends the same request
    * again.
    */
  final case class RowCase(state: KeyState, loseFirstResponse: Boolean)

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
      after: Map[Long, Option[Stored]]
  )

  final class ResponseLost(detail: String) extends RuntimeException(s"the response was lost: $detail")

  final class ReadFailed(detail: String) extends RuntimeException(s"the read failed: $detail")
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
    * number) with a failure after DynamoDB applied it. The PutItem may be sent as a one-item transaction too. Every
    * GetItem of a key in `unreadable` fails without reaching DynamoDB.
    */
  private final class LosingResponses(lose: Set[(String, Long)], unreadable: Set[RowKey] = Set.empty)
      extends DdbClientAdapter {
    private val lost = ConcurrentHashMap.newKeySet[(String, Long)]()

    def lostResponses: Set[(String, Long)] = {
      val builder = Set.newBuilder[(String, Long)]
      lost.forEach(entry => builder += entry)
      builder.result()
    }

    override val capabilities: CapabilityProfile = direct.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = {
      val target = putItemOf(operation).flatMap(eventOf).filter(lose.contains)
      operation match {
        case Operation.Get(_, key, _) if unreadable(key) =>
          Source.failed(new ReadFailed(key.toString))
        case _ => runPut(operation, target)
      }
    }

    private def runPut(operation: Operation, target: Option[(String, Long)]): Source[OperationResult, NotUsed] = {
      target match {
        case Some(event) if lost.add(event) =>
          direct.run(operation).flatMapConcat(result => Source.failed(new ResponseLost(s"$event $result")))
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

  private def storeOver(adapter: DdbClientAdapter): JournalRowStore =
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

  /** Puts `row` under the key of (`keyId`, `keySequenceNr`) without a condition, as another write did before. */
  private def seed(keyId: String, keySequenceNr: Long, row: JournalRow): Unit = {
    val item = directStore.rowCodec.encode(row, keyOf(keyId, keySequenceNr))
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

  private def write(store: JournalRowStore, rows: Seq[JournalRow]): Try[Long] =
    Try(Await.result(store.write(rows).runWith(Sink.last), timeout))

  private def play(
      writeCase: WriteCase,
      unreadable: Set[Long] = Set.empty,
      softDeletes: Set[Long] = Set.empty
  ): Played = {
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
        case KeyState.SameBytesAndOrdering =>
          Some(seq -> written(seq).copy())
      }
    }
    seededRows.foreach { case (seq, seeded) => seed(pid, seq, seeded) }

    val lose =
      writeCase.rows.zip(sequences).collect { case (rowCase, seq) if rowCase.loseFirstResponse => pid -> seq }.toSet
    val adapter = new LosingResponses(lose, unreadable.map(seq => keyOf(pid, seq)))
    val result  = write(storeOver(adapter), sequences.map(written))
    Played(
      persistenceId = pid,
      otherIdOf = otherIdOf,
      seeded = seededRows.map { case (seq, seeded) => seq -> storedOf(seeded) }.toMap,
      written = written.map { case (seq, w) => seq -> storedOf(w) },
      result = result,
      lostResponses = adapter.lostResponses.map(_._2),
      after = sequences.map(seq => seq -> readKey(pid, seq)).toMap
    )
  }

  private def isOtherId(state: KeyState): Boolean    = state.isInstanceOf[KeyState.OtherId]
  private def isOtherWrite(state: KeyState): Boolean = state.isInstanceOf[KeyState.OtherWrite]

  /** The failure that the design gives when rows were refused: `DuplicateJournalEventsException` with the sequence
    * numbers of every event of another write when there is one, otherwise the `KeyConflict` of the row of another id
    * with the lowest sequence number. `mayBeDuplicate` names the rows of U*, which only W-T counts as another write.
    */
  private def expectRejected(writeCase: WriteCase, played: Played, mayBeDuplicate: Set[Long] = Set.empty): Unit = {
    val conflicts  = writeCase.at(isOtherId)
    val duplicates = writeCase.at(isOtherWrite).toSet
    played.result match {
      case Failure(duplicate: DuplicateJournalEventsException) if duplicates.nonEmpty || mayBeDuplicate.nonEmpty =>
        duplicate.persistenceId shouldBe played.persistenceId
        duplicate.sequenceNrs.distinct.size shouldBe duplicate.sequenceNrs.size
        duplicates.subsetOf(duplicate.sequenceNrs.toSet) shouldBe true
        duplicate.sequenceNrs.toSet.subsetOf(duplicates ++ mayBeDuplicate) shouldBe true
      case Failure(conflict: JournalRowStoreException.KeyConflict) if duplicates.isEmpty && conflicts.nonEmpty =>
        conflict.persistenceId shouldBe played.persistenceId
        conflict.sequenceNr shouldBe conflicts.min
        conflict.conflictingPersistenceId shouldBe Some(played.otherIdOf(conflicts.min))
      case other =>
        fail(
          s"expected DuplicateJournalEventsException at $duplicates (or of $mayBeDuplicate), else KeyConflict at " +
          s"${conflicts.headOption}, got $other"
        )
    }
  }

  /** Every row that another write put there is unchanged: the write replaces no row, of its own id or another. */
  private def expectSeededRowsUnchanged(played: Played, except: Set[Long] = Set.empty): Unit =
    played.seeded.foreach { case (seq, seeded) =>
      if (!except(seq)) withClue(s"the row seeded under sequence number $seq: ") {
        played.after(seq) shouldBe Some(seeded)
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

  private def emptyKey: RowCase   = RowCase(KeyState.Empty, loseFirstResponse = false)
  private def retriedKey: RowCase = RowCase(KeyState.Empty, loseFirstResponse = true)
  private def otherIdKey: RowCase = RowCase(KeyState.OtherId(deleted = false), loseFirstResponse = false)
  private def otherWriteKey: RowCase =
    RowCase(KeyState.OtherWrite(deleted = false, sameBytes = false), loseFirstResponse = false)
  private def softDeletedOtherWrite: RowCase =
    RowCase(KeyState.OtherWrite(deleted = true, sameBytes = false), loseFirstResponse = false)
  private def sameBytesOtherWrite: RowCase =
    RowCase(KeyState.OtherWrite(deleted = false, sameBytes = true), loseFirstResponse = false)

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
      val writeCase = scenario(emptyKey, otherWriteKey.copy(loseFirstResponse = true))
      val played    = play(writeCase)
      expectClassified(writeCase, played)
      failureOf(played) shouldBe a[DuplicateJournalEventsException]
    }
  }

  /** The design attaches the failed GetItem to the `KeyConflict` with `addSuppressed`: `KeyConflict` passes a null
    * cause to `RuntimeException`, so `initCause` would throw, and a constructor with a cause would widen the public API.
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

  private def rowCases(states: Gen[KeyState]): Gen[RowCase] =
    for {
      state <- states
      lose <- Gen.frequency(3 -> false, 1 -> true)
    } yield RowCase(state, lose)

  private def writeCases(states: Gen[KeyState]): Gen[WriteCase] =
    for {
      first <- Gen.choose(1L, 1000L)
      size <- Gen.frequency(4 -> Gen.choose(1, 4), 2 -> Gen.choose(5, 24), 1 -> Gen.choose(25, 30))
      allFree <- Gen.frequency(1 -> true, 3 -> false)
      rows <- Gen.listOfN(size, rowCases(if (allFree) Gen.const(KeyState.Empty) else states))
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

    /** U*: the key holds the event of another write with the message bytes and the `ordering` of this write. W-S takes
      * it for this write: the write counts it as written, and undoes it when the write fails. W-T takes it for another
      * write: the write fails with `DuplicateJournalEventsException` and keeps it. Under both, the write changes no
      * other row, puts nothing else under that key, fails with the failure of the design when another row refuses it,
      * leaves no row in a key that was empty when it fails, and leaves every row of the write when it succeeds.
      */
    "keep what both W-S and W-T keep when a key holds a row of U*" in {
      val withUStar = Gen.frequency(5 -> keyStates, 2 -> Gen.const(KeyState.SameBytesAndOrdering))
      forAll(writeCases(withUStar), minSuccessful(40)) { writeCase =>
        val played = play(writeCase)
        withClue(s"$writeCase -> ${played.result}: ") {
          val uStar = writeCase.at(_ == KeyState.SameBytesAndOrdering).toSet
          expectLostAsPlanned(writeCase, played)
          expectSeededRowsUnchanged(played, except = uStar)
          uStar.foreach { seq =>
            withClue(s"the key of U* at sequence number $seq: ") {
              played.after(seq) should (be(None) or be(Some(played.written(seq))))
            }
          }
          if (writeCase.at(state => isOtherId(state) || isOtherWrite(state)).nonEmpty) {
            expectRejected(writeCase, played, mayBeDuplicate = uStar)
            expectNoRowOfAFailedWrite(writeCase, played)
          } else {
            played.result match {
              case Success(count) =>
                count shouldBe writeCase.rows.size.toLong
                writeCase.sequenceNrs.foreach(seq => played.after(seq) shouldBe Some(played.written(seq)))
              case Failure(_) =>
                expectRejected(writeCase, played, mayBeDuplicate = uStar)
                uStar.foreach(seq => played.after(seq) shouldBe Some(played.written(seq)))
                expectNoRowOfAFailedWrite(writeCase, played)
            }
          }
        }
      }
    }
  }
}
