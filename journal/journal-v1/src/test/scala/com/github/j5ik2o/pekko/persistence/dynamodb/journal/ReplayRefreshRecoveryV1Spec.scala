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
import org.apache.pekko.stream.scaladsl.{ Flow, Source }
import org.apache.pekko.testkit.TestProbe
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.{ JournalRowWriteDriver, PersistenceIdWithSeqNr }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.v1.V1JournalRowWriteDriverFactory
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.JournalHeadWriteRequest
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ConfigHelper, DockerAssignedPort, DynamoDBContainerHelper }
import com.typesafe.config.{ Config, ConfigFactory }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import scala.annotation.nowarn
import scala.concurrent.Await
import scala.concurrent.duration._

object ReplayRefreshRecoveryV1Spec extends DockerAssignedPort {

  final case class Persist(payload: String)
  case object PersistUnserializable
  final case class DeleteTo(sequenceNr: Long)

  final case class Recovered(events: Vector[(Long, String)], lastSequenceNr: Long)
  final case class Persisted(sequenceNr: Long)
  final case class Rejected(sequenceNr: Long)
  final case class Deleted(sequenceNr: Long)
  final case class Failed(cause: Throwable)

  /** An event that no serializer takes, so the journal rejects the write and the actor goes on. */
  final class Unserializable

  class Recorder(val persistenceId: String, probe: ActorRef, recoverTo: Long) extends PersistentActor {
    private var events: Vector[(Long, String)] = Vector.empty

    override def recovery: Recovery =
      if (recoverTo == Long.MaxValue) Recovery() else Recovery(toSequenceNr = recoverTo)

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
  final case class Lag(from: Long, reads: AtomicInteger, hidden: AtomicInteger)

  val lags: ConcurrentHashMap[String, Lag] = new ConcurrentHashMap()
}

/** The v1 driver of the plugin with a lagging persistence-id index (see `ReplayRefreshRecoveryV1Spec`). The wrapper has
  * no strong reads of its own; the plugin reads the table with the driver that the factory made.
  */
@nowarn("cat=deprecation")
final class LaggingIndexV1DriverWrapper(pluginContext: JournalPluginContext) extends JournalRowWriteDriver {
  import ReplayRefreshRecoveryV1Spec.lags

  private val underlying: JournalRowWriteDriver = new V1JournalRowWriteDriverFactory(pluginContext).create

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
        val lag = Option(lags.get(persistenceId.asString)).filter(_.reads.getAndDecrement() > 0)
        underlying
          .getJournalRows(persistenceId, fromSequenceNr, toSequenceNr, max, deleted)
          .filterNot(row =>
            lag.exists { active =>
              val hide = row.sequenceNumber.value >= active.from
              if (hide) active.hidden.incrementAndGet()
              hide
            }
          )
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

/** The recoveries of `ReplayRefreshRecoverySpec` that need the strong reads of the v1 driver: a hole and a soft deleted
  * table end within 10 seconds, and a lagging tail is waited for.
  */
final class ReplayRefreshRecoveryV1Spec extends AnyFreeSpec with Matchers with DynamoDBContainerHelper {
  import ReplayRefreshRecoveryV1Spec._

  override lazy val dynamoDBPort: Int      = ReplayRefreshRecoveryV1Spec.dynamoDBPort
  override lazy val controller             = ReplayRefreshRecoveryV1Spec.controller
  override val legacyJournalTable: Boolean = false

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

  private def config(wrapper: Boolean): Config =
    ConfigFactory
      .parseString(
        """
          |j5ik2o.dynamo-db-journal.replay-batch-refresh-interval = 100ms
          |# the snapshot store of the test classpath uses the v2 client
          |pekko.persistence.snapshot-store.plugin = "pekko.persistence.no-snapshot-store"
          |""".stripMargin
      )
      .withFallback(
        ConfigHelper.config(
          Some("journal-reference"),
          legacyConfigFormat = false,
          legacyJournalMode = false,
          dynamoDBHost = "localhost",
          dynamoDBPort = dynamoDBPort,
          clientVersion = ClientVersion.V1.toString,
          clientType = ClientType.Sync.toString,
          journalRowDriverWrapperClassName = if (wrapper) Some(classOf[LaggingIndexV1DriverWrapper].getName) else None
        )
      )

  private def withSystem[A](wrapper: Boolean)(body: ActorSystem => A): A = {
    val system = ActorSystem(s"replay-refresh-v1-${idCounter.incrementAndGet()}", config(wrapper))
    try body(system)
    finally {
      Await.result(system.terminate(), timeout)
      ()
    }
  }

  private def uniqueId(name: String): String = s"refresh-v1-$name-${idCounter.incrementAndGet()}"

  private def start(system: ActorSystem, persistenceId: String, recoverTo: Long = Long.MaxValue) = {
    val probe = TestProbe()(system)
    system.actorOf(Props(new Recorder(persistenceId, probe.ref, recoverTo))) -> probe
  }

  private def stop(system: ActorSystem, actor: ActorRef): Unit = {
    val watcher = TestProbe()(system)
    watcher.watch(actor)
    system.stop(actor)
    watcher.expectMsgType[Terminated](timeout)
    ()
  }

  private def recover(system: ActorSystem, persistenceId: String, recoverTo: Long = Long.MaxValue): Recovered = {
    val (actor, probe) = start(system, persistenceId, recoverTo)
    val recovered      = probe.expectMsgType[Recovered](recoveryBound)
    stop(system, actor)
    recovered
  }

  private def write(system: ActorSystem, persistenceId: String, commands: Any*): Vector[Any] = {
    val (actor, probe) = start(system, persistenceId)
    probe.expectMsgType[Recovered](timeout)
    val replies = commands.toVector.map { command =>
      actor.tell(command, probe.ref)
      probe.expectMsgPF(timeout) { case reply @ (_: Persisted | _: Rejected | _: Deleted) => reply }
    }
    stop(system, actor)
    replies
  }

  private def persists(range: Range): Seq[Any] = range.map(i => Persist(s"e$i"))

  private def events(numbers: Long*): Vector[(Long, String)] = numbers.toVector.map(n => n -> s"e$n")

  "with replay-batch-refresh-interval = 100ms on client-version v1" - {

    "a recovery after soft delete removed every event ends with no event (G2)" in {
      val id = uniqueId("g2")
      withSystem(wrapper = false) { system =>
        write(system, id, persists(1 to 3) :+ DeleteTo(3L): _*)
        recover(system, id) shouldBe Recovered(Vector.empty, 3L)
      }
    }

    "a recovery with toSequenceNr at a number that was never written ends with the events before it (G3)" in {
      val id = uniqueId("g3")
      withSystem(wrapper = false) { system =>
        write(system, id, (persists(1 to 3) :+ PersistUnserializable) ++ persists(5 to 6): _*)
        recover(system, id, recoverTo = 4L).events shouldBe events(1L, 2L, 3L)
      }
    }

    "a lagging tail is waited for and delivered, behind a wrapper without strong reads" in {
      val id = uniqueId("lag")
      withSystem(wrapper = true) { system =>
        write(system, id, persists(1 to 5): _*)
        val lag = Lag(4L, new AtomicInteger(4), new AtomicInteger(0))
        lags.put(id, lag)
        recover(system, id) shouldBe Recovered(events(1L, 2L, 3L, 4L, 5L), 5L)
        lag.hidden.get() should be > 0
      }
    }
  }
}
