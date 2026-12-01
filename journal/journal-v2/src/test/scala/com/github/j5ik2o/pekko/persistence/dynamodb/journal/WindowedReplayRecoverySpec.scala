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

import org.apache.pekko.actor.{ ActorRef, ActorSystem, Props, Terminated }
import org.apache.pekko.persistence.{
  DeleteMessagesFailure,
  DeleteMessagesSuccess,
  PersistentActor,
  Recovery,
  RecoveryCompleted,
  SaveSnapshotFailure,
  SaveSnapshotSuccess,
  SnapshotOffer,
  SnapshotSelectionCriteria
}
import org.apache.pekko.testkit.TestProbe
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ConfigHelper, DockerAssignedPort, DynamoDBContainerHelper }
import com.typesafe.config.{ Config, ConfigFactory }
import org.scalacheck.Gen
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.duration._

object WindowedReplayRecoverySpec extends DockerAssignedPort {

  final case class ActorHandle(ref: ActorRef, probe: TestProbe)

  final case class Persist(payload: String)
  case object PersistUnserializable
  final case class DeleteTo(sequenceNr: Long)
  final case class SaveSnap(payload: String)

  final case class Recovered(
      snapshot: Option[(Long, String)],
      events: Vector[(Long, String)],
      lastSequenceNr: Long
  )
  final case class Persisted(sequenceNr: Long)
  final case class Rejected(sequenceNr: Long)
  final case class Deleted(sequenceNr: Long)
  final case class SnapshotSaved(sequenceNr: Long)
  final case class Failed(cause: Throwable)

  final class UnserializableEvent

