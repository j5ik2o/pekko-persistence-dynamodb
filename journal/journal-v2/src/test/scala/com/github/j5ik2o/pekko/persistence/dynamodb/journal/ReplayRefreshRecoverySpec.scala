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
import org.apache.pekko.actor.{ ActorRef, ActorSystem, Props, Terminated }
import org.apache.pekko.persistence.{
  DeleteMessagesFailure,
  DeleteMessagesSuccess,
  PersistentActor,
  Recovery,
  RecoveryCompleted
}
import org.apache.pekko.persistence.dynamodbtest.JournalProtocolAccess
import org.apache.pekko.stream.scaladsl.{ Flow, Source }
import org.apache.pekko.testkit.TestProbe
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.{ JournalRowWriteDriver, PersistenceIdWithSeqNr }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.v2.V2JournalRowWriteDriverFactory
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.JournalHeadWriteRequest
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ConfigHelper, DockerAssignedPort, DynamoDBContainerHelper }
import com.typesafe.config.{ Config, ConfigFactory }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ ConcurrentHashMap, ConcurrentLinkedQueue }
import java.util.concurrent.atomic.AtomicInteger
import scala.annotation.nowarn
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

object ReplayRefreshRecoverySpec extends DockerAssignedPort {

  final case class Actor(ref: ActorRef, probe: TestProbe)

  final case class Persist(payload: String)
  case object PersistUnserializable
  final case class DeleteTo(sequenceNr: Long)

  final case class Recovered(events: Vector[(Long, String)], lastSequenceNr: Long)
  final case class Persisted(sequenceNr: Long)
  final case class Rejected(sequenceNr: Long)
  final case class Deleted(sequenceNr: Long)
  final case class Failed(cause: Throwable)
  case object RecoveryFailed

  /** An event that no serializer takes, so the journal rejects the write and the actor goes on (design 5.3, M1). */
  final class Unserializable

  class Recorder(val persistenceId: String, probe: ActorRef, override val recovery: Recovery) extends PersistentActor {
    private var events: Vector[(Long, String)] = Vector.empty

    override def receiveRecover: Receive = {
      case event: String     => events :+= (lastSequenceNr -> event)
      case RecoveryCompleted => probe ! Recovered(events, lastSequenceNr)
    }

    override def receiveCommand: Receive = {
      case Persist(payload)             => persist(payload)(_ => probe ! Persisted(lastSequenceNr))
      case PersistUnserializable        => persist(new Unserializable)(_ => ())
      case DeleteTo(sequenceNr)         => deleteMessages(sequenceNr)
      case DeleteMessagesSuccess(to)    => probe ! Deleted(to)
      case DeleteMessagesFailure(ex, _) => probe ! Failed(ex)
    }

    override protected def onRecoveryFailure(cause: Throwable, event: Option[Any]): Unit = {
      probe ! RecoveryFailed
      super.onRecoveryFailure(cause, event)
    }

    override protected def onPersistRejected(cause: Throwable, event: Any, seqNr: Long): Unit = {
      probe ! Rejected(seqNr)
      super.onPersistRejected(cause, event, seqNr)
    }

    override protected def onPersistFailure(cause: Throwable, event: Any, seqNr: Long): Unit = {
      probe ! Failed(cause)
      super.onPersistFailure(cause, event, seqNr)
    }
  }

  /** Hides from the replay index reads of one persistence id the rows from `from` on, for the next `reads` reads. */
  final case class Lag(from: Long, reads: AtomicInteger)

  val lags: ConcurrentHashMap[String, Lag] = new ConcurrentHashMap()

  /** The replay index reads of each persistence id through `LaggingIndexDriverWrapper`: the `deleted` argument. */
  val indexReads: ConcurrentHashMap[String, ConcurrentLinkedQueue[Option[Boolean]]] = new ConcurrentHashMap()

  def readsOf(persistenceId: String): Vector[Option[Boolean]] =
    Option(indexReads.get(persistenceId)).fold(Vector.empty[Option[Boolean]])(_.asScala.toVector)
}

/** The v2 driver of the plugin with a lagging persistence-id index: DynamoDB Local cannot delay its index, so the
  * replay reads of the ids in `ReplayRefreshRecoverySpec.lags` do not show the tail. The wrapper has no strong reads of
  * its own; the plugin reads the table with the driver that the factory made (design 5.4.1, rule 8).
  */
