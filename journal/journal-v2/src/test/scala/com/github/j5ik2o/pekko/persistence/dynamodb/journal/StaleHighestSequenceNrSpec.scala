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

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.{ ActorRef, ActorSystem, Props }
import org.apache.pekko.persistence.{ PersistentActor, RecoveryCompleted }
import org.apache.pekko.persistence.dynamodbtest.JournalProtocolAccess
import org.apache.pekko.stream.scaladsl.{ Flow, Source }
import org.apache.pekko.testkit.TestProbe
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.{ JournalRowWriteDriver, PersistenceIdWithSeqNr }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.v2.V2JournalRowWriteDriverFactory
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.{
  DuplicateJournalEventsException,
  JournalHeadWriteRequest
}
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ConfigHelper, DockerAssignedPort, DynamoDBContainerHelper }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Await
import scala.concurrent.duration._

object StaleHighestSequenceNrSpec extends DockerAssignedPort {

  /** The persistence ids whose highest sequence number `StaleHighestDriverWrapper` reports, and the value it reports
    * instead of the one that the persistence-id index gives.
    */
  val staleHighest: ConcurrentHashMap[String, java.lang.Long] = new ConcurrentHashMap()

  /** How many reads of the highest sequence number the wrapper replaced. */
  val staleReads: AtomicInteger = new AtomicInteger(0)

  final case class Persist(payload: String)
  case object Stop

  final case class Recovered(events: Vector[(Long, String)], lastSequenceNr: Long)
  final case class Persisted(sequenceNr: Long)
  final case class PersistFailed(cause: Throwable, sequenceNr: Long)
  final case class PersistRejected(cause: Throwable, sequenceNr: Long)

  class Writer(val persistenceId: String, probe: ActorRef) extends PersistentActor {
    private var events: Vector[(Long, String)] = Vector.empty

    override def receiveRecover: Receive = {
      case event: String     => events :+= (lastSequenceNr -> event)
      case RecoveryCompleted => probe ! Recovered(events, lastSequenceNr)
    }

    override def receiveCommand: Receive = {
      case Persist(payload) => persist(payload)(_ => probe ! Persisted(lastSequenceNr))
      case Stop             => context.stop(self)
    }

    override protected def onPersistFailure(cause: Throwable, event: Any, seqNr: Long): Unit = {
      probe ! PersistFailed(cause, seqNr)
      super.onPersistFailure(cause, event, seqNr)
    }

    override protected def onPersistRejected(cause: Throwable, event: Any, seqNr: Long): Unit = {
      probe ! PersistRejected(cause, seqNr)
      super.onPersistRejected(cause, event, seqNr)
    }
  }
}

/** Wraps the v2 driver of the plugin and replaces only the read of the highest sequence number through the
  * persistence-id index (GSI), for the ids listed in `StaleHighestSequenceNrSpec.staleHighest`. DynamoDB Local cannot
  * delay the index, so this stands for an index that lags behind the table (after a key migration, or after a write on
  * another node) and for a DAX query cache that keeps an old result. The replay, the writes, and the JournalHead read
  * go to the real driver.
  */
final class StaleHighestDriverWrapper(pluginContext: JournalPluginContext) extends JournalRowWriteDriver {
  import StaleHighestSequenceNrSpec.{ staleHighest, staleReads }

  private val underlying: JournalRowWriteDriver = new V2JournalRowWriteDriverFactory(pluginContext).create

  override def system: ActorSystem = underlying.system

  override def dispose(): Unit = underlying.dispose()

  override def getJournalRows(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber,
      deleted: Boolean
  ): Source[Seq[JournalRow], NotUsed] = underlying.getJournalRows(persistenceId, toSequenceNr, deleted)

  override def getJournalRows(
      persistenceId: PersistenceId,
      fromSequenceNr: SequenceNumber,
      toSequenceNr: SequenceNumber,
      max: Long,
      deleted: Option[Boolean]
  ): Source[JournalRow, NotUsed] = underlying.getJournalRows(persistenceId, fromSequenceNr, toSequenceNr, max, deleted)

  override def highestSequenceNr(
      persistenceId: PersistenceId,
      fromSequenceNr: Option[SequenceNumber],
      deleted: Option[Boolean]
  ): Source[Option[Long], NotUsed] = {
    val real = underlying.highestSequenceNr(persistenceId, fromSequenceNr, deleted)
    Option(staleHighest.get(persistenceId.asString)) match {
      case Some(stale) =>
        real.map { _ =>
          staleReads.incrementAndGet()
          Some(stale.longValue())
        }
      case None => real
    }
  }

