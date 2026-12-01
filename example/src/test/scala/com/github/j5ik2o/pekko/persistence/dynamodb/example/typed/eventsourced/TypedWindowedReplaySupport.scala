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
package com.github.j5ik2o.pekko.persistence.dynamodb.example.typed.eventsourced

import org.apache.pekko.actor.typed.{ ActorRef, ActorSystem, Behavior }
import org.apache.pekko.actor.typed.scaladsl.AskPattern._
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.persistence.typed.PersistenceId
import org.apache.pekko.persistence.typed.scaladsl.{ Effect, EventSourcedBehavior, RetentionCriteria }
import org.apache.pekko.util.Timeout
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.example.CborSerializable
import com.github.j5ik2o.pekko.persistence.dynamodb.example.typed.CounterProtocol
import com.github.j5ik2o.pekko.persistence.dynamodb.example.typed.CounterProtocol.Command
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.ConfigHelper
import com.typesafe.config.ConfigFactory
import org.scalatest.matchers.should.Matchers

import java.util.UUID
import scala.concurrent.Await
import scala.concurrent.duration._

object TypedWindowedReplaySupport extends Matchers {

  final case class SnapState(n: Int) extends CborSerializable

  private def retainedCounter(id: UUID): Behavior[Command] =
    EventSourcedBehavior[Command, Counter.Event, SnapState](
      persistenceId = PersistenceId.ofUniqueId(s"typed-win-retained-${id.toString.replaceAll("-", "")}"),
      emptyState = SnapState(0),
      commandHandler = {
        case (state, CounterProtocol.GetValue(replyTo)) =>
          Effect.reply(replyTo)(state.n)
        case (_, CounterProtocol.Increment) =>
          Effect.persist(Counter.ValueAdded(1))
        case (_, CounterProtocol.IncrementBy(n)) =>
          Effect.persist(Counter.ValueAdded(n))
      },
      eventHandler = { case (SnapState(current), Counter.ValueAdded(n)) =>
        SnapState(current + n)
      }
    ).withRetention(
      RetentionCriteria.snapshotEvery(numberOfEvents = 4, keepNSnapshots = 1).withDeleteEventsOnSnapshot
    )

  private def withTypedSystem[A](
      dynamoDBPort: Int,
      softDelete: Boolean,
      windowSize: Int,
      refresh: Boolean
  )(body: ActorSystem[SpawnCommand] => A): A = {
    val refreshLine =
      if (refresh) "j5ik2o.dynamo-db-journal.replay-batch-refresh-interval = 100ms\n" else ""
    val extra =
      s"""pekko.actor.serialization-bindings {
         |  "com.github.j5ik2o.pekko.persistence.dynamodb.example.CborSerializable" = jackson-cbor
         |}
         |j5ik2o.dynamo-db-journal.replay-batch-size = $windowSize
         |$refreshLine""".stripMargin
    val cfg = ConfigFactory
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
          softDelete = softDelete
        )
      )
    val guardian: Behavior[SpawnCommand] = Behaviors.receive { case (ctx, SpawnCommand(behavior, replyTo)) =>
      replyTo ! ctx.spawnAnonymous(behavior)
      Behaviors.same
    }
    val system = ActorSystem(guardian, s"typed-windowed-replay-${UUID.randomUUID().toString.take(8)}", cfg)
    try body(system)
    finally {
      system.terminate()
      Await.result(system.whenTerminated, 60.seconds)
      ()
    }
  }

  private final case class SpawnCommand(behavior: Behavior[Command], replyTo: ActorRef[ActorRef[Command]])

  def verifyTypedWindowedReplay(dynamoDBPort: Int, softDelete: Boolean): Unit = {
    implicit val askTimeout: Timeout = 30.seconds

    val plainId = UUID.randomUUID()
    withTypedSystem(dynamoDBPort, softDelete, windowSize = 3, refresh = true) { implicit system =>
      val ref = Await.result(system.ask[ActorRef[Command]](SpawnCommand(Counter(plainId), _)), 30.seconds)
      for (i <- 1 to 10) ref ! CounterProtocol.IncrementBy(i)
      Await.result(ref.ask[Int](CounterProtocol.GetValue(_)), 30.seconds) shouldBe 55
    }
    withTypedSystem(dynamoDBPort, softDelete, windowSize = 3, refresh = true) { implicit system =>
      val ref = Await.result(system.ask[ActorRef[Command]](SpawnCommand(Counter(plainId), _)), 30.seconds)
      Await.result(ref.ask[Int](CounterProtocol.GetValue(_)), 30.seconds) shouldBe 55
      ref ! CounterProtocol.IncrementBy(11)
      Await.result(ref.ask[Int](CounterProtocol.GetValue(_)), 30.seconds) shouldBe 66
    }
    withTypedSystem(dynamoDBPort, softDelete, windowSize = 3, refresh = true) { implicit system =>
      val ref = Await.result(system.ask[ActorRef[Command]](SpawnCommand(Counter(plainId), _)), 30.seconds)
      Await.result(ref.ask[Int](CounterProtocol.GetValue(_)), 30.seconds) shouldBe 66
    }

    val retainedId = UUID.randomUUID()
    withTypedSystem(dynamoDBPort, softDelete, windowSize = 3, refresh = false) { implicit system =>
      val ref = Await.result(system.ask[ActorRef[Command]](SpawnCommand(retainedCounter(retainedId), _)), 30.seconds)
      for (i <- 1 to 10) ref ! CounterProtocol.IncrementBy(i)
      Await.result(ref.ask[Int](CounterProtocol.GetValue(_)), 30.seconds) shouldBe 55
    }
    withTypedSystem(dynamoDBPort, softDelete, windowSize = 3, refresh = false) { implicit system =>
      val ref = Await.result(system.ask[ActorRef[Command]](SpawnCommand(retainedCounter(retainedId), _)), 30.seconds)
      Await.result(ref.ask[Int](CounterProtocol.GetValue(_)), 30.seconds) shouldBe 55
      ref ! CounterProtocol.IncrementBy(11)
      Await.result(ref.ask[Int](CounterProtocol.GetValue(_)), 30.seconds) shouldBe 66
    }
    withTypedSystem(dynamoDBPort, softDelete, windowSize = 3, refresh = false) { implicit system =>
      val ref = Await.result(system.ask[ActorRef[Command]](SpawnCommand(retainedCounter(retainedId), _)), 30.seconds)
      Await.result(ref.ask[Int](CounterProtocol.GetValue(_)), 30.seconds) shouldBe 66
    }
  }
}