  final class Recorder(val persistenceId: String, probe: ActorRef, override val recovery: Recovery)
      extends PersistentActor {
    private var snapshot: Option[(Long, String)] = None
    private var events: Vector[(Long, String)]   = Vector.empty

    override def receiveRecover: Receive = {
      case SnapshotOffer(meta, payload: String) =>
        snapshot = Some(meta.sequenceNr -> payload)
      case event: String =>
        events :+= (lastSequenceNr -> event)
      case RecoveryCompleted =>
        probe ! Recovered(snapshot, events, lastSequenceNr)
    }

    override def receiveCommand: Receive = {
      case Persist(payload)             => persist(payload)(_ => probe ! Persisted(lastSequenceNr))
      case PersistUnserializable        => persist(new UnserializableEvent)(_ => ())
      case DeleteTo(sequenceNr)         => deleteMessages(sequenceNr)
      case DeleteMessagesSuccess(to)    => probe ! Deleted(to)
      case DeleteMessagesFailure(ex, _) => probe ! Failed(ex)
      case SaveSnap(payload)            => saveSnapshot(payload)
      case SaveSnapshotSuccess(meta)    => probe ! SnapshotSaved(meta.sequenceNr)
      case SaveSnapshotFailure(_, ex)   => probe ! Failed(ex)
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

  final case class WindowedCase(
      totalEvents: Int,
      windowSize: Int,
      deletePrefix: Int,
      softDelete: Boolean,
      holes: Set[Int],
      snapshotSeqNr: Option[Long],
      toSequenceNr: Long,
      replayMax: Long
  )

  private val windowedCaseGen: Gen[WindowedCase] =
    for {
      totalEvents <- Gen.choose(0, 30)
      windowSize <- Gen.choose(1, 8)
      deletePrefix <- Gen.choose(0, totalEvents)
      softDelete <- Gen.oneOf(true, false)
      holeCount <- Gen.choose(0, math.min(5, totalEvents))
      holes <-
        if (holeCount == 0) Gen.const(Set.empty[Int])
        else Gen.pick(holeCount, 1 to totalEvents).map(_.toSet)
      written = (1 to totalEvents).filterNot(holes.contains).map(_.toLong)
      snapshotSeqNr <-
        if (written.isEmpty) Gen.const(Option.empty[Long])
        else Gen.frequency(2 -> Gen.const(Option.empty[Long]), 3 -> Gen.oneOf(written).map(Some(_)))
      toSequenceNr <- Gen.frequency(
        2 -> Gen.const(Long.MaxValue),
        3 -> Gen.choose(0L, totalEvents.toLong + 2L)
      )
      replayMax <- Gen.frequency(
        2 -> Gen.const(Long.MaxValue),
        3 -> Gen.choose(0L, totalEvents.toLong + 2L)
      )
    } yield WindowedCase(
      totalEvents = totalEvents,
      windowSize = windowSize,
      deletePrefix = deletePrefix,
      softDelete = softDelete,
      holes = holes,
      snapshotSeqNr = snapshotSeqNr,
      toSequenceNr = toSequenceNr,
      replayMax = replayMax
    )
}

final class WindowedReplayRecoverySpec
    extends AnyFreeSpec
    with Matchers
    with ScalaCheckPropertyChecks
    with DynamoDBContainerHelper {
  import WindowedReplayRecoverySpec._

  override lazy val dynamoDBPort: Int      = WindowedReplayRecoverySpec.dynamoDBPort
  override lazy val controller             = WindowedReplayRecoverySpec.controller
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

  private def config(
      windowSize: Int,
      softDelete: Boolean = true,
      refresh: Boolean = false,
      headEnabled: Boolean = false
  ): Config = {
    val refreshLine =
      if (refresh) "j5ik2o.dynamo-db-journal.replay-batch-refresh-interval = 100ms\n" else ""
    val extra =
      s"""j5ik2o.dynamo-db-journal.replay-batch-size = $windowSize
         |$refreshLine""".stripMargin
    ConfigFactory
      .parseString(extra)
      .withFallback(
        ConfigHelper.config(
          Some("journal-reference"),
          legacyConfigFormat = false,
          legacyJournalMode = false,
          dynamoDBHost = "localhost",
          dynamoDBPort = dynamoDBPort,
          clientVersion = ClientVersion.V2.toString,
          clientType = ClientType.Sync.toString,
          softDelete = softDelete,
          headEnabled = headEnabled
        )
      )
  }

  private def withSystem[A](cfg: Config)(body: ActorSystem => A): A = {
    val system = ActorSystem(s"windowed-replay-${idCounter.incrementAndGet()}", cfg)
    try body(system)
    finally {
      Await.result(system.terminate(), timeout)
      ()
    }
  }

  private def uniqueId(tag: String): String = {
    val sanitized = tag.replace("-", "")
    s"win-$sanitized${idCounter.incrementAndGet()}"
  }

  private def start(system: ActorSystem, persistenceId: String, recovery: Recovery = Recovery()): ActorHandle = {
    val probe = TestProbe()(system)
    ActorHandle(system.actorOf(Props(new Recorder(persistenceId, probe.ref, recovery))), probe)
  }

  private def stop(system: ActorSystem, handle: ActorHandle): Unit = {
    val watcher = TestProbe()(system)
    watcher.watch(handle.ref)
    system.stop(handle.ref)
    watcher.expectMsgType[Terminated](timeout)
    ()
  }

  private def recover(
      system: ActorSystem,
      persistenceId: String,
      toSequenceNr: Long = Long.MaxValue,
      replayMax: Long = Long.MaxValue,
      bound: FiniteDuration = timeout
  ): Recovered = {
    val recovery = Recovery(
      fromSnapshot = SnapshotSelectionCriteria(maxSequenceNr = toSequenceNr),
      toSequenceNr = toSequenceNr,
      replayMax = replayMax
    )
    val handle    = start(system, persistenceId, recovery)
    val recovered = handle.probe.expectMsgType[Recovered](bound)
    stop(system, handle)
    recovered
  }

  private def runCommands(system: ActorSystem, persistenceId: String, commands: Seq[Any]): Vector[Any] = {
    val handle = start(system, persistenceId)
    handle.probe.expectMsgType[Recovered](timeout)
    val replies = commands.toVector.map { command =>
      handle.ref.tell(command, handle.probe.ref)
      handle.probe.expectMsgPF(timeout) {
        case reply @ (_: Persisted | _: Rejected | _: Deleted | _: SnapshotSaved) => reply
        case Failed(ex) => fail(s"command $command failed unexpectedly: $ex", ex)
      }
    }
    stop(system, handle)
    replies
  }

  private def persists(range: Range): Vector[Any] = range.toVector.map(i => Persist(s"e$i"))

  private def events(numbers: Long*): Vector[(Long, String)] = numbers.toVector.map(n => n -> s"e$n")

  "windowed replay fixed scenarios" - {

    "10 events recover across windows {1, 3, 4, 10, 512}, and a subsequent write appends at 11" in {
      for (w <- Seq(1, 3, 4, 10, 512)) {
        val id = uniqueId(s"live-w$w")
        withSystem(config(windowSize = w)) { system =>
          runCommands(system, id, persists(1 to 10))
          recover(system, id) shouldBe Recovered(None, events(1L to 10L: _*), 10L)

          runCommands(system, id, Vector(Persist("e11"))) shouldBe Vector(Persisted(11L))
          recover(system, id) shouldBe Recovered(None, events(1L to 11L: _*), 11L)
        }
      }
    }

    "prefix 4 deleted (soft and hard) recovers 5..10 across windows {1, 3, 4, 10, 512}" in {
      for {
        softDelete <- Seq(true, false)
        w <- Seq(1, 3, 4, 10, 512)
      } {
        val mode = if (softDelete) "soft" else "hard"
        val id   = uniqueId(s"prefix-$mode-w$w")
        withSystem(config(windowSize = w, softDelete = softDelete)) { system =>
          runCommands(system, id, persists(1 to 10) :+ DeleteTo(4L))
          recover(system, id) shouldBe Recovered(None, events(5L to 10L: _*), 10L)

          runCommands(system, id, Vector(Persist("e11"))) shouldBe Vector(Persisted(11L))
          recover(system, id) shouldBe Recovered(None, events(5L to 11L: _*), 11L)
        }
      }
    }

    "window 3 respects replayMax = 5 and toSequenceNr = 7" in {
      val id = uniqueId("bounds-live")
      withSystem(config(windowSize = 3)) { system =>
        runCommands(system, id, persists(1 to 10))
        recover(system, id, replayMax = 5L).events shouldBe events(1L to 5L: _*)
        recover(system, id, toSequenceNr = 7L).events shouldBe events(1L to 7L: _*)
      }
    }

    "window 3 with hard-deleted prefix 4 respects replayMax and toSequenceNr bounds" in {
      val id = uniqueId("bounds-hard")
      withSystem(config(windowSize = 3, softDelete = false)) { system =>
        runCommands(system, id, persists(1 to 10) :+ DeleteTo(4L))
        recover(system, id, replayMax = 2L).events shouldBe events(5L, 6L)
        recover(system, id, toSequenceNr = 4L).events shouldBe Vector.empty
        recover(system, id, toSequenceNr = 8L, replayMax = 1L).events shouldBe events(5L)
      }
    }

    "window 3 recovers all 10 events after write-token is removed from every row" in {
      val id = uniqueId("no-write-token")
      withSystem(config(windowSize = 3)) { system =>
        runCommands(system, id, persists(1 to 10))
        JournalHeadSpecSupport.removeWriteTokens(dynamoDBClient, journalTableName, id) shouldBe 10
        recover(system, id) shouldBe Recovered(None, events(1L to 10L: _*), 10L)
      }
    }

    "window 3 with replay-batch-refresh-interval = 100ms finishes within 10 seconds" - {
      "prefix 4 deleted (soft and hard) recovers 5..10" in {
        for (softDelete <- Seq(true, false)) {
          val id = uniqueId(s"refresh-prefix-$softDelete")
          withSystem(config(windowSize = 3, softDelete = softDelete, refresh = true)) { system =>
            runCommands(system, id, persists(1 to 10) :+ DeleteTo(4L))
            recover(system, id, bound = recoveryBound) shouldBe Recovered(None, events(5L to 10L: _*), 10L)
          }
        }
      }

      "all 10 live events recover 1..10" in {
        val id = uniqueId("refresh-live")
        withSystem(config(windowSize = 3, refresh = true)) { system =>
          runCommands(system, id, persists(1 to 10))
          recover(system, id, bound = recoveryBound) shouldBe Recovered(None, events(1L to 10L: _*), 10L)
        }
      }

      "all 10 deleted (soft and hard) recover empty with lastSequenceNr = 10" in {
        for (softDelete <- Seq(true, false)) {
          val id = uniqueId(s"refresh-all-del-$softDelete")
          withSystem(config(windowSize = 3, softDelete = softDelete, refresh = true)) { system =>
            runCommands(system, id, persists(1 to 10) :+ DeleteTo(10L))
            recover(system, id, bound = recoveryBound) shouldBe Recovered(None, Vector.empty, 10L)
          }
        }
      }

      "direct table deletion of rows 7 and 8 recovers 1..6, 9, 10" in {
        val id = uniqueId("refresh-hole")
        withSystem(config(windowSize = 3, refresh = true)) { system =>
          runCommands(system, id, persists(1 to 10))
          JournalHeadSpecSupport.deleteRawJournalRows(dynamoDBClient, journalTableName, id, Set(7L, 8L)) shouldBe 2
          recover(system, id, bound = recoveryBound) shouldBe Recovered(
            None,
            events(1L, 2L, 3L, 4L, 5L, 6L, 9L, 10L),
            10L
          )
        }
      }
    }

    "snapshot recovery works across windows {1, 3, 4, 10} with and without deleted prefix" in {
      for (w <- Seq(1, 3, 4, 10)) {
        val id = uniqueId(s"snap-w$w")
        withSystem(config(windowSize = w)) { system =>
          runCommands(system, id, persists(1 to 5) ++ Vector(SaveSnap("snap-5")) ++ persists(6 to 10))
          recover(system, id) shouldBe Recovered(Some(5L -> "snap-5"), events(6L to 10L: _*), 10L)
        }
      }

      for (softDelete <- Seq(true, false)) {
        val id = uniqueId(s"snap-prefix-$softDelete")
        withSystem(config(windowSize = 3, softDelete = softDelete)) { system =>
          runCommands(
            system,
            id,
            persists(1 to 5) ++ Vector(SaveSnap("snap-5")) ++ persists(6 to 10) :+ DeleteTo(4L)
          )
          recover(system, id) shouldBe Recovered(Some(5L -> "snap-5"), events(6L to 10L: _*), 10L)
        }
      }
    }

    "JournalHead enabled with window 3 and refresh = 100ms recovers after soft and hard prefix delete" in {
      for (softDelete <- Seq(true, false)) {
        val id = uniqueId(s"head-refresh-$softDelete")
        withSystem(config(windowSize = 3, softDelete = softDelete, refresh = true, headEnabled = true)) { system =>
          runCommands(system, id, persists(1 to 10) :+ DeleteTo(4L))
          recover(system, id, bound = recoveryBound) shouldBe Recovered(None, events(5L to 10L: _*), 10L)

          runCommands(system, id, Vector(Persist("e11"))) shouldBe Vector(Persisted(11L))
          recover(system, id, bound = recoveryBound) shouldBe Recovered(None, events(5L to 11L: _*), 11L)
        }
      }
    }

    "switching between soft delete and hard delete mid-lifecycle preserves windowed recovery" in {
      val softToHard = uniqueId("switch-soft-to-hard")
      withSystem(config(windowSize = 3, softDelete = true)) { system =>
        runCommands(system, softToHard, persists(1 to 10) :+ DeleteTo(3L))
      }
      withSystem(config(windowSize = 3, softDelete = false)) { system =>
        runCommands(system, softToHard, Vector(DeleteTo(6L)))
        recover(system, softToHard) shouldBe Recovered(None, events(7L to 10L: _*), 10L)
        runCommands(system, softToHard, Vector(Persist("e11"))) shouldBe Vector(Persisted(11L))
        recover(system, softToHard) shouldBe Recovered(None, events(7L to 11L: _*), 11L)
      }

      val hardToSoft = uniqueId("switch-hard-to-soft")
      withSystem(config(windowSize = 3, softDelete = false)) { system =>
        runCommands(system, hardToSoft, persists(1 to 10) :+ DeleteTo(3L))
      }
      withSystem(config(windowSize = 3, softDelete = true)) { system =>
        runCommands(system, hardToSoft, Vector(DeleteTo(6L)))
        recover(system, hardToSoft) shouldBe Recovered(None, events(7L to 10L: _*), 10L)
        runCommands(system, hardToSoft, Vector(Persist("e11"))) shouldBe Vector(Persisted(11L))
        recover(system, hardToSoft) shouldBe Recovered(None, events(7L to 11L: _*), 11L)
      }
    }
  }

  "windowed replay property-based tests" - {

    "matches the single-range replay oracle for all N, W, delete prefix, holes, snapshot, toSequenceNr, and replayMax" in {
      val systems = mutable.Map.empty[(Int, Boolean), ActorSystem]
      def systemFor(windowSize: Int, softDelete: Boolean): ActorSystem =
        systems.getOrElseUpdate(
          (windowSize, softDelete),
          ActorSystem(
            s"win-pbt-w$windowSize-${if (softDelete) "s" else "h"}-${idCounter.incrementAndGet()}",
            config(windowSize = windowSize, softDelete = softDelete)
          )
        )

      try {
        forAll(windowedCaseGen, minSuccessful(25)) { tc =>
          val id     = uniqueId("pbt")
          val system = systemFor(tc.windowSize, tc.softDelete)

          val setupCommands = Vector.newBuilder[Any]
          var currentSeq    = 0L
          for (i <- 1 to tc.totalEvents) {
            if (tc.holes.contains(i)) {
              setupCommands += PersistUnserializable
            } else {
              currentSeq = i.toLong
              setupCommands += Persist(s"e$i")
              if (tc.snapshotSeqNr.contains(currentSeq)) {
                setupCommands += SaveSnap(s"snap-$currentSeq")
              }
            }
          }
          if (tc.deletePrefix > 0) {
            setupCommands += DeleteTo(tc.deletePrefix.toLong)
          }

          val cmds = setupCommands.result()
          if (cmds.nonEmpty) {
            runCommands(system, id, cmds)
          }

          val written        = (1 to tc.totalEvents).filterNot(tc.holes.contains).map(_.toLong).toVector
          val maxWritten     = written.lastOption.getOrElse(0L)
          val liveEvents     = written.filter(_ > tc.deletePrefix.toLong)
          val loadedSnapshot = tc.snapshotSeqNr.filter(_ <= tc.toSequenceNr)
          val replayFrom     = loadedSnapshot.fold(1L)(_ + 1L)
          val limit          = math.min(tc.replayMax, Int.MaxValue.toLong).toInt
          val expectedEvents =
            if (tc.replayMax <= 0L || tc.toSequenceNr < replayFrom) Vector.empty[Long]
            else liveEvents.filter(n => n >= replayFrom && n <= tc.toSequenceNr).take(limit)

          val recovered = recover(
            system,
            id,
            toSequenceNr = tc.toSequenceNr,
            replayMax = tc.replayMax
          )
          withClue(s"case=$tc, written=$written, recovered=$recovered: ") {
            recovered.snapshot.map(_._1) shouldBe loadedSnapshot
            recovered.events.map(_._1) shouldBe expectedEvents
            recovered.events.map(_._2) shouldBe expectedEvents.map(n => s"e$n")
          }

          val nextSeq = maxWritten + 1L
          runCommands(system, id, Vector(Persist("after"))) shouldBe Vector(Persisted(nextSeq))

          val fullSnapshot   = tc.snapshotSeqNr
          val fullReplayFrom = fullSnapshot.fold(1L)(_ + 1L)
          val expectedFull   =
            liveEvents.filter(_ >= fullReplayFrom).map(n => n -> s"e$n") :+ (nextSeq -> "after")
          val afterRecovered = recover(system, id)
          withClue(s"post-write case=$tc, afterRecovered=$afterRecovered: ") {
            afterRecovered.snapshot.map(_._1) shouldBe fullSnapshot
            afterRecovered.events shouldBe expectedFull
            afterRecovered.lastSequenceNr shouldBe nextSeq
          }
        }
      } finally {
        systems.values.foreach(sys => Await.result(sys.terminate(), timeout))
      }
    }
  }
}
