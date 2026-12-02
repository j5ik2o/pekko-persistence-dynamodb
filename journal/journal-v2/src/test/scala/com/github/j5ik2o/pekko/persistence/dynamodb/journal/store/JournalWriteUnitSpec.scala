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
import org.apache.pekko.pattern.{ after => afterDelay }
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.BackoffConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{
  AttributeMap,
  AttributeName,
  CapabilityProfile,
  ClientVariant,
  DdbClientAdapter,
  DdbValue,
  Operation,
  OperationResult,
  RowKey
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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{ Await, ExecutionContext, Future, Promise }
import scala.concurrent.duration._
import scala.util.{ Failure, Success, Try }

object JournalWriteUnitSpec extends DockerAssignedPort {

  /** A failure that the fake adapter returned for the PutItem of the row `sequenceNr`. */
  sealed abstract class InjectedPutFailure(val sequenceNr: Long, detail: String)
      extends RuntimeException(s"injected for the PutItem of sequence number $sequenceNr: $detail")

  /** The PutItem did not reach DynamoDB, as a `ValidationException` or a throttling that lasts. */
  final class PutNotApplied(sequenceNr: Long) extends InjectedPutFailure(sequenceNr, "not applied")

  /** DynamoDB applied the PutItem, and the plugin sees a failure: the response was lost, and nothing sends it again. */
  final class PutAppliedButFailed(sequenceNr: Long) extends InjectedPutFailure(sequenceNr, "applied, then failed")

  /** The client timed the PutItem out before DynamoDB applied it; the request reaches DynamoDB later (F_late). */
  final class PutTimedOut(sequenceNr: Long) extends InjectedPutFailure(sequenceNr, "timed out on the client")

  /** A failure of a DeleteItem of the undo of the row `sequenceNr` (F_undo). */
  sealed abstract class InjectedUndoFailure(val sequenceNr: Long, detail: String)
      extends RuntimeException(s"injected for the DeleteItem of sequence number $sequenceNr: $detail")

  /** A DeleteItem of the undo that did not reach DynamoDB, returned as a failed `Source`. */
  final class UndoNotApplied(sequenceNr: Long) extends InjectedUndoFailure(sequenceNr, "not applied")

  /** A DeleteItem of the undo that the adapter threw from `run` itself, before it returned a `Source`, as an SDK client
    * can before it returns its future (review of #1055).
    */
  final class UndoThrownByAdapter(sequenceNr: Long) extends InjectedUndoFailure(sequenceNr, "thrown from run")

  /** What the key of one row holds before the write. */
  sealed trait KeyState
  object KeyState {
    case object Empty extends KeyState

    /** The row of another persistence id that shares the key (#1009). */
    case object OtherId extends KeyState

    /** The event of the same persistence id and sequence number from another write, live or soft deleted. */
    final case class OtherWrite(deleted: Boolean) extends KeyState
  }

  /** What happens to the PutItem of one row (the sets F_put and F_late of the #1026 design). */
  sealed trait PutFault
  object PutFault {
    case object NoFault extends PutFault
    case object NotApplied extends PutFault
    case object AppliedFailed extends PutFault
    case object TimedOut extends PutFault
  }

  /** What happens to every DeleteItem of the undo of one row (the set F_undo of the #1026 design). */
  sealed trait UndoFault
  object UndoFault {
    case object NoFault extends UndoFault

    /** The DeleteItem fails without reaching DynamoDB. */
    case object Fails extends UndoFault

    /** The adapter throws from `run` for the DeleteItem, before it returns a `Source`. */
    case object Throws extends UndoFault
  }

  /** One row: what its key holds, what happens to its PutItem, and what happens to every DeleteItem of it (F_undo). */
  final case class RowCase(state: KeyState, put: PutFault, undo: UndoFault)

  /** What a key holds, as the fields that a write must not change. */
  final case class Stored(persistenceId: String, sequenceNr: Long, deleted: Boolean, message: Vector[Byte])
}

/** Issue #1026, the second unit of the design: one call writes all its rows in one `writeRows`, waits for the result of
  * every PutItem, decides the outcome from all of them (`settle`), and undoes every row it may have put (`Written`,
  * `AlreadyWritten`, `Failed`, `Unread`, never a soft delete) with a DeleteItem conditional on its `write-token`. The
  * tests drive `JournalRowStore.write` on DynamoDB Local through an adapter that injects the faults of the design:
  *
  *   - F_put: a PutItem that fails without reaching DynamoDB, or that DynamoDB applied but whose response is a failure;
  *   - F_late: a PutItem that the client timed out and that reaches DynamoDB after the call completed;
  *   - F_undo: a DeleteItem of the undo that fails for good;
  *   - a PutItem whose response waits until the test lets it go.
  *
  * `write-backoff` is disabled, as by default, so an injected failure is final. Every test checks J1 (iii): when the
  * call completes, the adapter has returned a result for every request of the call. The Quint model is
  * `specs/journal-write-condition/journalWrite.qnt`; each test names its scenario in `journalWrite_test.qnt` and the
  * invariants that it checks.
  */
final class JournalWriteUnitSpec
    extends AnyWordSpec
    with Matchers
    with ScalaCheckDrivenPropertyChecks
    with BeforeAndAfterAll
    with DynamoDBContainerHelper {
  import JournalWriteUnitSpec._

  override lazy val dynamoDBPort: Int      = JournalWriteUnitSpec.dynamoDBPort
  override lazy val controller             = JournalWriteUnitSpec.controller
  override val legacyJournalTable: Boolean = false

  private val timeout   = 60.seconds
  private val idCounter = new AtomicInteger(0)

  /** The design names the attribute of the mark of a write `write-token` (`columns-def.write-token-column-name`). */
  private val writeToken = AttributeName("write-token")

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

  private implicit lazy val system: ActorSystem = ActorSystem("journal-write-unit-spec", config)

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

  /** `write-backoff.enabled = false`, the default: an injected failure is the final result of its request. */
  private val noBackoff: BackoffConfig = BackoffConfig(
    sourceConfig = ConfigFactory.empty(),
    enabled = false,
    minBackoff = 1.millis,
    maxBackoff = 5.millis,
    randomFactor = 0.0,
    maxRestarts = 0
  )

  /** Runs callbacks on the thread that completes the future, so a snapshot is taken at the moment of completion. */
  private val sameThread: ExecutionContext = new ExecutionContext {
    override def execute(runnable: Runnable): Unit     = runnable.run()
    override def reportFailure(cause: Throwable): Unit = ()
  }

  /** The faults of one call, by the sequence number of the row (one persistence id per call).
    *
    *   - `notApplied`: every PutItem fails without reaching DynamoDB, after `failAfter`, so the other PutItems of the
    *     call have been sent when it fails;
    *   - `appliedFailed`: every PutItem is applied, and its response is a failure, after `failAfter`;
    *   - `timedOut`: the PutItem fails at once and is applied when the test calls `landLate`;
    *   - `held`: the PutItem is applied and answered only when the test calls `release`;
    *   - `undoFails`: every DeleteItem fails without reaching DynamoDB;
    *   - `undoThrows`: the adapter throws from `run` for every DeleteItem, before it returns a `Source`.
    */
  private final class FaultyAdapter(
      keyOfSeq: Long => RowKey,
      notApplied: Set[Long] = Set.empty,
      appliedFailed: Set[Long] = Set.empty,
      timedOut: Set[Long] = Set.empty,
      held: Set[Long] = Set.empty,
      undoFails: Set[Long] = Set.empty,
      undoThrows: Set[Long] = Set.empty,
      failAfter: FiniteDuration = 200.millis
  ) extends DdbClientAdapter {
    private implicit val ec: ExecutionContext = system.dispatcher

    private val inFlight     = new AtomicInteger(0)
    private val putFailures  = new AtomicInteger(0)
    private val deliveredPut = new AtomicInteger(0)
    private val late         = new ConcurrentLinkedQueue[Operation]()
    private val puts         = new ConcurrentLinkedQueue[AttributeMap]()
    private val releaseHeld  = Promise[Unit]()
    private val undoFailsOf  = undoFails.map(seq => keyOfSeq(seq) -> seq).toMap
    private val undoThrowsOf = undoThrows.map(seq => keyOfSeq(seq) -> seq).toMap

    /** The requests that the adapter received and has not answered yet. */
    def pending: Int = inFlight.get()

    /** How many injected PutItem failures the adapter has returned. */
    def returnedPutFailures: Int = putFailures.get()

    /** How many injected PutItem failures have reached the stream of the write, past the `Source` that `run` returned.
      */
    def deliveredPutFailures: Int = deliveredPut.get()

    /** The item of every PutItem that the plugin sent, in the order sent. */
    def sentPuts: Vector[AttributeMap] = {
      val builder = Vector.newBuilder[AttributeMap]
      puts.forEach(item => builder += item)
      builder.result()
    }

    /** Lets every held PutItem reach DynamoDB and answer. */
    def release(): Unit = { releaseHeld.trySuccess(()); () }

    /** Applies every PutItem that timed out on the client, as the requests reach DynamoDB late. */
    def landLate(): Unit =
      Iterator
        .continually(late.poll()).takeWhile(_ != null).foreach(operation => Await.result(applied(operation), timeout))

    override val capabilities: CapabilityProfile = direct.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = {
      operation match {
        case Operation.Delete(_, key, _) if undoThrowsOf.contains(key) =>
          throw new UndoThrownByAdapter(undoThrowsOf(key))
        case _ => ()
      }
      Source
        .lazyFuture { () =>
          inFlight.incrementAndGet()
          // Drops the count before the stream gets the answer, so a call that completes on it never counts it unanswered.
          answer(operation).transform { result => inFlight.decrementAndGet(); result }(sameThread)
        }.mapError { case failure: InjectedPutFailure =>
          deliveredPut.incrementAndGet()
          failure
        }
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = direct.queryAll(query)

    override def close(): Unit = ()

    private def applied(operation: Operation): Future[OperationResult] = direct.run(operation).runWith(Sink.head)

    private def failLater[T](cause: Throwable): Future[T] =
      afterDelay(failAfter, system.scheduler)(Future.failed(cause))

    private def failPut(cause: InjectedPutFailure): Future[OperationResult] = {
      putFailures.incrementAndGet()
      Future.failed(cause)
    }

    private def answer(operation: Operation): Future[OperationResult] = operation match {
      case Operation.Put(_, item, _) =>
        puts.add(item)
        sequenceNrOf(item) match {
          case Some(seq) if notApplied(seq) =>
            failLater(new PutNotApplied(seq)).recoverWith { case e: PutNotApplied => failPut(e) }
          case Some(seq) if appliedFailed(seq) =>
            applied(operation).flatMap(_ => failLater(new PutAppliedButFailed(seq))).recoverWith {
              case e: PutAppliedButFailed => failPut(e)
            }
          case Some(seq) if timedOut(seq) =>
            late.add(operation)
            failPut(new PutTimedOut(seq))
          case Some(seq) if held(seq) =>
            releaseHeld.future.flatMap(_ => applied(operation))
          case _ =>
            applied(operation)
        }
      case Operation.Delete(_, key, _) if undoFailsOf.contains(key) =>
        Future.failed(new UndoNotApplied(undoFailsOf(key)))
      case _ =>
        applied(operation)
    }

    private def sequenceNrOf(item: AttributeMap): Option[Long] =
      item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong }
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
      readBackoffConfig = noBackoff,
      writeBackoffConfig = noBackoff,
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

  override protected def afterAll(): Unit = {
    try {
      v2Client.close()
      Await.result(system.terminate(), timeout)
    } finally super.afterAll()
  }

  private def await[T](source: Source[T, NotUsed]): T = Await.result(source.runWith(Sink.last), timeout)

  /** An id whose body, the text after the first `-`, begins with the counter. The default sort key is built from the
    * body and the sequence number, so two ids never share a key, even when their partition keys fall in one shard.
    */
  private def uniqueId(name: String): String = s"unit-${idCounter.incrementAndGet()}-$name"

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

  private def row(persistenceId: String, sequenceNr: Long, message: String, deleted: Boolean = false): JournalRow =
    JournalRow(
      PersistenceId(persistenceId),
      SequenceNumber(sequenceNr),
      deleted,
      message.getBytes(StandardCharsets.UTF_8),
      System.currentTimeMillis()
    )

  private def storedOf(row: JournalRow): Stored =
    Stored(row.persistenceId.asString, row.sequenceNumber.value, row.deleted, row.message.toVector)

  /** Puts `row` under the key of (`keyId`, `keySequenceNr`) without a condition, as another write did before. */
  private def seed(keyId: String, keySequenceNr: Long, row: JournalRow): Unit = {
    val item = directStore.rowCodec.encode(row, keyOf(keyId, keySequenceNr))
    await(direct.run(Operation.Put(schema.table, item, None))) shouldBe OperationResult.Written(1)
    ()
  }

  private def readItem(persistenceId: String, sequenceNr: Long): Option[AttributeMap] =
    await(direct.run(Operation.Get(schema.table, keyOf(persistenceId, sequenceNr), consistentRead = true))) match {
      case OperationResult.Item(item) => item
      case other                      => fail(s"unexpected result of a GetItem: $other")
    }

  private def readKey(persistenceId: String, sequenceNr: Long): Option[Stored] =
    readItem(persistenceId, sequenceNr).map(values =>
      directStore.rowCodec.decode(values) match {
        case Right(decoded) => storedOf(decoded)
        case Left(error)    => fail(s"cannot decode the row of $persistenceId/$sequenceNr: $error")
      }
    )

  /** The outcome of one call and the number of requests still unanswered when it completed (J1 (iii)). */
  final case class Completed(result: Try[Long], pendingAtCompletion: Int)

  /** Starts `store.write(rows)` and records, at the moment it completes, how many requests are unanswered. */
  private def start(adapter: FaultyAdapter, rows: Seq[JournalRow]): Future[Completed] =
    storeOver(adapter)
      .write(rows)
      .runWith(Sink.last)
      .transform(result => Success(Completed(result, adapter.pending)))(sameThread)

  private def awaitIdle(adapter: FaultyAdapter): Unit = {
    val deadline = timeout.fromNow
    while (adapter.pending > 0 && deadline.hasTimeLeft()) Thread.sleep(20)
    withClue("the requests of the call are answered at last: ")(adapter.pending shouldBe 0)
  }

  /** Runs the call to its end, then waits until every request it sent is answered, so the table is final. */
  private def complete(adapter: FaultyAdapter, rows: Seq[JournalRow]): Completed = {
    val completed = Await.result(start(adapter, rows), timeout)
    awaitIdle(adapter)
    completed
  }

  private def failureOf(completed: Completed): Throwable = completed.result match {
    case Failure(cause) => cause
    case Success(count) => fail(s"expected the write to fail, but it wrote $count rows")
  }

  private def expectAllAnswered(completed: Completed): Unit =
    withClue("J1 (iii), requests of the call that were unanswered when it completed: ") {
      completed.pendingAtCompletion shouldBe 0
    }

  "a call with a refused row, a written row, and a row whose PutItem fails for another reason" should {

    /** One row is refused by an event of another write, one is written, and one fails without reaching DynamoDB. The
      * call fails with `DuplicateJournalEventsException`, which ranks above the other failure, and the table is as
      * before the call: the written row is undone. main replaces the stored event and fails with the injected failure
      * at once, leaving the written row; a fix with the new condition and one `writeRows` per call but without `settle`
      * stops at the first failure and leaves it too.
      *
      * Quint: `rejectAndFailedNewOnTest` (and `rejectAndFailedNoSettleTest`), invariants `noLeftoverAfterFailedCall`,
      * `noOverwrite`, and `noPendingAfterFinish`.
      */
    "fail with DuplicateJournalEventsException and leave the table as before the call" in {
      val id     = uniqueId("reject-and-failed")
      val seeded = row(id, 1L, "another-write-1")
      seed(id, 1L, seeded)
      val adapter = new FaultyAdapter(keyOf(id, _), notApplied = Set(3L))
      val completed =
        complete(adapter, Seq(row(id, 1L, "this-write-1"), row(id, 2L, "this-write-2"), row(id, 3L, "this-write-3")))

      adapter.returnedPutFailures shouldBe 1
      expectAllAnswered(completed)
      failureOf(completed) match {
        case duplicate: DuplicateJournalEventsException => duplicate.sequenceNrs shouldBe Seq(1L)
        case other                                      => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      readKey(id, 1L) shouldBe Some(storedOf(seeded))
      readKey(id, 2L) shouldBe None
      readKey(id, 3L) shouldBe None
    }
  }

  "a call whose PutItem DynamoDB applied but whose response is a failure" should {

    /** Both keys are empty. The second PutItem is applied, and the plugin sees a failure that nothing sends again. The
      * call fails with that failure, and both rows are undone: the second one too, because the row under its key
      * carries the `write-token` of this call. main leaves both rows, also with the JournalHead disabled and one
      * `writeRows` (the design does not depend on decision D here).
      *
      * Quint: `landedButFailedNewOnTest` and `landedButFailedNewOffTest` (and `landedButFailedNoSettleTest`,
      * `landedButFailedOneAWOldTest` for main), invariant `noLeftoverAfterFailedCall`.
      */
    "fail with that failure and undo both rows" in {
      val id        = uniqueId("landed-but-failed")
      val adapter   = new FaultyAdapter(keyOf(id, _), appliedFailed = Set(2L))
      val completed = complete(adapter, Seq(row(id, 1L, "this-write-1"), row(id, 2L, "this-write-2")))

      adapter.returnedPutFailures shouldBe 1
      expectAllAnswered(completed)
      failureOf(completed) match {
        case injected: PutAppliedButFailed => injected.sequenceNr shouldBe 2L
        case other                         => fail(s"expected the failure of the PutItem of 2, got $other")
      }
      readKey(id, 1L) shouldBe None
      readKey(id, 2L) shouldBe None
    }
  }

  "a call whose PutItem fails while another PutItem of it is still unanswered" should {

    /** J1 (iii): the response to the first PutItem waits, and the second one fails at once. The call must not complete
      * before the first PutItem answers, and then undoes it. main completes at the failure of the second PutItem, and
      * the first row lands after it and stays.
      *
      * Quint: `landedButFailedLatePendingNoSettleTest` and `landedButFailedLateNoSettleTest` (the state that NewOn
      * excludes), invariant `noPendingAfterFinish`.
      */
    "wait for the unanswered PutItem and undo its row" in {
      val id      = uniqueId("landed-but-failed-late")
      val adapter = new FaultyAdapter(keyOf(id, _), notApplied = Set(2L), held = Set(1L), failAfter = Duration.Zero)
      val call    = start(adapter, Seq(row(id, 1L, "this-write-1"), row(id, 2L, "this-write-2")))
      try {
        val deadline = timeout.fromNow
        while (adapter.deliveredPutFailures == 0 && deadline.hasTimeLeft()) Thread.sleep(20)
        adapter.returnedPutFailures shouldBe 1
        withClue("the failure of the PutItem of 2 reached the write before the deadline: ") {
          adapter.deliveredPutFailures shouldBe 1
        }
        withClue("the call completed while the PutItem of 1 was unanswered: ") {
          call.isCompleted shouldBe false
        }
      } finally adapter.release()

      val completed = Await.result(call, timeout)
      awaitIdle(adapter)
      expectAllAnswered(completed)
      failureOf(completed) match {
        case injected: PutNotApplied => injected.sequenceNr shouldBe 2L
        case other                   => fail(s"expected the failure of the PutItem of 2, got $other")
      }
      readKey(id, 1L) shouldBe None
      readKey(id, 2L) shouldBe None
    }
  }

  "a call with a written row and a row whose PutItem timed out on the client" should {

    /** F_late, J1′: the second PutItem times out on the client and reaches DynamoDB after the call. The call fails, the
      * written row is undone (it is not kept because another row timed out), and only the row that timed out is left
      * once it lands, with the mark of this call. main leaves the written row; so does a fix that skips the undo when a
      * row timed out.
      *
      * Quint: `lateWithWrittenNewOnTest` and `lateWithWrittenLandsNewOnTest` (and `lateWithWrittenSkipUndoOnLateTest`),
      * invariant `noLeftoverButLate`; `noOverwrite` and `noLossAcked`.
      */
    "undo the written row and leave only the row that timed out once it lands" in {
      val id        = uniqueId("late-with-written")
      val adapter   = new FaultyAdapter(keyOf(id, _), timedOut = Set(2L))
      val rows      = Seq(row(id, 1L, "this-write-1"), row(id, 2L, "this-write-2"))
      val completed = complete(adapter, rows)

      expectAllAnswered(completed)
      failureOf(completed) match {
        case injected: PutTimedOut => injected.sequenceNr shouldBe 2L
        case other                 => fail(s"expected the time-out of the PutItem of 2, got $other")
      }
      readKey(id, 1L) shouldBe None
      readKey(id, 2L) shouldBe None

      adapter.landLate()
      readKey(id, 1L) shouldBe None
      readKey(id, 2L) shouldBe Some(storedOf(rows(1)))
      val putOf2 = adapter.sentPuts.find(_.get(schema.sequenceNr).contains(DdbValue.Num(BigDecimal(2L))))
      withClue("the row left is the one that this call put, with its write-token: ") {
        readItem(id, 2L).flatMap(_.get(writeToken)) shouldBe putOf2.flatMap(_.get(writeToken))
        readItem(id, 2L).flatMap(_.get(writeToken)) should not be empty
      }
    }
  }

  "a failed call whose undo loses some of its DeleteItems" should {

    /** F_undo, J1′: the fifth row is refused by an event of another write, so the call fails and undoes the four rows
      * it wrote; the DeleteItems of 2 and 4 fail for good. Only those two rows are left, the failure is still the
      * `DuplicateJournalEventsException`, and the two failures of the undo are suppressed in it. main replaces the
      * fifth event and succeeds. The Quint model has no scenario for it: `undoFails` fails every DeleteItem of a call
      * or none (`undoFailsNewOnTest`), so this case is left to the tests.
      */
    "leave only the rows whose DeleteItem failed, and fail with the failure of the call" in {
      val id     = uniqueId("undo-partly")
      val seeded = row(id, 5L, "another-write-5")
      seed(id, 5L, seeded)
      val rows      = (1L to 5L).map(seq => row(id, seq, s"this-write-$seq"))
      val adapter   = new FaultyAdapter(keyOf(id, _), undoFails = Set(2L, 4L))
      val completed = complete(adapter, rows)

      expectAllAnswered(completed)
      val failure = failureOf(completed)
      failure match {
        case duplicate: DuplicateJournalEventsException => duplicate.sequenceNrs shouldBe Seq(5L)
        case other                                      => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      failure.getSuppressed.toSeq.collect { case undo: UndoNotApplied => undo.sequenceNr }.toSet shouldBe Set(2L, 4L)
      (1L to 4L).map(seq => seq -> readKey(id, seq)) shouldBe Vector(
        1L -> None,
        2L -> Some(storedOf(rows(1))),
        3L -> None,
        4L -> Some(storedOf(rows(3)))
      )
      readKey(id, 5L) shouldBe Some(storedOf(seeded))
    }

    /** P8c with synchronous throws (review of #1055): the same call, but the adapter throws from `run` for the
      * DeleteItem of 4 instead of returning a failed `Source`, and the DeleteItem of 2 fails as before. The throw is
      * the failure of that one DeleteItem: the other DeleteItems are still sent and applied, only the rows of 2 and 4
      * are left, and both failures of the undo are suppressed after the failures of the other rows (here none).
      */
    "leave only the rows whose DeleteItem failed or threw, and suppress both failures" in {
      val id     = uniqueId("undo-partly-thrown")
      val seeded = row(id, 5L, "another-write-5")
      seed(id, 5L, seeded)
      val rows      = (1L to 5L).map(seq => row(id, seq, s"this-write-$seq"))
      val adapter   = new FaultyAdapter(keyOf(id, _), undoFails = Set(2L), undoThrows = Set(4L))
      val completed = complete(adapter, rows)

      expectAllAnswered(completed)
      val failure = failureOf(completed)
      failure match {
        case duplicate: DuplicateJournalEventsException => duplicate.sequenceNrs shouldBe Seq(5L)
        case other                                      => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      failure.getSuppressed.toVector.map {
        case undo: UndoNotApplied      => "failed" -> undo.sequenceNr
        case undo: UndoThrownByAdapter => "thrown" -> undo.sequenceNr
        case other                     => fail(s"unexpected suppressed failure $other")
      }.toSet shouldBe Set("failed" -> 2L, "thrown" -> 4L)
      failure.getSuppressed should have length 2
      (1L to 4L).map(seq => seq -> readKey(id, seq)) shouldBe Vector(
        1L -> None,
        2L -> Some(storedOf(rows(1))),
        3L -> None,
        4L -> Some(storedOf(rows(3)))
      )
      readKey(id, 5L) shouldBe Some(storedOf(seeded))
    }
  }

  "the write-token of a new event" should {

    /** W-T: each PutItem of a new event carries a `write-token` of its own, a 16-byte binary, and the row keeps it. A
      * soft delete rewrites an event and carries none, so the undo of a call can never match a rewritten row. main
      * writes no `write-token`.
      *
      * Quint: the mark (`token`) of each call in `journalWrite.qnt`, and `markBlindTest` for a write without it.
      */
    "be a 16-byte binary of its own on each new event, and be absent from a soft delete" in {
      val id      = uniqueId("token")
      val adapter = new FaultyAdapter(keyOf(id, _))
      val rows    = Seq(row(id, 1L, "this-write-1"), row(id, 2L, "this-write-2"))
      complete(adapter, rows).result shouldBe Success(2L)

      // The rows are written in parallel, so the PutItems are matched to the rows by their sequence numbers, not by the
      // order in which they were sent.
      val tokenOf = adapter.sentPuts.map(put => put.get(schema.sequenceNr) -> put.get(writeToken))
      tokenOf.map(_._1) should contain theSameElementsAs Seq(1L, 2L).map(seq => Some(DdbValue.Num(BigDecimal(seq))))
      val tokens = tokenOf.map(_._2)
      all(tokens.map(_.collect { case DdbValue.Bin(bytes) => bytes.size })) shouldBe Some(16)
      tokens.distinct.size shouldBe 2
      tokenOf.foreach { case (sequenceNr, token) =>
        val seq = sequenceNr.collect { case DdbValue.Num(value) => value.toLong }.get
        withClue(s"the row of $seq keeps the write-token of its own PutItem: ") {
          readItem(id, seq).flatMap(_.get(writeToken)) shouldBe token
        }
      }

      val rewriter = new FaultyAdapter(keyOf(id, _))
      complete(rewriter, Seq(row(id, 1L, "this-write-1", deleted = true))).result shouldBe Success(1L)
      rewriter.sentPuts.map(_.get(writeToken)) shouldBe Vector(None)
      readKey(id, 1L).map(_.deleted) shouldBe Some(true)
    }
  }

  private val keyStates: Gen[KeyState] = Gen.frequency(
    6 -> Gen.const(KeyState.Empty),
    1 -> Gen.const(KeyState.OtherId),
    2 -> Gen.oneOf(true, false).map(KeyState.OtherWrite(_))
  )

  private val putFaults: Gen[PutFault] = Gen.frequency(
    6 -> Gen.const(PutFault.NoFault),
    1 -> Gen.const(PutFault.NotApplied),
    1 -> Gen.const(PutFault.AppliedFailed),
    1 -> Gen.const(PutFault.TimedOut)
  )

  private val rowCases: Gen[RowCase] =
    for {
      state <- keyStates
      put <- putFaults
      undo <- Gen.frequency(
        4 -> Gen.const(UndoFault.NoFault),
        1 -> Gen.const(UndoFault.Fails),
        1 -> Gen.const(UndoFault.Throws)
      )
    } yield RowCase(state, put, undo)

  private val callCases: Gen[(Long, Vector[RowCase])] =
    for {
      first <- Gen.choose(1L, 1000L)
      size <- Gen.choose(1, 12)
      rows <- Gen.listOfN(size, rowCases)
    } yield first -> rows.toVector

  "a call with any mix of refused rows and faults of F_put, F_late, and F_undo" should {

    /** P8 and P8c of the #1026 design, without exclusions. The inputs split by name: P8 holds the calls without F_late
      * and F_undo (only F_put), and P8c the calls with any of them. F_crash is not generated: a node cannot stop inside
      * one test, and the Quint scenarios `crashNewOnTest` and `crashNoUndoAfterTest` check it. F_resend and F_get are
      * generated by the properties of `RejectedJournalRowSpec`.
      *
      * The outcome of a row is `Written` (empty key, no fault), refused (`SameEvent` for an event of another write,
      * `OtherId`), or `Failed` (any fault of its PutItem). For every input:
      *
      *   - (i) every row of another write and of another id is as before;
      *   - (ii) the call succeeds exactly when every row is `Written`, and then every row is in the table;
      *   - (iii) otherwise the failure is that of `settle` (S3): `DuplicateJournalEventsException` with the sequence
      *     numbers of the `SameEvent` rows, else the `KeyConflict` of the lowest refused row, else the failure of the
      *     lowest `Failed` row; in every case the suppressed failures are exactly the causes of the `Failed` rows less
      *     the failure returned, and after them the failure of each DeleteItem that failed or threw from `run`;
      *   - (iv) after a failure, an empty key holds a row of the call only when its DeleteItem failed after the PutItem
      *     was applied (F_undo), or when its PutItem timed out and landed later (F_late); in P8 no row is left;
      *   - (v) J1 (iii): no request of the call is unanswered when it completes.
      *
      * Quint: invariants `noOverwrite`, `noLossAcked`, `noLeftoverAfterFailedCall`, `noLeftoverButLate`, and
      * `noPendingAfterFinish`; scenarios `failedOnlyNewOnTest`, `undoFailsNewOnTest`, `lateLandNewOnTest`, and
      * `lateWithWrittenLandsNewOnTest`.
      */
    "keep the rows of others, fail as settle decides, and leave only what F_undo and F_late leave" in {
      forAll(callCases, minSuccessful(40)) { case (first, rowCases) =>
        val id        = uniqueId("pbt")
        val sequences = rowCases.indices.map(first + _).toVector
        val cases     = sequences.zip(rowCases).toMap
        val rows      = sequences.map(seq => row(id, seq, s"this-write-$seq"))
        val written   = sequences.zip(rows).toMap
        val otherIdOf = sequences.map(seq => seq -> s"$id-other-$seq").toMap
        val seeded = sequences.flatMap { seq =>
          cases(seq).state match {
            case KeyState.Empty               => None
            case KeyState.OtherId             => Some(seq -> row(otherIdOf(seq), seq, s"other-id-$seq"))
            case KeyState.OtherWrite(deleted) => Some(seq -> row(id, seq, s"another-write-$seq", deleted))
          }
        }.toMap
        seeded.foreach { case (seq, seededRow) => seed(id, seq, seededRow) }

        def withFault(fault: PutFault): Set[Long] = sequences.filter(seq => cases(seq).put == fault).toSet
        val adapter = new FaultyAdapter(
          keyOf(id, _),
          notApplied = withFault(PutFault.NotApplied),
          appliedFailed = withFault(PutFault.AppliedFailed),
          timedOut = withFault(PutFault.TimedOut),
          undoFails = sequences.filter(seq => cases(seq).undo == UndoFault.Fails).toSet,
          undoThrows = sequences.filter(seq => cases(seq).undo == UndoFault.Throws).toSet,
          failAfter = 50.millis
        )
        val completed    = complete(adapter, rows)
        val atCompletion = sequences.map(seq => seq -> readKey(id, seq)).toMap
        adapter.landLate()
        val atEnd = sequences.map(seq => seq -> readKey(id, seq)).toMap

        val failed  = sequences.filter(seq => cases(seq).put != PutFault.NoFault)
        val refused = sequences.filter(seq => cases(seq).put == PutFault.NoFault && cases(seq).state != KeyState.Empty)
        val sameEvent = refused.filter(seq => cases(seq).state.isInstanceOf[KeyState.OtherWrite])
        val otherIds  = refused.filter(seq => cases(seq).state == KeyState.OtherId)
        val callFails = failed.nonEmpty || refused.nonEmpty
        val landed = (seq: Long) =>
          cases(seq).state == KeyState.Empty &&
          (cases(seq).put == PutFault.NoFault || cases(seq).put == PutFault.AppliedFailed)
        val undoTried = (seq: Long) => !refused.contains(seq)

        withClue(s"first $first, $rowCases -> ${completed.result}: ") {
          expectAllAnswered(completed)
          seeded.foreach { case (seq, seededRow) =>
            withClue(s"(i) the row seeded under $seq: ")(atEnd(seq) shouldBe Some(storedOf(seededRow)))
          }
          if (!callFails) {
            completed.result shouldBe Success(sequences.size.toLong)
            sequences.foreach(seq => atEnd(seq) shouldBe Some(storedOf(written(seq))))
          } else {
            val failure = failureOf(completed)
            val undoFailed =
              sequences.filter(seq => cases(seq).undo != UndoFault.NoFault && undoTried(seq)).toSet
            // The causes of the other rows that S3 suppresses: every `Failed` row (no row is `Unread` here, as no
            // GetItem fails), less the failure returned.
            val otherCauses: Set[Long] =
              if (sameEvent.nonEmpty) {
                failure shouldBe a[DuplicateJournalEventsException]
                failure.asInstanceOf[DuplicateJournalEventsException].sequenceNrs.toSet shouldBe sameEvent.toSet
                failed.toSet
              } else if (otherIds.nonEmpty) {
                failure shouldBe a[JournalRowStoreException.KeyConflict]
                val conflict = failure.asInstanceOf[JournalRowStoreException.KeyConflict]
                conflict.sequenceNr shouldBe otherIds.min
                conflict.conflictingPersistenceId shouldBe Some(otherIdOf(otherIds.min))
                failed.toSet
              } else {
                val hasSuppressed = failed.size > 1 || undoFailed.nonEmpty
                val rootCause =
                  if (hasSuppressed) {
                    failure.getCause shouldBe a[InjectedPutFailure]
                    failure.getCause.getSuppressed shouldBe empty
                    failure.getCause
                  } else {
                    failure shouldBe a[InjectedPutFailure]
                    failure
                  }
                rootCause.asInstanceOf[InjectedPutFailure].sequenceNr shouldBe failed.min
                failed.filterNot(_ == failed.min).toSet
              }
            val suppressed = failure.getSuppressed.toVector
            withClue(s"(iii) the suppressed failures $suppressed, exactly: ") {
              suppressed.size shouldBe otherCauses.size + undoFailed.size
              withClue("first the causes of the other rows: ") {
                suppressed
                  .take(otherCauses.size).map {
                    case put: InjectedPutFailure => put.sequenceNr
                    case other                   => fail(s"expected the failure of a PutItem, got $other")
                  }.toSet shouldBe otherCauses
              }
              withClue("then the DeleteItems that failed or threw: ") {
                suppressed
                  .drop(otherCauses.size).map {
                    case undo: InjectedUndoFailure => undo.sequenceNr
                    case other                     => fail(s"expected the failure of a DeleteItem, got $other")
                  }.toSet shouldBe undoFailed
              }
            }
            sequences.filter(seq => cases(seq).state == KeyState.Empty).foreach { seq =>
              val leftByUndo = cases(seq).undo != UndoFault.NoFault && landed(seq)
              val leftByLate = cases(seq).put == PutFault.TimedOut
              withClue(s"(iv) the key of $seq, empty before the call, when the call completed: ") {
                atCompletion(seq) shouldBe (if (leftByUndo) Some(storedOf(written(seq))) else None)
              }
              withClue(s"(iv) the key of $seq, empty before the call, after the late PutItems landed: ") {
                atEnd(seq) shouldBe (if (leftByUndo || leftByLate) Some(storedOf(written(seq))) else None)
              }
            }
          }
        }
      }
    }
  }
}