  override def singlePutJournalRowFlow: Flow[JournalRow, Long, NotUsed] = underlying.singlePutJournalRowFlow

  override def multiPutJournalRowsFlow: Flow[Seq[JournalRow], Long, NotUsed] = underlying.multiPutJournalRowsFlow

  override def putJournalRowsWithHeadFlow: Flow[JournalHeadWriteRequest, Long, NotUsed] =
    underlying.putJournalRowsWithHeadFlow

  override def updateMessage(journalRow: JournalRow): Source[Unit, NotUsed] = underlying.updateMessage(journalRow)

  override def headSequenceNr(persistenceId: PersistenceId): Source[Option[Long], NotUsed] =
    underlying.headSequenceNr(persistenceId)

  override def singleDeleteJournalRowFlow: Flow[PersistenceIdWithSeqNr, Long, NotUsed] =
    underlying.singleDeleteJournalRowFlow

  override def multiDeleteJournalRowsFlow: Flow[Seq[PersistenceIdWithSeqNr], Long, NotUsed] =
    underlying.multiDeleteJournalRowsFlow
}

/** Issue #1026: with the JournalHead disabled (the default), the recovery reads the highest sequence number from the
  * persistence-id index, which is eventually consistent. When the index has not shown the last events yet, the actor
  * writes a sequence number that the table already holds. The write must fail with `DuplicateJournalEventsException`
  * through `onPersistFailure` and keep the stored event, instead of replacing it.
  *
  * Two ActorSystems on the same DynamoDB Local stand for two nodes. `StaleHighestDriverWrapper` makes the index stale
  * on node B only for the ids that a test lists. The Quint model of the design is
  * `specs/journal-write-condition/journalWrite.qnt`; each test names its scenario in `journalWrite_test.qnt` and the
  * invariants that the scenario checks.
  */
final class StaleHighestSequenceNrSpec extends AnyWordSpec with Matchers with DynamoDBContainerHelper {
  import StaleHighestSequenceNrSpec._

  override lazy val dynamoDBPort: Int      = StaleHighestSequenceNrSpec.dynamoDBPort
  override lazy val controller             = StaleHighestSequenceNrSpec.controller
  override val legacyJournalTable: Boolean = false

  private val timeout   = 60.seconds
  private val idCounter = new AtomicInteger(0)

  override def afterStartContainers(): Unit = {
    super.afterStartContainers()
    createTable()
  }

  override def beforeStopContainers(): Unit = {
    deleteTable()
    super.beforeStopContainers()
  }

  private def uniqueId(name: String): String = s"stale-$name-${idCounter.incrementAndGet()}"

  private def node(name: String, headEnabled: Boolean = false): ActorSystem =
    ActorSystem(
      s"$name-${idCounter.incrementAndGet()}",
      ConfigHelper.config(
        Some("journal-reference"),
        legacyConfigFormat = false,
        legacyJournalMode = false,
        dynamoDBHost = "localhost",
        dynamoDBPort = dynamoDBPort,
        clientVersion = ClientVersion.V2.toString,
        clientType = ClientType.Sync.toString,
        journalRowDriverWrapperClassName = Some(classOf[StaleHighestDriverWrapper].getName),
        headEnabled = headEnabled
      )
    )

  private def withNodes[T](headEnabled: Boolean = false)(body: (ActorSystem, ActorSystem) => T): T = {
    val nodeA = node("node-a", headEnabled)
    val nodeB = node("node-b", headEnabled)
    try body(nodeA, nodeB)
    finally {
      Await.result(nodeA.terminate(), timeout)
      Await.result(nodeB.terminate(), timeout)
    }
  }

  /** One incarnation of the actor of `persistenceId` on `system`: it recovers, then each payload is persisted in turn
    * until one fails. Returns the recovery and the outcome of each persist, and stops the actor.
    */
  private def incarnation(system: ActorSystem, persistenceId: String, payloads: String*): (Recovered, Vector[Any]) = {
    val probe     = TestProbe()(system)
    val writer    = system.actorOf(Props(new Writer(persistenceId, probe.ref)))
    val recovered = probe.expectMsgType[Recovered](timeout)
    val outcomes = payloads.foldLeft(Vector.empty[Any]) { (done, payload) =>
      if (done.lastOption.exists(!_.isInstanceOf[Persisted])) done
      else {
        writer.tell(Persist(payload), probe.ref)
        done :+ probe.fishForMessage(timeout) {
          case _: Persisted | _: PersistFailed | _: PersistRejected => true
          case _                                                    => false
        }
      }
    }
    val watcher = TestProbe()(system)
    watcher.watch(writer)
    writer ! Stop
    watcher.expectTerminated(writer, timeout)
    recovered -> outcomes
  }

