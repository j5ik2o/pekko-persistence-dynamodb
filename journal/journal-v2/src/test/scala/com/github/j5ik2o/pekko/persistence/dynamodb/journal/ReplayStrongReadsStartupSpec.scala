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

import ch.qos.logback.classic.{ Level, Logger => LogbackLogger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.{ ActorIdentity, ActorRef, ActorSystem, Identify, Props, Terminated }
import org.apache.pekko.event.Logging
import org.apache.pekko.persistence.{ PersistentActor, RecoveryCompleted }
import org.apache.pekko.persistence.dynamodbtest.JournalProtocolAccess
import org.apache.pekko.stream.scaladsl.{ Flow, Source }
import org.apache.pekko.testkit.TestProbe
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.{ JournalRowWriteDriver, PersistenceIdWithSeqNr }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.v2.{
  V2JournalRowWriteDriver,
  V2JournalRowWriteDriverFactory
}
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.typesafe.config.{ Config, ConfigFactory }
import org.scalatest.concurrent.Eventually
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.annotation.nowarn
import scala.collection.concurrent.TrieMap
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

object NoStrongReadsDriver {
  val hardDeletePid: PersistenceId = PersistenceId("hard-delete-fixture")

  final case class DeletedBatch(keys: Seq[PersistenceIdWithSeqNr])
}

/** A user driver with two in-memory rows for the hard delete tests and no strong-read capability. */
final class NoStrongReadsDriver(actorSystem: ActorSystem) extends JournalRowWriteDriver {
  import NoStrongReadsDriver._

  private val rows = TrieMap((1L to 2L).map { seq =>
    val key = PersistenceIdWithSeqNr(hardDeletePid, SequenceNumber(seq))
    key -> JournalRow(hardDeletePid, key.sequenceNumber, deleted = false, Array[Byte](1), 0L)
  }: _*)

  override def system: ActorSystem = actorSystem
  override def dispose(): Unit     = ()

  override def getJournalRows(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber,
      deleted: Boolean
  ): Source[Seq[JournalRow], NotUsed] = Source.single(
    rows.valuesIterator
      .filter(row =>
        row.persistenceId == persistenceId &&
        row.sequenceNumber <= toSequenceNr &&
        row.deleted == deleted
      )
      .toVector.sortBy(_.sequenceNumber.value)
  )

  override def getJournalRows(
      persistenceId: PersistenceId,
      fromSequenceNr: SequenceNumber,
      toSequenceNr: SequenceNumber,
      max: Long,
      deleted: Option[Boolean]
  ): Source[JournalRow, NotUsed] = Source.empty

  override def highestSequenceNr(
      persistenceId: PersistenceId,
      fromSequenceNr: Option[SequenceNumber],
      deleted: Option[Boolean]
  ): Source[Option[Long], NotUsed] = Source.single(
    rows.valuesIterator
      .filter(row =>
        row.persistenceId == persistenceId &&
        fromSequenceNr.forall(_ <= row.sequenceNumber) &&
        deleted.forall(_ == row.deleted)
      )
      .map(_.sequenceNumber.value).toVector.sorted.lastOption
  )

  override def singlePutJournalRowFlow: Flow[JournalRow, Long, NotUsed] =
    Flow[JournalRow].map(_ => throw new IllegalStateException("Unexpected journal row write"))

  override def multiPutJournalRowsFlow: Flow[Seq[JournalRow], Long, NotUsed] =
    Flow[Seq[JournalRow]].map(_ => throw new IllegalStateException("Unexpected journal row write"))

  override def updateMessage(journalRow: JournalRow): Source[Unit, NotUsed] =
    Source.failed(new IllegalStateException("Unexpected journal row update"))

  override def singleDeleteJournalRowFlow: Flow[PersistenceIdWithSeqNr, Long, NotUsed] =
    Flow[PersistenceIdWithSeqNr].map(_ => 0L)

  override def multiDeleteJournalRowsFlow: Flow[Seq[PersistenceIdWithSeqNr], Long, NotUsed] =
    Flow[Seq[PersistenceIdWithSeqNr]].map { keys =>
      val removed = keys.count(key => rows.remove(key).isDefined)
      system.eventStream.publish(DeletedBatch(keys))
      removed.toLong
    }
}

/** A factory of a user that returns a driver class of its own. */
final class NoStrongReadsDriverFactory(pluginContext: JournalPluginContext) extends JournalRowWriteDriverFactory {
  override def create: JournalRowWriteDriver = new NoStrongReadsDriver(pluginContext.system)
}

/** A factory of a user that only changes how the plugin driver is made: it returns the v2 driver of the plugin. */
final class PluginDriverFactoryOfAUser(pluginContext: JournalPluginContext) extends JournalRowWriteDriverFactory {
  @nowarn("cat=deprecation")
  override def create: JournalRowWriteDriver = new V2JournalRowWriteDriverFactory(pluginContext).create
}

/** A wrapper that has its own rows and never delegates to the driver that the factory made. */
final class NotDelegatingDriverWrapper(pluginContext: JournalPluginContext) extends JournalRowWriteDriver {
  private val underlying = new NoStrongReadsDriver(pluginContext.system)

  override def system: ActorSystem = underlying.system
  override def dispose(): Unit     = underlying.dispose()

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
  ): Source[Option[Long], NotUsed] = underlying.highestSequenceNr(persistenceId, fromSequenceNr, deleted)

  override def singlePutJournalRowFlow: Flow[JournalRow, Long, NotUsed]      = underlying.singlePutJournalRowFlow
  override def multiPutJournalRowsFlow: Flow[Seq[JournalRow], Long, NotUsed] = underlying.multiPutJournalRowsFlow
  override def updateMessage(journalRow: JournalRow): Source[Unit, NotUsed]  = underlying.updateMessage(journalRow)
  override def singleDeleteJournalRowFlow: Flow[PersistenceIdWithSeqNr, Long, NotUsed] =
    underlying.singleDeleteJournalRowFlow
  override def multiDeleteJournalRowsFlow: Flow[Seq[PersistenceIdWithSeqNr], Long, NotUsed] =
    underlying.multiDeleteJournalRowsFlow
}

