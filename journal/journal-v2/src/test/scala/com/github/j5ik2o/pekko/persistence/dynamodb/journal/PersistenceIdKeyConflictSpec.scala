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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal

import org.apache.pekko.Done
import org.apache.pekko.actor.{ ActorRef, ActorSystem, Props, Status }
import org.apache.pekko.persistence._
import org.apache.pekko.persistence.dynamodbtest.JournalProtocolAccess
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import org.apache.pekko.testkit.TestProbe
import com.amazonaws.services.dynamodbv2.model.{ AttributeValue, ScanRequest }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.PersistenceIdWithSeqNr
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.DuplicateJournalEventsException
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.JournalRowStoreException
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.snapshot
import com.github.j5ik2o.pekko.persistence.dynamodb.snapshot.SnapshotPluginContext
import com.github.j5ik2o.pekko.persistence.dynamodb.snapshot.config.SnapshotPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.snapshot.store.SnapshotStoreException
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ConfigHelper, DockerAssignedPort, DynamoDBContainerHelper }
import com.typesafe.config.{ Config, ConfigFactory }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.immutable
import scala.concurrent.Await
import scala.util.Try
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

object PersistenceIdKeyConflictSpec extends DockerAssignedPort {

  final case class PersistAll(payloads: immutable.Seq[String])
  final case class DeleteTo(sequenceNr: Long)
  final case class Snap(payload: String)

  final case class Persisted(lastSequenceNr: Long)
  final case class Recovered(events: Vector[(Long, String)], snapshot: Option[(Long, Any)], lastSequenceNr: Long)
  final case class Failed(cause: Throwable)
  final case class Completed()

  class Recorder(val persistenceId: String, probe: ActorRef) extends PersistentActor {
    private var events: Vector[(Long, String)] = Vector.empty
    private var snapshot: Option[(Long, Any)]  = None

    override def receiveRecover: Receive = {
      case SnapshotOffer(metadata, state) => snapshot = Some(metadata.sequenceNr -> state)
      case event: String                  => events :+= (lastSequenceNr -> event)
      case RecoveryCompleted              => probe ! Recovered(events, snapshot, lastSequenceNr)
    }

    override def receiveCommand: Receive = {
      case PersistAll(payloads) =>
        var remaining = payloads.size
        persistAll(payloads) { _ =>
          remaining -= 1
          if (remaining == 0) probe ! Persisted(lastSequenceNr)
        }
      case DeleteTo(sequenceNr)         => deleteMessages(sequenceNr)
      case DeleteMessagesSuccess(_)     => probe ! Completed()
      case DeleteMessagesFailure(ex, _) => probe ! Failed(ex)
      case Snap(payload)                => saveSnapshot(payload)
      case SaveSnapshotSuccess(_)       => probe ! Completed()
      case SaveSnapshotFailure(_, ex)   => probe ! Failed(ex)
    }

    override protected def onPersistFailure(cause: Throwable, event: Any, seqNr: Long): Unit = {
      probe ! Failed(cause)
      super.onPersistFailure(cause, event, seqNr)
    }

    override protected def onPersistRejected(cause: Throwable, event: Any, seqNr: Long): Unit = {
      probe ! Failed(cause)
      super.onPersistRejected(cause, event, seqNr)
    }
  }

  final case class Mode(headEnabled: Boolean = false, softDelete: Boolean = true, separator: Option[String] = None)

  final case class StoredRow(persistenceId: String, sequenceNr: Long, deleted: Option[Boolean])
}

/** Issue #1009: the default key resolvers `PersistenceIdBased` and `PersistenceIdWithSeqNr`, named explicitly here,
  * keep the keys of releases up to 1.3.0 and give two persistence ids the same key when they differ only after the
  * second separator, or always with the separator `|`. A write must not replace the row of the other id: it fails, and
  * the replay, the highest sequence number, and the snapshot of the id that wrote first stay as they were. The default
  * resolvers give each id a key of its own (`PersistenceIdKeySpec`).
  */