  /** The events that a recovery without a stale index replays. */
  private def freshRecovery(system: ActorSystem, persistenceId: String): Recovered = {
    staleHighest.remove(persistenceId)
    incarnation(system, persistenceId)._1
  }

  /** Recovers on `system` while the index shows `stale` as the highest sequence number of `persistenceId`. */
  private def staleIncarnation(
      system: ActorSystem,
      persistenceId: String,
      stale: Long,
      payloads: String*
  ): (Recovered, Vector[Any]) = {
    staleHighest.put(persistenceId, stale)
    val readsBefore = staleReads.get()
    try {
      val (recovered, outcomes) = incarnation(system, persistenceId, payloads: _*)
      withClue("the wrapper replaced the read of the highest sequence number: ") {
        staleReads.get() should be > readsBefore
        recovered.lastSequenceNr shouldBe stale
      }
      recovered -> outcomes
    } finally staleHighest.remove(persistenceId)
  }

  private def expectDuplicateAt(outcome: Any, sequenceNr: Long, persistenceId: String): Unit =
    outcome match {
      case PersistFailed(duplicate: DuplicateJournalEventsException, failedAt) =>
        failedAt shouldBe sequenceNr
        duplicate.persistenceId shouldBe persistenceId
        duplicate.sequenceNrs shouldBe Seq(sequenceNr)
      case other =>
        fail(
          s"expected onPersistFailure with DuplicateJournalEventsException at $sequenceNr, got $other " +
          "(Persisted means the event under that sequence number was replaced)"
        )
    }

  private def events(range: Range): Vector[(Long, String)] = range.map(i => i.toLong -> s"e$i").toVector

  "a write after a recovery that read a stale highest sequence number from the index" should {

    /** The reproduction of 2026-11-28 (the TCK check of v1.0.60 and main, section 3): node A writes e1..e10, node B
      * reads 9 as the highest sequence number and persists at 10. main replaces e10, so this test fails on main at
      * `expectDuplicateAt` with `Persisted(10)`.
      *
      * Quint: `staleReadNewOnTest` (and `staleReadOldTest` and `staleReadNewOffTest` for main), invariants
      * `noOverwrite` and `noLossAcked`.
      */
    "fail with DuplicateJournalEventsException through onPersistFailure and keep the stored event" in {
      withNodes() { (nodeA, nodeB) =>
        val id = uniqueId("repro")
        incarnation(nodeA, id, (1 to 10).map(i => s"e$i"): _*)._2 shouldBe (1 to 10).map(i => Persisted(i.toLong))

        val (recovered, outcomes) = staleIncarnation(nodeB, id, stale = 9L, "X-after-stale-recovery")
        recovered.events shouldBe events(1 to 9)
        expectDuplicateAt(outcomes.head, 10L, id)

        val fresh = freshRecovery(nodeB, id)
        fresh.events shouldBe events(1 to 10)
        fresh.lastSequenceNr shouldBe 10L
      }
    }

    /** A DAX query cache keeps returning the same old result until its TTL, and so does a lagging index: every recovery
      * in that time reads the same stale number. Each of them must fail and change nothing, and once the read is fresh
      * the next sequence number is written. main replaces e3 at the first persist.
      *
      * Quint: `stuckViewNewOnTest` (and `stuckViewOldTest` for main), invariants `noOverwrite`, `noLossAcked`, and
      * `rejectOnlyOnTaken`.
      */
    "fail at each recovery while the read stays stale, and write the next number once it is fresh" in {
      withNodes() { (nodeA, nodeB) =>
        val id = uniqueId("stuck")
        incarnation(nodeA, id, "e1", "e2", "e3")._2 shouldBe Vector(Persisted(1L), Persisted(2L), Persisted(3L))

        expectDuplicateAt(staleIncarnation(nodeB, id, stale = 2L, "x3-first")._2.head, 3L, id)
        expectDuplicateAt(staleIncarnation(nodeB, id, stale = 2L, "x3-second")._2.head, 3L, id)
        freshRecovery(nodeB, id).events shouldBe events(1 to 3)

        val (recovered, outcomes) = incarnation(nodeB, id, "e4")
        recovered.lastSequenceNr shouldBe 3L
        outcomes shouldBe Vector(Persisted(4L))
        freshRecovery(nodeA, id).events shouldBe events(1 to 4)
      }
    }

    /** The guard on main: with the JournalHead enabled, the recovery takes the larger of the index and the JournalHead
      * item, which is read strongly consistent, so the stale index does not lower it. The design does not change this
      * path (P13). This test passes on main.
      */
    "write the next sequence number when the JournalHead is enabled, as on main" in {
      withNodes(headEnabled = true) { (nodeA, nodeB) =>
        val id = uniqueId("head")
        incarnation(nodeA, id, (1 to 10).map(i => s"e$i"): _*)

        staleHighest.put(id, 9L)
        val (recovered, outcomes) =
          try incarnation(nodeB, id, "X-after-stale-recovery")
          finally staleHighest.remove(id)
        recovered.lastSequenceNr shouldBe 10L
        outcomes shouldBe Vector(Persisted(11L))
        freshRecovery(nodeB, id).events shouldBe events(1 to 10) :+ (11L -> "X-after-stale-recovery")
      }
    }
  }