/** The journal of a system, the errors that the system logs, and the WARN messages of every logger. */
object ReplayStrongReadsStartupSpec {
  final case class Started(
      system: ActorSystem,
      journal: ActorRef,
      errors: () => Vector[Logging.Error],
      warnings: () => Vector[String]
  )
}

/** Rule 8 of design 5.4.1 (stage 4 of PPD 2.0.0): with `replay-batch-refresh-interval` set, the replay reads rows with
  * strongly consistent reads of the driver that the configured factory made, before any wrapper. The journal does not
  * start when that driver cannot do them, and it warns when a wrapper is configured (review 5, M12). Nothing here
  * reaches DynamoDB.
  */
final class ReplayStrongReadsStartupSpec extends AnyFreeSpec with Matchers with Eventually {
  import ReplayStrongReadsStartupSpec.Started

  override implicit val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(100, Millis))

  private val counter = new AtomicInteger(0)

  private val refreshSetting = "j5ik2o.dynamo-db-journal.replay-batch-refresh-interval = 100ms\n"

  private def factoryKeyOf(clientVersion: String): String =
    if (clientVersion == "v2-dax") "v2-dax-journal-row-write-driver-factory-class-name"
    else "v2-journal-row-write-driver-factory-class-name"

  /** The refusal of rule 8, word for word. */
  private def refusal(driver: Class[_], factoryKey: String): String =
    s"replay-batch-refresh-interval is set, but the journal row driver ${driver.getName} made by $factoryKey cannot " +
    "read rows with strongly consistent reads, which the replay needs to tell a lagging index from a missing row. " +
    "Remove replay-batch-refresh-interval, or use the driver factory of pekko-persistence-dynamodb."

  private def config(clientVersion: String, settings: String): Config =
    ConfigFactory
      .parseString(
        s"""
           |pekko.persistence.journal.plugin = "j5ik2o.dynamo-db-journal"
           |j5ik2o.dynamo-db-journal {
           |  recovery-event-timeout = 2s
           |  dynamo-db-client {
           |    client-version = "$clientVersion"
           |    client-type = "sync"
           |    region = "ap-northeast-1"
           |    endpoint = "http://127.0.0.1:1/"
           |  }
           |}
           |""".stripMargin + settings
      )
      .withFallback(ConfigFactory.load("journal-reference"))

  final class Probing(override val persistenceId: String, probe: ActorRef) extends PersistentActor {
    override def receiveRecover: Receive = { case RecoveryCompleted => probe ! "recovered" }
    override def receiveCommand: Receive = { case _ => () }
  }

  private final class Warnings extends AppenderBase[ILoggingEvent] {
    val messages = new ConcurrentLinkedQueue[String]()
    override def append(event: ILoggingEvent): Unit = {
      if (event.getLevel == Level.WARN) messages.add(event.getFormattedMessage)
      ()
    }
  }

  private def withJournal[A](clientVersion: String, settings: String)(body: Started => A): A = {
    val root     = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[LogbackLogger]
    val appender = new Warnings
    appender.start()
    root.addAppender(appender)
    try {
      val system = ActorSystem(s"strong-reads-startup-${counter.incrementAndGet()}", config(clientVersion, settings))
      try {
        val collected = new ConcurrentLinkedQueue[Logging.Error]()
        val collector = system.actorOf(Props(new org.apache.pekko.actor.Actor {
          override def receive: Receive = { case error: Logging.Error => collected.add(error); () }
        }))
        system.eventStream.subscribe(collector, classOf[Logging.Error])
        val journal = JournalProtocolAccess.journalOf(system)
        body(
          Started(
            system,
            journal,
            () => collected.asScala.toVector,
            () => appender.messages.asScala.toVector
          )
        )
      } finally Await.result(system.terminate(), 30.seconds)
    } finally {
      root.detachAppender(appender)
      appender.stop()
    }
  }

  /** Whether the journal actor is running 2 seconds after it was created. */
  private def isRunning(started: Started): Boolean = {
    val probe = TestProbe()(started.system)
    probe.watch(started.journal)
    started.journal.tell(Identify("journal"), probe.ref)
    val answered = probe.fishForMessage(10.seconds) {
      case _: ActorIdentity | _: Terminated => true
      case _                                => false
    }
    answered match {
      case ActorIdentity(_, Some(_)) =>
        probe.expectNoMessage(2.seconds)
        true
      case _ => false
    }
  }

  private def causes(error: Throwable): Seq[Throwable] =
    Iterator.iterate(error)(_.getCause).takeWhile(_ != null).take(32).toList

  Seq("v2", "v2-dax").foreach { clientVersion =>
    s"client-version = $clientVersion with a factory that returns a driver class of its own (H1)" - {
      val factory =
        s"""j5ik2o.dynamo-db-journal.${factoryKeyOf(clientVersion)} = "${classOf[
            NoStrongReadsDriverFactory
          ].getName}"\n"""

      "does not start with replay-batch-refresh-interval, and says why" in {
        withJournal(clientVersion, factory + refreshSetting) { started =>
          val expected = refusal(classOf[NoStrongReadsDriver], factoryKeyOf(clientVersion))
          eventually {
            val found = started.errors().flatMap(e => causes(e.cause)).collect { case e: IllegalArgumentException =>
              e.getMessage
            }
            found should contain(expected)
          }
          isRunning(started) shouldBe false
        }
      }

      "starts without replay-batch-refresh-interval" in {
        withJournal(clientVersion, factory) { started =>
          isRunning(started) shouldBe true
          started.errors() shouldBe empty
        }
      }
    }
  }

  "a factory of a user that returns the driver of the plugin starts with replay-batch-refresh-interval" in {
    val factory =
      s"""j5ik2o.dynamo-db-journal.v2-journal-row-write-driver-factory-class-name = "${classOf[
          PluginDriverFactoryOfAUser
        ].getName}"\n"""
    withJournal("v2", factory + refreshSetting) { started =>
      isRunning(started) shouldBe true
      started.errors() shouldBe empty
    }
  }

  "the plugin driver factory starts with replay-batch-refresh-interval" in {
    withJournal("v2", refreshSetting) { started =>
      isRunning(started) shouldBe true
      started.errors() shouldBe empty
    }
  }

  /** Rule 8: the strong reads are a capability of the v2 driver, which the v2 and the v2-dax factory both make. */
  "the v2 driver of the plugin, which the v2 and the v2-dax factories create, can read rows strongly" in {
    // the trait is private to the plugin and new in stage 4; this test looks it up in the package of the driver
    // traits at run time, so that the other tests of this module compile without it
    val strongRowReads = Class.forName(s"${classOf[JournalRowWriteDriver].getPackage.getName}.StrongRowReads")
    @nowarn("cat=deprecation")
    val driver: Class[_] = classOf[V2JournalRowWriteDriver]
    strongRowReads.isAssignableFrom(driver) shouldBe true
  }

  "a wrapper with replay-batch-refresh-interval (M12)" - {
    val wrapper =
      s"""j5ik2o.dynamo-db-journal.journal-row-driver-wrapper-class-name = "${classOf[
          NotDelegatingDriverWrapper
        ].getName}"\n"""

    def wrapperWarnings(started: Started): Vector[String] =
      started.warnings().filter(_.contains("journal-row-driver-wrapper-class-name"))

    "starts, and logs one WARN that names the keys and why the strong reads bypass the wrapper" in {
      // the WARN of rule 8, word for word
      val expected =
        "replay-batch-refresh-interval is set together with journal-row-driver-wrapper-class-name: the replay reads " +
        "rows with strongly consistent reads from the driver that the driver factory makes, not through the wrapper. " +
        "If the wrapper reads or writes another table, a replay can miss events whose index entry lags. Let the " +
        "wrapper delegate to the driver it receives."
      withJournal("v2", wrapper + refreshSetting) { started =>
        isRunning(started) shouldBe true
        eventually {
          wrapperWarnings(started) shouldBe Vector(expected)
        }
      }
    }

    "logs no such WARN without replay-batch-refresh-interval" in {
      withJournal("v2", wrapper) { started =>
        isRunning(started) shouldBe true
        Thread.sleep(1000)
        wrapperWarnings(started) shouldBe empty
      }
    }

    "logs no such WARN without a wrapper" in {
      withJournal("v2", refreshSetting) { started =>
        isRunning(started) shouldBe true
        Thread.sleep(1000)
        wrapperWarnings(started) shouldBe empty
      }
    }
  }

  "hard delete startup and fallback (stage 4b-1)" - {
    val hardDelete = "j5ik2o.dynamo-db-journal.soft-delete = false\n"
    val wrapper =
      s"""j5ik2o.dynamo-db-journal.journal-row-driver-wrapper-class-name = "${classOf[
          NotDelegatingDriverWrapper
        ].getName}"\n"""

    def customFactory(clientVersion: String): String =
      s"""j5ik2o.dynamo-db-journal.${factoryKeyOf(clientVersion)} = "${classOf[
          NoStrongReadsDriverFactory
        ].getName}"\n"""

    def checkLegacyDelete(started: Started): Unit = {
      import NoStrongReadsDriver._
      val replies = TestProbe()(started.system)
      val deletes = TestProbe()(started.system)
      started.system.eventStream.subscribe(deletes.ref, classOf[DeletedBatch])

      started.journal.tell(JournalProtocolAccess.deleteTo(hardDeletePid.asString, 2L, replies.ref), replies.ref)
      replies.expectMsg(10.seconds, JournalProtocolAccess.deleteSuccess(2L))
      val batch = deletes.expectMsgType[DeletedBatch]
      batch.keys should contain theSameElementsAs (1L to 2L).map(n =>
        PersistenceIdWithSeqNr(hardDeletePid, SequenceNumber(n))
      )

      started.journal.tell(JournalProtocolAccess.replay(hardDeletePid.asString, replies.ref), replies.ref)
      replies.expectMsg(10.seconds, JournalProtocolAccess.recoverySuccess(0L))
    }

    "deletes the wrapper's rows through its legacy delete flow" in {
      withJournal("v2", hardDelete + wrapper)(checkLegacyDelete)
    }

    "deletes the custom driver's rows through its legacy delete flow" in {
      withJournal("v2", hardDelete + customFactory("v2"))(checkLegacyDelete)
    }

    "logs the wrapper WARN at startup, before any delete" in {
      val expected =
        "soft-delete = false is set together with journal-row-driver-wrapper-class-name: while a wrapper is set, " +
        "a hard delete goes through the wrapper as in 1.x and does not keep the highest sequence number of a " +
        "persistence id whose events are all hard deleted (the fix of G1 does not apply). " +
        "Remove journal-row-driver-wrapper-class-name to keep it."
      withJournal("v2", hardDelete + wrapper) { started =>
        isRunning(started) shouldBe true
        eventually {
          started.warnings().filter(_.startsWith("soft-delete = false")) shouldBe Vector(expected)
        }
      }
    }

    Seq("v2", "v2-dax").foreach { clientVersion =>
      s"logs the missing-capability WARN at startup for $clientVersion, before any delete" in {
        val expected =
          s"soft-delete = false, but the journal row driver ${classOf[NoStrongReadsDriver].getName} made by " +
          s"${factoryKeyOf(clientVersion)} cannot keep the tombstone of a hard delete. When every event of a " +
          "persistence id is hard deleted, its highest sequence number can fall (to 0, or to a tombstone that the " +
          "standard driver left) and new events reuse old sequence numbers. " +
          "Use the driver factory of pekko-persistence-dynamodb to keep the highest sequence number."
        withJournal(clientVersion, hardDelete + customFactory(clientVersion)) { started =>
          isRunning(started) shouldBe true
          eventually {
            started.warnings().filter(_.startsWith("soft-delete = false")) shouldBe Vector(expected)
          }
        }
      }
    }
  }
}