final class PersistenceIdKeyConflictSpec extends AnyWordSpec with Matchers with DynamoDBContainerHelper {
  import PersistenceIdKeyConflictSpec._

  override lazy val dynamoDBPort: Int      = PersistenceIdKeyConflictSpec.dynamoDBPort
  override lazy val controller             = PersistenceIdKeyConflictSpec.controller
  override val legacyJournalTable: Boolean = false

  protected def clientVersion: String = ClientVersion.V2.toString

  private val timeout   = 60.seconds
  private val idCounter = new AtomicInteger(0)

  private def uniquePrefix(name: String): String = s"$name${idCounter.incrementAndGet()}"

  private var systems: Map[Mode, ActorSystem]                                    = Map.empty
  private var contexts: Map[Mode, (JournalPluginContext, SnapshotPluginContext)] = Map.empty

  private def config(mode: Mode): Config = {
    val separator = mode.separator.fold("")(s => s"""
         |j5ik2o.dynamo-db-journal.persistence-id-separator = "$s"
         |j5ik2o.dynamo-db-snapshot.persistence-id-separator = "$s"
         |""".stripMargin)
    val legacyResolvers = Seq(
      "j5ik2o.dynamo-db-journal.partition-key-resolver-class-name" -> classOf[
        PartitionKeyResolver.PersistenceIdBased
      ],
      "j5ik2o.dynamo-db-journal.sort-key-resolver-class-name" -> classOf[SortKeyResolver.PersistenceIdWithSeqNr],
      "j5ik2o.dynamo-db-snapshot.partition-key-resolver-class-name" -> classOf[
        snapshot.PartitionKeyResolver.PersistenceIdBased
      ],
      "j5ik2o.dynamo-db-snapshot.sort-key-resolver-class-name" -> classOf[
        snapshot.SortKeyResolver.PersistenceIdWithSeqNr
      ]
    ).map { case (key, cls) => s"""\n$key = "${cls.getName}"""" }.mkString
    ConfigFactory
      .parseString(separator + legacyResolvers)
      .withFallback(
        ConfigHelper.config(
          Some("journal-reference"),
          legacyConfigFormat = false,
          legacyJournalMode = false,
          dynamoDBHost = "localhost",
          dynamoDBPort = dynamoDBPort,
          clientVersion = clientVersion,
          clientType = ClientType.Sync.toString,
          softDelete = mode.softDelete,
          headEnabled = mode.headEnabled
        )
      )
  }

  private def system(mode: Mode): ActorSystem = synchronized {
    systems.getOrElse(
      mode, {
        val name = Seq(
          "conflict",
          if (mode.headEnabled) "head" else "nohead",
          if (mode.softDelete) "soft" else "hard",
          mode.separator.fold("dash")(s => s"sep${s.map(_.toInt).mkString("x")}")
        ).mkString("-")
        val created = ActorSystem(name, config(mode))
        systems += mode -> created
        created
      }
    )
  }

  private def context(mode: Mode): (JournalPluginContext, SnapshotPluginContext) = synchronized {
    contexts.getOrElse(
      mode, {
        val sys = system(mode)
        val journal = JournalPluginContext(
          sys,
          JournalPluginConfig.fromConfig(sys.settings.config.getConfig("j5ik2o.dynamo-db-journal"))
        )
        val snapshot = SnapshotPluginContext(
          sys,
          SnapshotPluginConfig.fromConfig(sys.settings.config.getConfig("j5ik2o.dynamo-db-snapshot"))
        )
        contexts += mode -> (journal, snapshot)
        (journal, snapshot)
      }
    )
  }

  override def afterStartContainers(): Unit = {
    super.afterStartContainers()
    createTable()
  }

  override def beforeStopContainers(): Unit = {
    contexts.values.foreach { case (journal, _) => journal.journalRowWriteDriver.dispose() }
    contexts = Map.empty
    systems.values.foreach(s => Await.result(s.terminate(), timeout))
    systems = Map.empty
    deleteTable()
    super.beforeStopContainers()
  }

  private def journalKey(mode: Mode, persistenceId: String, sequenceNr: Long): (String, String) = {
    val ctx = context(mode)._1
    val pid = PersistenceId(persistenceId)
    val seq = SequenceNumber(sequenceNr)
    (ctx.partitionKeyResolver.resolve(pid, seq).asString, ctx.sortKeyResolver.resolve(pid, seq).asString)
  }

  private def snapshotKey(mode: Mode, persistenceId: String, sequenceNr: Long): (String, String) = {
    val ctx = context(mode)._2
    val pid = PersistenceId(persistenceId)
    val seq = SequenceNumber(sequenceNr)
    (ctx.partitionKeyResolver.resolve(pid, seq).asString, ctx.sortKeyResolver.resolve(pid, seq).asString)
  }

  /** Two different ids `<prefix><n>` that get the same key at sequence number 1 under `key`. */
  private def collidingPair(prefix: String, key: String => (String, String)): (String, String) = {
    val seen = scala.collection.mutable.Map.empty[(String, String), String]
    Iterator
      .from(0)
      .map { n =>
        val pid = s"$prefix$n"
        val k   = key(pid)
        val hit = seen.get(k).map(_ -> pid)
        seen.getOrElseUpdate(k, pid)
        hit
      }
      .collectFirst { case Some(pair) => pair }
      .get
  }

  private def withActor[T](mode: Mode, persistenceId: String)(action: (ActorRef, TestProbe, Recovered) => T): T = {
    val sys   = system(mode)
    val probe = TestProbe()(sys)
    val actor = sys.actorOf(
      Props(new Recorder(persistenceId, probe.ref)),
      s"recorder-${persistenceId.hashCode.abs}-${System.nanoTime()}"
    )
    val recovered = probe.expectMsgType[Recovered](timeout)
    try action(actor, probe, recovered)
    finally sys.stop(actor)
  }

  private def recover(mode: Mode, persistenceId: String): Recovered =
    withActor(mode, persistenceId)((_, _, recovered) => recovered)

  private def persist(mode: Mode, persistenceId: String, payloads: String*): Either[Throwable, Long] =
    withActor(mode, persistenceId) { (actor, probe, _) =>
      actor ! PersistAll(payloads.toVector)
      probe.expectMsgAnyClassOf(timeout, classOf[Persisted], classOf[Failed]) match {
        case Persisted(last) => Right(last)
        case Failed(cause)   => Left(cause)
      }
    }

  private def persistOk(mode: Mode, persistenceId: String, payloads: String*): Long =
    persist(mode, persistenceId, payloads: _*) match {
      case Right(last) => last
      case Left(cause) => fail(s"persist of $persistenceId failed: $cause", cause)
    }

  private def command(mode: Mode, persistenceId: String, message: Any): Either[Throwable, Unit] =
    withActor(mode, persistenceId) { (actor, probe, _) =>
      actor ! message
      probe.expectMsgAnyClassOf(timeout, classOf[Completed], classOf[Failed]) match {
        case Failed(cause) => Left(cause)
        case _             => Right(())
      }
    }

  private def commandOk(mode: Mode, persistenceId: String, message: Any): Unit =
    command(mode, persistenceId, message).left.foreach(cause => fail(s"$message for $persistenceId failed", cause))

  private def updateEvent(
      mode: Mode,
      persistenceId: String,
      sequenceNr: Long,
      payload: String
  ): Either[Throwable, Done] = {
    val sys = system(mode)
    recover(mode, persistenceId) // starts the journal plugin actor
    val probe   = TestProbe()(sys)
    val journal = Await.result(sys.actorSelection("/system/j5ik2o.dynamo-db-journal").resolveOne(timeout), timeout)
    journal.tell(DynamoDBJournal.InPlaceUpdateEvent(persistenceId, sequenceNr, payload), probe.ref)
    probe.expectMsgAnyClassOf(timeout, classOf[Done], classOf[Status.Failure]) match {
      case Status.Failure(cause) => Left(cause)
      case done: Done            => Right(done)
    }
  }

  private def storedRows(table: String, persistenceId: String): Vector[StoredRow] =
    dynamoDBClient
      .scan(
        new ScanRequest()
          .withTableName(table)
          .withConsistentRead(true)
          .withFilterExpression("#pid = :pid")
          .withExpressionAttributeNames(Map("#pid" -> "persistence-id").asJava)
          .withExpressionAttributeValues(Map(":pid" -> new AttributeValue().withS(persistenceId)).asJava)
      )
      .getItems
      .asScala
      .toVector
      .map(_.asScala)
      .map(item =>
        StoredRow(
          item("persistence-id").getS,
          item("sequence-nr").getN.toLong,
          item.get("deleted").map(_.getBOOL.booleanValue())
        )
      )
      .sortBy(_.sequenceNr)

  private def headSequenceNr(persistenceId: String): Option[Long] =
    Option(
      dynamoDBClient
        .getItem(
          new com.amazonaws.services.dynamodbv2.model.GetItemRequest()
            .withTableName(journalHeadTableName)
            .withKey(Map("persistence-id" -> new AttributeValue().withS(persistenceId)).asJava)
            .withConsistentRead(true)
        )
        .getItem
    ).map(_.get("sequence-nr").getN.toLong)

  /** Sends one `WriteMessages` with one `AtomicWrite` of `events` to the journal, as an actor whose recovery read a
    * lower highest sequence number than the table holds would (#1026). A failure is the failure of the whole write
    * (`onPersistFailure`), and every event of it must fail and not be rejected (`onPersistRejected`).
    */
  private def writeAtomically(mode: Mode, persistenceId: String, events: (Long, String)*): Either[Throwable, Unit] =
    writeMessages(mode, persistenceId, Seq(events))

  /** Sends one `WriteMessages` with one `AtomicWrite` for each element of `atomicWrites`, as a `persistAll` and a
    * `persist` that the actor sends together do. The result is read as in `writeAtomically`.
    */
  private def writeMessages(
      mode: Mode,
      persistenceId: String,
      atomicWrites: Seq[Seq[(Long, String)]]
  ): Either[Throwable, Unit] = {
    val sys = system(mode)
    recover(mode, persistenceId) // starts the journal plugin actor
    val journal = Await.result(sys.actorSelection("/system/j5ik2o.dynamo-db-journal").resolveOne(timeout), timeout)
    val probe   = TestProbe()(sys)
    val writer  = java.util.UUID.randomUUID().toString
    journal.tell(JournalProtocolAccess.writeMessages(persistenceId, atomicWrites, writer, probe.ref), probe.ref)
    val events   = atomicWrites.flatten
    val reply    = probe.receiveOne(timeout)
    val perEvent = events.map(_ => probe.receiveOne(timeout))
    if (reply == JournalProtocolAccess.writeSuccessful) {
      all(perEvent.map(JournalProtocolAccess.isWriteMessageSuccess)) shouldBe true
      Right(())
    } else {
      val cause = JournalProtocolAccess.writeFailure(reply).getOrElse(fail(s"unexpected reply to a write: $reply"))
      withClue("each event fails, and is not rejected: ") {
        all(perEvent.map(JournalProtocolAccess.isWriteMessageFailure)) shouldBe true
      }
      Left(cause)
    }
  }

  private val headDisabled = Mode()
  private val hardDelete   = Mode(softDelete = false)
  private val headEnabled  = Mode(headEnabled = true)
  private val pipe         = Mode(separator = Some("|"))

  private def expectKeyConflict(result: Either[Throwable, Long], persistenceId: String, other: String): Unit =
    result match {
      case Left(conflict: JournalRowStoreException.KeyConflict) =>
        conflict.persistenceId shouldBe persistenceId
        conflict.conflictingPersistenceId shouldBe Some(other)
        conflict.getMessage should include("issues/1009")
      case other => fail(s"expected a key conflict, got $other")
    }

  "a persistence id whose journal key holds an event of another id" should {

    "fail to persist and leave the other id's events when the JournalHead is disabled" in {
      val (a, b) = collidingPair(s"${uniquePrefix("Off")}-X-", id => journalKey(headDisabled, id, 1))
      persistOk(headDisabled, a, "a1", "a2")
      expectKeyConflict(persist(headDisabled, b, "b1"), b, a)

      val recoveredA = recover(headDisabled, a)
      recoveredA.events shouldBe Vector(1L -> "a1", 2L -> "a2")
      recoveredA.lastSequenceNr shouldBe 2L
      recover(headDisabled, b).events shouldBe empty
      storedRows(journalTableName, b) shouldBe empty
    }

    "leave no event of a persistAll whose first event conflicts, so a restart replays none of it" in {
      val (a, b) = collidingPair(s"${uniquePrefix("Atomic")}-X-", id => journalKey(headDisabled, id, 1))
      persistOk(headDisabled, a, "a1")
      expectKeyConflict(persist(headDisabled, b, "b1", "b2", "b3"), b, a)

      storedRows(journalTableName, b) shouldBe empty
      val recoveredB = recover(headDisabled, b)
      recoveredB.events shouldBe empty
      recoveredB.lastSequenceNr shouldBe 0L
      recover(headDisabled, a).events shouldBe Vector(1L -> "a1")
    }

    "leave no event of a persistAll longer than batch-write-item-limit whose later event conflicts" in {
      val (a, b) = collidingPair(s"${uniquePrefix("Long")}-X-", id => journalKey(headDisabled, id, 1))
      persistOk(headDisabled, a, (1 to 26).map(n => s"a$n"): _*)
      commandOk(hardDelete, a, DeleteTo(25)) // a keeps only sequence number 26, which b reaches in its second group
      expectKeyConflict(persist(headDisabled, b, (1 to 30).map(n => s"b$n"): _*), b, a)

      storedRows(journalTableName, b) shouldBe empty
      val recoveredB = recover(headDisabled, b)
      recoveredB.events shouldBe empty
      recoveredB.lastSequenceNr shouldBe 0L
      recover(headDisabled, a).events shouldBe Vector(26L -> "a26")
    }

    "fail to persist with the separator '|', which shares a key with a single separator" in {
      val (a, b) = collidingPair(s"${uniquePrefix("Account")}|", id => journalKey(pipe, id, 1))
      persistOk(pipe, a, "a1")
      expectKeyConflict(persist(pipe, b, "b1"), b, a)
      recover(pipe, a).events shouldBe Vector(1L -> "a1")
    }

    "keep failing with DuplicateJournalEventsException when the JournalHead is enabled" in {
      val (a, b) = collidingPair(s"${uniquePrefix("On")}-X-", id => journalKey(headEnabled, id, 1))
      persistOk(headEnabled, a, "a1")
      persist(headEnabled, b, "b1").left.toOption.get shouldBe an[DuplicateJournalEventsException]
      recover(headEnabled, a).events shouldBe Vector(1L -> "a1")
      headSequenceNr(a) shouldBe Some(1L)
      headSequenceNr(b) shouldBe None
    }

    "not change the other id's event by an in-place update" in {
      val (a, b) = collidingPair(s"${uniquePrefix("Update")}-X-", id => journalKey(headDisabled, id, 1))
      persistOk(headDisabled, a, "a1")
      updateEvent(headDisabled, b, 1, "b1-updated").isLeft shouldBe true
      recover(headDisabled, a).events shouldBe Vector(1L -> "a1")
    }

    "not delete the other id's event through the journal row driver" in {
      val (a, b) = collidingPair(s"${uniquePrefix("Delete")}-X-", id => journalKey(headDisabled, id, 1))
      persistOk(headDisabled, a, "a1")
      val driver                    = context(headDisabled)._1.journalRowWriteDriver
      implicit val sys: ActorSystem = system(headDisabled)
      val eventOfB                  = PersistenceIdWithSeqNr(PersistenceId(b), SequenceNumber(1))
      Await.result(Source.single(eventOfB).via(driver.singleDeleteJournalRowFlow).runWith(Sink.last), timeout)
      Await.result(
        Source
          .single(Seq(eventOfB, eventOfB.copy(sequenceNumber = SequenceNumber(2))))
          .via(driver.multiDeleteJournalRowsFlow)
          .runWith(Sink.last),
        timeout
      )
      recover(headDisabled, a).events shouldBe Vector(1L -> "a1")
    }
  }

  "a persistence id whose snapshot key holds a snapshot of another id" should {

    "fail to save it and leave the other id's snapshot" in {
      val (a, b) = collidingPair(s"${uniquePrefix("Snap")}-X-", id => snapshotKey(headDisabled, id, 1))
      Seq(a, b).foreach(id => persistOk(headDisabled, id, s"$id-e1"))
      commandOk(headDisabled, a, Snap(s"snapshot-of-$a"))

      command(headDisabled, b, Snap(s"snapshot-of-$b")) match {
        case Left(conflict: SnapshotStoreException.KeyConflict) =>
          conflict.persistenceId shouldBe b
          conflict.conflictingPersistenceId shouldBe Some(a)
        case other => fail(s"expected a key conflict, got $other")
      }
      recover(headDisabled, a).snapshot shouldBe Some(1L -> s"snapshot-of-$a")
      val recoveredB = recover(headDisabled, b)
      recoveredB.snapshot shouldBe None
      recoveredB.events shouldBe Vector(1L -> s"$b-e1")
    }

    "save it again at the same sequence number when it is its own" in {
      val id = s"${uniquePrefix("SnapAgain")}-X-1"
      persistOk(headDisabled, id, "e1")
      commandOk(headDisabled, id, Snap("first"))
      commandOk(headDisabled, id, Snap("second"))
      recover(headDisabled, id).snapshot shouldBe Some(1L -> "second")
    }
  }

  "a write that repeats a sequence number the same id has already stored (#1026)" should {

    "fail with DuplicateJournalEventsException and keep the stored event when the JournalHead is disabled" in {
      val id = s"${uniquePrefix("Repeat")}-1"
      persistOk(headDisabled, id, "e1", "e2")

      writeAtomically(headDisabled, id, 2L -> "e2-of-a-stale-recovery") match {
        case Left(duplicate: DuplicateJournalEventsException) =>
          duplicate.persistenceId shouldBe id
          duplicate.sequenceNrs shouldBe Seq(2L)
        case other => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      val recovered = recover(headDisabled, id)
      recovered.events shouldBe Vector(1L -> "e1", 2L -> "e2")
      recovered.lastSequenceNr shouldBe 2L
    }

    "leave none of the events of a persistAll whose first event repeats a stored one" in {
      val id = s"${uniquePrefix("RepeatAll")}-1"
      persistOk(headDisabled, id, "e1", "e2")

      writeAtomically(headDisabled, id, 2L -> "x2", 3L -> "x3", 4L -> "x4") match {
        case Left(duplicate: DuplicateJournalEventsException) => duplicate.sequenceNrs shouldBe Seq(2L)
        case other => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      storedRows(journalTableName, id).map(_.sequenceNr) shouldBe Vector(1L, 2L)
      val recovered = recover(headDisabled, id)
      recovered.events shouldBe Vector(1L -> "e1", 2L -> "e2")
      recovered.lastSequenceNr shouldBe 2L
    }

    /** One `WriteMessages` with two `AtomicWrite`s: the first repeats the stored sequence number 2, and the second goes
      * to the empty key of sequence number 3. The design writes all the AtomicWrites of one call in one `writeRows`
      * (a-3), so the call fails as a whole, every event of it fails, and the row of 3 is undone. main replaces 2 and
      * succeeds; with the new condition alone, the AtomicWrites still go to separate writes, the first fails, and the
      * row of 3 stays.
      *
      * Quint: `partialCallNewOnTest` (and `partialCallOldTest`, `partialCallCondOnlyTest`), invariants
      * `noLeftoverAfterFailedCall`, `noLaterNumberAfterReject`, and `noOverwrite`.
      */
    "fail as a whole and leave no event of a later AtomicWrite of the same call" in {
      val id = s"${uniquePrefix("RepeatPartial")}-1"
      persistOk(headDisabled, id, "e1", "e2")

      writeMessages(headDisabled, id, Seq(Seq(2L -> "x2"), Seq(3L -> "x3"))) match {
        case Left(duplicate: DuplicateJournalEventsException) => duplicate.sequenceNrs shouldBe Seq(2L)
        case other => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      Thread.sleep(1000) // a PutItem of 3 that the call did not wait for would land by now
      storedRows(journalTableName, id).map(_.sequenceNr) shouldBe Vector(1L, 2L)
      val recovered = recover(headDisabled, id)
      recovered.events shouldBe Vector(1L -> "e1", 2L -> "e2")
      recovered.lastSequenceNr shouldBe 2L
    }

    "fail with DuplicateJournalEventsException and keep a soft deleted event" in {
      val id = s"${uniquePrefix("RepeatDeleted")}-1"
      persistOk(headDisabled, id, "e1", "e2")
      commandOk(headDisabled, id, DeleteTo(1))

      writeAtomically(headDisabled, id, 1L -> "x1") match {
        case Left(duplicate: DuplicateJournalEventsException) => duplicate.sequenceNrs shouldBe Seq(1L)
        case other => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      storedRows(journalTableName, id) shouldBe Vector(
        StoredRow(id, 1L, Some(true)),
        StoredRow(id, 2L, Some(false))
      )
      recover(headDisabled, id).events shouldBe Vector(2L -> "e2")
    }
  }

  "a persistence id without a conflict" should {

    "write, replay, update, and delete its events as before" in {
      val id = s"${uniquePrefix("Plain")}-1"
      persistOk(headDisabled, id, (1 to 30).map(n => s"e$n"): _*)
      recover(headDisabled, id).lastSequenceNr shouldBe 30L
      updateEvent(headDisabled, id, 30, "e30-updated").isRight shouldBe true
      commandOk(headDisabled, id, DeleteTo(10)) // soft delete rewrites the rows of the same id
      val afterSoft = recover(headDisabled, id)
      afterSoft.events.map(_._1) shouldBe (11L to 30L).toVector
      afterSoft.events.last shouldBe (30L -> "e30-updated")
      storedRows(journalTableName, id).count(_.deleted.contains(true)) shouldBe 10
      commandOk(hardDelete, id, DeleteTo(20))
      val afterHard = recover(hardDelete, id)
      afterHard.events.map(_._1) shouldBe (21L to 30L).toVector
      afterHard.lastSequenceNr shouldBe 30L
    }
  }

  "the default key resolvers, named explicitly," should {

    "give the keys of 1.3.0, and fail where 1.3.0 failed" in {
      val alphabet = Seq("a", "b", "-", "|", ".")
      val ids = (1 to 3).flatMap(n =>
        Seq
          .fill(n)(alphabet).foldLeft(Seq(""))((acc, cs) =>
            for {
              a <- acc
              c <- cs
            } yield a + c
          )
      )
      Seq(headDisabled -> "-", pipe -> "|", Mode(separator = Some(".")) -> ".").foreach { case (mode, separator) =>
        ids.foreach { id =>
          def expected(shardCount: Int) =
            Try((BeforeKeyFix.partitionKey(id, separator, shardCount), BeforeKeyFix.sortKey(id, 7, separator))).toOption
          withClue(s"journal id=[$id] separator=[$separator]: ") {
            Try(journalKey(mode, id, 7)).toOption shouldBe expected(context(mode)._1.pluginConfig.shardCount)
          }
          withClue(s"snapshot id=[$id] separator=[$separator]: ") {
            Try(snapshotKey(mode, id, 7)).toOption shouldBe expected(context(mode)._2.pluginConfig.shardCount)
          }
        }
      }
    }
  }
}