@nowarn("cat=deprecation")
final class LaggingIndexDriverWrapper(pluginContext: JournalPluginContext) extends JournalRowWriteDriver {
  import ReplayRefreshRecoverySpec.{ indexReads, lags }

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
  ): Source[JournalRow, NotUsed] =
    Source
      .lazySource { () =>
        val id = persistenceId.asString
        indexReads.computeIfAbsent(id, _ => new ConcurrentLinkedQueue[Option[Boolean]]()).add(deleted)
        val hiddenFrom = Option(lags.get(id)).filter(_.reads.getAndDecrement() > 0).map(_.from)
        underlying
          .getJournalRows(persistenceId, fromSequenceNr, toSequenceNr, max, deleted)
          .filter(row => hiddenFrom.forall(row.sequenceNumber.value < _))
      }.mapMaterializedValue(_ => NotUsed)

  override def highestSequenceNr(
      persistenceId: PersistenceId,
      fromSequenceNr: Option[SequenceNumber],
      deleted: Option[Boolean]
  ): Source[Option[Long], NotUsed] = underlying.highestSequenceNr(persistenceId, fromSequenceNr, deleted)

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

/** Stage 4 of PPD 2.0.0 (design 5.3 to 5.4.1): with `replay-batch-refresh-interval` set, a recovery whose end points at
  * no live row (every event soft deleted, a number that was never written) never finished, and a recovery that waits
  * for a lagging index had no bound. Each recovery here ends within 10 seconds with the right events.
  */
final class ReplayRefreshRecoverySpec extends AnyFreeSpec with Matchers with DynamoDBContainerHelper {
  import ReplayRefreshRecoverySpec._

  override lazy val dynamoDBPort: Int      = ReplayRefreshRecoverySpec.dynamoDBPort
  override lazy val controller             = ReplayRefreshRecoverySpec.controller
  override val legacyJournalTable: Boolean = false

  /** The bound of one recovery. */
  private val recoveryBound = 10.seconds
  private val timeout       = 60.seconds
  private val idCounter     = new AtomicInteger(0)

  override def afterStartContainers(): Unit = {
    super.afterStartContainers()
    createTable()
  }

  override def beforeStopContainers(): Unit = {
    deleteTable()
    super.beforeStopContainers()
  }

  /** @param legacyResolvers
    *   write the keys of 1.3.0 (`BeforeKeyFix`)
    * @param plainTextResolvers
    *   write the new keys, so that the rows of 1.3.0 are legacy rows
    */
  private def config(
      refresh: Boolean = true,
      wrapper: Boolean = false,
      countRequests: Boolean = false,
      legacyResolvers: Boolean = false,
      plainTextResolvers: Boolean = false,
      settings: String = ""
  ): Config = {
    val resolvers =
      if (legacyResolvers)
        s"""
           |j5ik2o.dynamo-db-journal.partition-key-resolver-class-name = "${classOf[
            BeforeKeyFix.JournalPartitionKeyResolver
          ].getName}"
           |j5ik2o.dynamo-db-journal.sort-key-resolver-class-name = "${classOf[
            BeforeKeyFix.JournalSortKeyResolver
          ].getName}"
           |""".stripMargin
      else if (plainTextResolvers)
        s"""
           |j5ik2o.dynamo-db-journal.partition-key-resolver-class-name = "${classOf[
            PartitionKeyResolver.PlainTextPersistenceIdBased
          ].getName}"
           |j5ik2o.dynamo-db-journal.sort-key-resolver-class-name = "${classOf[
            SortKeyResolver.PlainTextPersistenceIdWithSeqNr
          ].getName}"
           |""".stripMargin
      else ""
    val interval =
      if (refresh) "j5ik2o.dynamo-db-journal.replay-batch-refresh-interval = 100ms\n" else ""
    val counter =
      if (countRequests)
        s"""j5ik2o.dynamo-db-journal.dynamo-db-client.v2.execution-interceptor-class-names = ["${classOf[
            RequestCounter
          ].getName}"]
           |""".stripMargin
      else ""
    ConfigFactory
      .parseString(interval + resolvers + counter + settings)
      .withFallback(
        ConfigHelper.config(
          Some("journal-reference"),
          legacyConfigFormat = false,
          legacyJournalMode = false,
          dynamoDBHost = "localhost",
          dynamoDBPort = dynamoDBPort,
          clientVersion = ClientVersion.V2.toString,
          clientType = ClientType.Sync.toString,
          journalRowDriverWrapperClassName = if (wrapper) Some(classOf[LaggingIndexDriverWrapper].getName) else None
        )
      )
  }

  private def withSystem[A](config: Config)(body: ActorSystem => A): A = {
    val system = ActorSystem(s"replay-refresh-${idCounter.incrementAndGet()}", config)
    try body(system)
    finally {
      Await.result(system.terminate(), timeout)
      ()
    }
  }

