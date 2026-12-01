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

import org.apache.pekko.actor.{ ActorRef, ActorSystem, Props }
import org.apache.pekko.event.Logging
import org.apache.pekko.persistence.{ PersistentActor, RecoveryCompleted }
import org.apache.pekko.testkit.TestProbe
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ConfigHelper, DockerAssignedPort, DynamoDBContainerHelper }
import com.typesafe.config.{ Config, ConfigFactory }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.immutable
import scala.concurrent.Await
import scala.concurrent.duration._

object ReplayBatchSizeRecoverySpec extends DockerAssignedPort {

  final case class PersistAll(payloads: immutable.Seq[String])
  case object Persisted
  final case class Recovered(events: Vector[String])

  class Recorder(override val persistenceId: String, probe: ActorRef) extends PersistentActor {
    private var events = Vector.empty[String]

    override def receiveRecover: Receive = {
      case event: String     => events :+= event
      case RecoveryCompleted => probe ! Recovered(events)
    }

    override def receiveCommand: Receive = { case PersistAll(payloads) =>
      persistAll(payloads)(_ => ())
      deferAsync(())(_ => probe ! Persisted)
    }
  }

  /** The refusal of `replay-batch-size`, word for word as section 4.4 of the 1.5.0 design writes it. */
  def refusal(value: Int): String =
    "replay-batch-size must be greater than 0, but was <n>. With 0 a replay never finishes, and with a negative value a replay can end without the events that exist. Pekko 2.0 also refuses this value. Set a positive value such as 512."
      .replace("<n>", value.toString)

  /** What a persistent actor saw when it recovered with a `replay-batch-size`. */
  final case class Attempt(recovered: Option[Recovered], errors: Seq[Logging.Error])

  def causes(error: Throwable): Seq[Throwable] =
    Iterator.iterate(error)(_.getCause).takeWhile(_ != null).take(32).toList
}

/** A journal whose `replay-batch-size` is 0 or less does not start in 1.5.0, so a persistent actor never completes a
  * recovery with it (design section 4.4, invariant I4, test T6). In 1.4.x, -1 recovered an empty state although the
  * events existed, and 0 never finished the replay.
  *
  * The test does not decide whether the recovery times out or fails, because the design only guesses which one Pekko
  * does when the journal actor throws in its constructor.
  */
final class ReplayBatchSizeRecoverySpec extends AnyFreeSpec with Matchers with DynamoDBContainerHelper {
  import ReplayBatchSizeRecoverySpec._

  override lazy val dynamoDBPort: Int      = ReplayBatchSizeRecoverySpec.dynamoDBPort
  override lazy val controller             = ReplayBatchSizeRecoverySpec.controller
  override val legacyJournalTable: Boolean = false

  override def afterStartContainers(): Unit = {
    super.afterStartContainers()
    createTable()
  }

  override def beforeStopContainers(): Unit = {
    deleteTable()
    super.beforeStopContainers()
  }

  private val timeout         = (30 * testTimeFactor).seconds
  private val recoveryTimeout = (3 * testTimeFactor).seconds
  private val events          = Vector("a", "b", "c", "d", "e")
  private val counter         = new AtomicInteger(0)

  private def config(settings: String): Config =
    ConfigFactory
      .parseString(settings)
      .withFallback(
        ConfigHelper.config(
          Some("journal-reference"),
          legacyConfigFormat = false,
          legacyJournalMode = false,
          dynamoDBHost = "localhost",
          dynamoDBPort = dynamoDBPort,
          clientVersion = ClientVersion.V2.toString,
          clientType = ClientType.Sync.toString
        )
      )

  private def withSystem[A](name: String, settings: String)(body: ActorSystem => A): A = {
    val system = ActorSystem(name, config(settings))
    try body(system)
    finally Await.result(system.terminate(), timeout)
  }

  /** Writes five events with the default settings, then recovers them with `replay-batch-size = n` in a new system, and
    * waits twice the recovery timeout for the recovery to complete.
    */
  private def attempt(n: Int): Attempt = {
    val id            = counter.incrementAndGet()
    val persistenceId = s"replay-batch-size-$id"
    withSystem(s"replay-batch-size-writer-$id", "") { implicit system =>
      val probe = TestProbe()
      val actor = system.actorOf(Props(new Recorder(persistenceId, probe.ref)))
      probe.expectMsg(timeout, Recovered(Vector.empty))
      actor ! PersistAll(events)
      probe.expectMsg(timeout, Persisted)
    }
    withSystem(
      s"replay-batch-size-reader-$id",
      s"""j5ik2o.dynamo-db-journal {
         |  replay-batch-size = $n
         |  recovery-event-timeout = ${recoveryTimeout.toMillis}ms
         |}
         |""".stripMargin
    ) { implicit system =>
      val errors = TestProbe()
      system.eventStream.subscribe(errors.ref, classOf[Logging.Error])
      val probe = TestProbe()
      system.actorOf(Props(new Recorder(persistenceId, probe.ref)))
      val recovered = Option(probe.receiveOne(recoveryTimeout * 2)).collect { case r: Recovered => r }
      val logged    = errors.receiveWhile(max = 1.second) { case e: Logging.Error => e }
      Attempt(recovered, logged)
    }
  }

  private lazy val positive = attempt(2)
  private lazy val minusOne = attempt(-1)
  private lazy val zero     = attempt(0)

  private def refusedInTheLog(attempt: Attempt, n: Int): Boolean =
    attempt.errors.exists { error =>
      causes(error.cause).exists {
        case e: IllegalArgumentException =>
          Option(e.getMessage).exists { message =>
            message.contains(s"replay-batch-size must be greater than 0, but was [$n]") ||
            message.contains(s"replay-batch-size must be greater than 0, but was $n.")
          }
        case _ => false
      }
    }

  "replay-batch-size" - {

    "2 recovers every event (holds on 1.4.0; shows that the events are there to replay)" in {
      positive.recovered shouldBe Some(Recovered(events))
    }

    "-1: the recovery does not complete" in {
      minusOne.recovered shouldBe None
    }

    "-1: the event stream carries an error caused by IllegalArgumentException mentioning replay-batch-size must be greater than 0 and -1" in {
      withClue(s"errors: ${minusOne.errors.map(e => s"${e.message} / ${causes(e.cause)}")}") {
        refusedInTheLog(minusOne, -1) shouldBe true
      }
    }

    "0: the recovery does not complete (holds on 1.4.0, where the replay never finishes)" in {
      zero.recovered shouldBe None
    }

    "0: the event stream carries an error caused by IllegalArgumentException mentioning replay-batch-size must be greater than 0 and 0" in {
      withClue(s"errors: ${zero.errors.map(e => s"${e.message} / ${causes(e.cause)}")}") {
        refusedInTheLog(zero, 0) shouldBe true
      }
    }
  }
}