  /** Writes `events` as one `AtomicWrite` straight to the journal of `system`: true when the journal stored it. A
    * failure must be the failure of the whole write, and of each event (`onPersistFailure`, not `onPersistRejected`).
    */
  private def writeAtomically(system: ActorSystem, persistenceId: String, events: Seq[(Long, String)]): Boolean = {
    val probe = TestProbe()(system)
    JournalProtocolAccess
      .journalOf(system)
      .tell(
        JournalProtocolAccess.writeAtomically(persistenceId, events, UUID.randomUUID().toString, probe.ref),
        probe.ref
      )
    val reply    = probe.receiveOne(timeout)
    val perEvent = events.map(_ => probe.receiveOne(timeout))
    if (reply == JournalProtocolAccess.writeSuccessful) {
      all(perEvent.map(JournalProtocolAccess.isWriteMessageSuccess)) shouldBe true
      true
    } else {
      val cause = JournalProtocolAccess.writeFailure(reply).getOrElse(fail(s"unexpected reply to a write: $reply"))
      cause shouldBe a[DuplicateJournalEventsException]
      all(perEvent.map(JournalProtocolAccess.isWriteMessageFailure)) shouldBe true
      false
    }
  }

  "two writers of one persistence id on two nodes" should {

    /** Split brain, or a handoff while the old incarnation still writes: two nodes write overlapping sequence numbers
      * of one id at the same time, A writes 3 and 4, B writes 4 and 5, each as one `AtomicWrite`. Without faults,
      * exactly one of the two keys of sequence number 4 holds a row, so exactly one write succeeds and the other fails
      * with `DuplicateJournalEventsException` and leaves none of its rows. main lets both succeed (the later PutItem of
      * 4 replaces the earlier one), so this test fails on main at the count of successes.
      *
      * Quint: `concurrentNewOnTest` (and `concurrentOldTest` for main), invariants `noDoubleAck`, `noLossAcked`, and
      * `noLeftoverAfterFailedCall`.
      */
    "let exactly one of them succeed and leave no row of the other" in {
      withNodes() { (nodeA, nodeB) =>
        (1 to 5).foreach { round =>
          val id = uniqueId(s"concurrent-$round")
          incarnation(nodeA, id, "e1", "e2")
          val ofA = Seq(3L -> s"a3-$round", 4L -> s"a4-$round")
          val ofB = Seq(4L -> s"b4-$round", 5L -> s"b5-$round")

          implicit val ec: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.global
          val writeOfA                                       = scala.concurrent.Future(writeAtomically(nodeA, id, ofA))
          val writeOfB                                       = scala.concurrent.Future(writeAtomically(nodeB, id, ofB))
          val stored = Vector(Await.result(writeOfA, timeout), Await.result(writeOfB, timeout))

          withClue(s"round $round, whether A and B succeeded: ") {
            stored.count(identity) shouldBe 1
          }
          val winner = if (stored.head) ofA else ofB
          freshRecovery(nodeA, id).events shouldBe Vector(1L -> "e1", 2L -> "e2") ++ winner
        }
      }
    }
  }
}