  private def uniqueId(name: String): String = s"refresh-$name-${idCounter.incrementAndGet()}"

  private def start(system: ActorSystem, persistenceId: String, recovery: Recovery = Recovery()): Actor = {
    val probe = TestProbe()(system)
    Actor(system.actorOf(Props(new Recorder(persistenceId, probe.ref, recovery))), probe)
  }

  private def stop(system: ActorSystem, actor: Actor): Unit = {
    val watcher = TestProbe()(system)
    watcher.watch(actor.ref)
    system.stop(actor.ref)
    watcher.expectMsgType[Terminated](timeout)
    ()
  }

  /** Recovers the actor and stops it; the recovery must end within `recoveryBound`. */
  private def recover(
      system: ActorSystem,
      persistenceId: String,
      recoverTo: Long = Long.MaxValue,
      replayMax: Long = Long.MaxValue
  ): Recovered = {
    val actor     = start(system, persistenceId, Recovery(toSequenceNr = recoverTo, replayMax = replayMax))
    val recovered = actor.probe.expectMsgType[Recovered](recoveryBound)
    stop(system, actor)
    recovered
  }

  /** Recovers the actor, writes each command, and stops it. `Persist` answers `Persisted`, `PersistUnserializable`
    * answers `Rejected`, and `DeleteTo` answers `Deleted`.
    */
  private def write(system: ActorSystem, persistenceId: String, commands: Any*): Vector[Any] = {
    val actor = start(system, persistenceId)
    actor.probe.expectMsgType[Recovered](timeout)
    val replies = commands.toVector.map { command =>
      actor.ref.tell(command, actor.probe.ref)
      actor.probe.expectMsgPF(timeout) { case reply @ (_: Persisted | _: Rejected | _: Deleted) =>
        reply
      }
    }
    stop(system, actor)
    replies
  }

  private def persists(range: Range): Seq[Any] = range.map(i => Persist(s"e$i"))

  private def events(numbers: Long*): Vector[(Long, String)] = numbers.toVector.map(n => n -> s"e$n")

