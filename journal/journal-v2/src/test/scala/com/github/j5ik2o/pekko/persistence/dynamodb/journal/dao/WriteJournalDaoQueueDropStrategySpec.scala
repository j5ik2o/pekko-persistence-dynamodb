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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao

import org.apache.pekko.actor.ActorSystem
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.Await
import scala.concurrent.duration._

/** Which write each of the strategies `drophead`, `droptail` and `dropbuffer` drops when the buffer is full. Stage 1 of
  * 2.0.0 puts a type of PPD between the setting and the queue of Pekko, and these tests keep each string value on its
  * behaviour. `dropnew` is in [[WriteJournalDaoQueueModelSpec]]; `fail` and `backpressure` are in
  * [[WriteJournalDaoQueueSpec]].
  */
final class WriteJournalDaoQueueDropStrategySpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {

  import WriteJournalDaoQueueModelSpec._

  private implicit val system: ActorSystem = ActorSystem("write-journal-dao-queue-drop-strategy-spec")

  private implicit val offering: OfferingStreams =
    new OfferingStreams("write-journal-dao-queue-drop-strategy-spec-offering")

  override def afterAll(): Unit = {
    Await.result(offering.terminate(), 30.seconds)
    Await.result(system.terminate(), 30.seconds)
    ()
  }

  private def await(clue: => String)(condition: => Boolean): Unit = {
    val deadline = 10.seconds.fromNow
    while (!condition && deadline.hasTimeLeft()) Thread.sleep(2)
    if (!condition) fail(clue)
  }

  // Write 1 is in the driver, writes 2 and 3 fill the buffer of 2, and write 4 overflows it. A write that the queue
  // drops this way is never completed.
  Seq(
    "drophead"   -> Vector(1L, 3L, 4L),
    "droptail"   -> Vector(1L, 2L, 4L),
    "dropbuffer" -> Vector(1L, 4L)
  ).foreach { case (strategy, run) =>
    s"$strategy: of four writes with a buffer of two, the driver runs ${run.mkString(", ")} (holds on 1.5.0)" in {
      val under = new QueueUnderTest(bufferSize = 2, writeParallelism = 1, queueParallelism = 1, strategy = strategy)
      try {
        val queue = QueueId(Put, 0)
        val first = under.offerInOrder(queue, 1L)
        await("write 1 did not reach the driver")(under.driver.arrivals == Vector(1L))
        val writes = Map(1L -> first) ++ (2L to 4L).map(id => id -> under.offerInOrder(queue, id))
        Thread.sleep(200)
        writes.values.foreach(_.value shouldBe None)
        run.zipWithIndex.foreach { case (id, i) =>
          await(s"write $id did not reach the driver: ${under.driver.arrivals}")(under.driver.arrivals.size > i)
          under.driver.arrivals shouldBe run.take(i + 1)
          under.driver.succeed(id)
          Await.result(writes(id), 5.seconds) shouldBe id
        }
        Thread.sleep(200)
        under.driver.arrivals shouldBe run
        writes.filterNot { case (id, _) => run.contains(id) }.foreach { case (id, write) =>
          withClue(s"the dropped write $id:")(write.value shouldBe None)
        }
      } finally under.close()
    }
  }
}