  "with replay-batch-refresh-interval = 100ms" - {

    "G2: a recovery after soft delete removed every event ends with no event, and the next write follows" in {
      val id = uniqueId("g2")
      withSystem(config()) { system =>
        write(system, id, persists(1 to 5) :+ DeleteTo(5L): _*)

        recover(system, id) shouldBe Recovered(Vector.empty, 5L)
        write(system, id, Persist("e6")) shouldBe Vector(Persisted(6L))
        recover(system, id) shouldBe Recovered(events(6L), 6L)
      }
    }

    "G3: a recovery with toSequenceNr at a number that was never written ends with the events before it" in {
      val id = uniqueId("g3")
      withSystem(config()) { system =>
        write(system, id, (persists(1 to 3) :+ PersistUnserializable) ++ persists(5 to 6): _*) shouldBe
        Vector(Persisted(1L), Persisted(2L), Persisted(3L), Rejected(4L), Persisted(5L), Persisted(6L))

        recover(system, id, recoverTo = 4L).events shouldBe events(1L, 2L, 3L)
      }
    }

    "M1: a recovery after a rejected write in the middle, and after one at the end, ends with every event" in {
      val middle = uniqueId("m1-middle")
      val last   = uniqueId("m1-last")
      withSystem(config()) { system =>
        write(system, middle, (persists(1 to 3) :+ PersistUnserializable) ++ persists(5 to 6): _*)
        recover(system, middle).events shouldBe events(1L, 2L, 3L, 5L, 6L)
        recover(system, middle, recoverTo = 5L).events shouldBe events(1L, 2L, 3L, 5L)

        write(system, last, persists(1 to 3) :+ PersistUnserializable: _*)
        recover(system, last) shouldBe Recovered(events(1L, 2L, 3L), 3L)
        recover(system, last, recoverTo = 4L).events shouldBe events(1L, 2L, 3L)
      }
    }

    "a recovery with toSequenceNr inside a soft deleted prefix ends with no event" in {
      val id = uniqueId("deleted-bound")
      withSystem(config()) { system =>
        write(system, id, persists(1 to 6) :+ DeleteTo(4L): _*)

        recover(system, id, recoverTo = 2L).events shouldBe empty
        recover(system, id).events shouldBe events(5L, 6L)
      }
    }

    "with replay-batch-size = 3 and replay-batch-refresh-interval = 100ms (windowed replay x refresh 4 scenarios)" - {
      val windowedSoft =
        """j5ik2o.dynamo-db-journal.replay-batch-size = 3
          |j5ik2o.dynamo-db-journal.soft-delete = true
          |""".stripMargin
      val windowedHard =
        """j5ik2o.dynamo-db-journal.replay-batch-size = 3
          |j5ik2o.dynamo-db-journal.soft-delete = false
          |""".stripMargin

      "recovers events 5..10 after soft-deleting the first 4 of 10 events" in {
        val id = uniqueId("win-prefix-soft")
        withSystem(config(settings = windowedSoft)) { system =>
          write(system, id, persists(1 to 10) :+ DeleteTo(4L): _*)
          recover(system, id) shouldBe Recovered(events(5L, 6L, 7L, 8L, 9L, 10L), 10L)
        }
      }

      "recovers events 5..10 after hard-deleting the first 4 of 10 events" in {
        val id = uniqueId("win-prefix-hard")
        withSystem(config(settings = windowedHard)) { system =>
          write(system, id, persists(1 to 10) :+ DeleteTo(4L): _*)
          recover(system, id) shouldBe Recovered(events(5L, 6L, 7L, 8L, 9L, 10L), 10L)
        }
      }

      "recovers all 10 events when nothing is deleted" in {
        val id = uniqueId("win-all-live")
        withSystem(config(settings = windowedSoft)) { system =>
          write(system, id, persists(1 to 10): _*)
          recover(system, id) shouldBe Recovered(events(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L), 10L)
        }
      }

      "recovers empty with lastSequenceNr = 10 after deleting all 10 events (soft and hard)" in {
        val softId = uniqueId("win-all-soft")
        withSystem(config(settings = windowedSoft)) { system =>
          write(system, softId, persists(1 to 10) :+ DeleteTo(10L): _*)
          recover(system, softId) shouldBe Recovered(Vector.empty, 10L)
        }

        val hardId = uniqueId("win-all-hard")
        withSystem(config(settings = windowedHard)) { system =>
          write(system, hardId, persists(1 to 10) :+ DeleteTo(10L): _*)
          recover(system, hardId) shouldBe Recovered(Vector.empty, 10L)
        }
      }
    }

    "a table that holds rows of 1.3.0 under legacy keys" - {
      "G2 and G3 end in the same way as on the new keys" in {
        val all  = "legacy-all-" + uniqueId("x")
        val hole = "legacy-hole-" + uniqueId("x")
        withSystem(config(legacyResolvers = true)) { system =>
          write(system, all, persists(1 to 3): _*)
          write(system, hole, persists(1 to 3): _*)
        }
        withSystem(config(plainTextResolvers = true)) { system =>
          recover(system, all) shouldBe Recovered(events(1L, 2L, 3L), 3L)
          write(system, all, persists(4 to 5) :+ DeleteTo(5L): _*)
          recover(system, all) shouldBe Recovered(Vector.empty, 5L)

          write(system, hole, Persist("e4"), PersistUnserializable, Persist("e6")) shouldBe
          Vector(Persisted(4L), Rejected(5L), Persisted(6L))
          recover(system, hole, recoverTo = 5L).events shouldBe events(1L, 2L, 3L, 4L)
          recover(system, hole).events shouldBe events(1L, 2L, 3L, 4L, 6L)
        }
      }

      "a lagging row under a legacy key is waited for and delivered" in {
        val id = "legacy-lag-" + uniqueId("x")
        withSystem(config(legacyResolvers = true)) { system =>
          write(system, id, persists(1 to 4): _*)
        }
        withSystem(config(wrapper = true, countRequests = true, plainTextResolvers = true)) { system =>
          lags.put(id, Lag(3L, new AtomicInteger(4)))
          val (recovered, requests) = RequestCounter.during(recover(system, id))
          recovered shouldBe Recovered(events(1L, 2L, 3L, 4L), 4L)
          withClue(s"the requests of the recovery $requests: ") {
            requests.getOrElse("GetItem", 0L) should be >= 1L
          }
        }
      }
    }

    "a wrapper of a driver that has no strong reads (M7)" - {
      "starts, waits for a lagging tail, and recovers; the strong reads go to DynamoDB, not through the wrapper" in {
        val id = uniqueId("wrapper-lag")
        withSystem(config(wrapper = true, countRequests = true)) { system =>
          write(system, id, persists(1 to 5): _*)
          lags.put(id, Lag(4L, new AtomicInteger(3)))

          val (recovered, requests) = RequestCounter.during(recover(system, id))

          recovered shouldBe Recovered(events(1L, 2L, 3L, 4L, 5L), 5L)
          withClue(s"the requests of the recovery $requests: ") {
            requests.getOrElse("GetItem", 0L) should be >= 1L
          }
        }
      }

      "ends after every event was soft deleted" in {
        val id = uniqueId("wrapper-g2")
        withSystem(config(wrapper = true)) { system =>
          write(system, id, persists(1 to 3) :+ DeleteTo(3L): _*)
          recover(system, id) shouldBe Recovered(Vector.empty, 3L)
        }
      }
    }

    "a recovery that reaches replayMax skips strong reads of the lagging tail" in {
      val id = uniqueId("replay-max")
      withSystem(config(wrapper = true, countRequests = true)) { system =>
        write(system, id, persists(1 to 5): _*)
        lags.put(id, Lag(4L, new AtomicInteger(Int.MaxValue)))

        val (recovered, requests) = RequestCounter.during(recover(system, id, replayMax = 3L))
        recovered.events shouldBe events(1L, 2L, 3L)
        requests.getOrElse("Query", 0L) should be > 0L
        requests.getOrElse("GetItem", 0L) shouldBe 0L
      }
    }

    "a lag that never ends (M2)" - {
      val shortTimeout = "j5ik2o.dynamo-db-journal.recovery-event-timeout = 2s\n"

      "fails the replay after recovery-event-timeout, and the index is not read any more" in {
        val id = uniqueId("never-direct")
        withSystem(config(wrapper = true, settings = shortTimeout)) { system =>
          write(system, id, persists(1 to 5): _*)
          lags.put(id, Lag(4L, new AtomicInteger(Int.MaxValue)))
          val probe   = TestProbe()(system)
          val journal = JournalProtocolAccess.journalOf(system)
          val started = System.nanoTime()
          journal.tell(JournalProtocolAccess.replay(id, probe.ref), probe.ref)

          val reply = probe.fishForMessage(15.seconds) { case message =>
            JournalProtocolAccess.replayFailure(message).isDefined ||
            JournalProtocolAccess.recoverySuccess(5L) == message
          }

          val cause = JournalProtocolAccess.replayFailure(reply).getOrElse(fail(s"expected replay failure, got $reply"))
          cause.getMessage should include("recovery-event-timeout")
          (System.nanoTime() - started).nanos should be >= 2.seconds
          Thread.sleep(500)
          val after = readsOf(id).size
          Thread.sleep(1500)
          readsOf(id).size shouldBe after
        }
      }

      "stops the actor, and the journal does not go on reading the index" in {
        val id = uniqueId("never-actor")
        withSystem(config(wrapper = true, settings = shortTimeout)) { system =>
          write(system, id, persists(1 to 5): _*)
          lags.put(id, Lag(4L, new AtomicInteger(Int.MaxValue)))

          indexReads.remove(id)
          val actor   = start(system, id)
          val watcher = TestProbe()(system)
          watcher.watch(actor.ref)
          actor.probe.expectMsg(15.seconds, RecoveryFailed)
          watcher.expectTerminated(actor.ref, 15.seconds)
          readsOf(id).size should be > 0
          Thread.sleep(3000)
          val after = readsOf(id).size
          Thread.sleep(1500)
          readsOf(id).size shouldBe after
        }
      }
    }
  }

  "without replay-batch-refresh-interval, the replay reads as before (N5)" - {
    "the index is read once, live rows only, and no row is read strongly" in {
      val id = uniqueId("off")
      withSystem(config(refresh = false, wrapper = true, countRequests = true)) { system =>
        write(system, id, persists(1 to 6) :+ DeleteTo(2L): _*)
        indexReads.remove(id)

        val (recovered, requests) = RequestCounter.during(recover(system, id))

        recovered.events shouldBe events(3L, 4L, 5L, 6L)
        readsOf(id) shouldBe Vector(Some(false))
        withClue(s"the requests of the recovery $requests: ") {
          requests.get("GetItem") shouldBe None
        }
      }
    }

    "every event deleted: one index read ends the recovery" in {
      val id = uniqueId("off-all")
      withSystem(config(refresh = false, wrapper = true, countRequests = true)) { system =>
        write(system, id, persists(1 to 3) :+ DeleteTo(3L): _*)
        indexReads.remove(id)

        val (recovered, requests) = RequestCounter.during(recover(system, id))

        recovered shouldBe Recovered(Vector.empty, 3L)
        readsOf(id) shouldBe Vector(Some(false))
        requests.get("GetItem") shouldBe None
      }
    }
  }
}
