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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.config

import com.typesafe.config.{ Config, ConfigFactory }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Random

object QueueBufferSizeConfigSpec {

  private lazy val defaults: Config = ConfigFactory.load().getConfig("j5ik2o.dynamo-db-journal")

  /** The journal configuration of reference.conf with a write queue of the given size and overflow strategy. */
  def journalConfig(bufferSize: Int, strategy: String): Config =
    ConfigFactory
      .parseString(s"""
           |queue-enable = true
           |queue-buffer-size = $bufferSize
           |queue-overflow-strategy = "$strategy"
           |""".stripMargin)
      .withFallback(defaults)

  /** The six values of `queue-overflow-strategy`, and two of them in another case. */
  val Strategies: Seq[String] =
    Seq("drophead", "droptail", "dropbuffer", "dropnew", "fail", "backpressure", "DropNew", "FAIL")

  private def random(seed: Long): Random = new Random(new java.util.SplittableRandom(seed).nextLong())

  /** Minus one, the other end of `Int`, and values near both, then values from all negative values and from near zero.
    */
  val NegativeSizes: Seq[Int] =
    Seq(-1, -2, -16, -512, Int.MinValue, Int.MinValue + 1) ++
    (0 until 100).map { i =>
      val rnd = random(0x200L + i)
      if (rnd.nextBoolean()) -1 - rnd.nextInt(Int.MaxValue) else -1 - rnd.nextInt(1024)
    }

  /** Zero, the default, and the other end of `Int`, then values from all non-negative values and from near zero. */
  val NonNegativeSizes: Seq[Int] =
    Seq(0, 1, 2, 512, Int.MaxValue - 1, Int.MaxValue) ++
    (0 until 100).map { i =>
      val rnd = random(0x300L + i)
      if (rnd.nextBoolean()) rnd.nextInt(Int.MaxValue) else rnd.nextInt(1024)
    }
}

/** What `JournalPluginConfig.fromConfig` does with `queue-buffer-size` since stage 1 of 2.0.0 (design section 4.4, L1):
  * a negative value is refused whatever the overflow strategy, because no write queue works with it; 0 and positive
  * values are read as they are. The test is in journal-v2 because `fromConfig` checks classes that the test class path
  * of journal-base does not have.
  */
final class QueueBufferSizeConfigSpec extends AnyFreeSpec with Matchers {
  import QueueBufferSizeConfigSpec._

  "queue-buffer-size" - {

    "a negative value fails with IllegalArgumentException that names the key and the value, whatever the strategy" in {
      NegativeSizes.foreach(_ should be < 0)
      // Every combination is read before the assertion, so that the failure lists each one that was accepted.
      val wrong = for {
        strategy <- Strategies
        size <- NegativeSizes
        problem <- scala.util.Try(JournalPluginConfig.fromConfig(journalConfig(size, strategy))) match {
          case scala.util.Failure(e: IllegalArgumentException)
              if e.getMessage.contains("queue-buffer-size") && e.getMessage.contains(size.toString) =>
            None
          case scala.util.Failure(e) => Some(s"$strategy, $size: failed with $e")
          case scala.util.Success(config) =>
            Some(s"$strategy, $size: accepted with queueBufferSize = ${config.queueBufferSize}")
        }
      } yield problem
      withClue(
        s"${wrong.size} of ${Strategies.size * NegativeSizes.size} combinations, the first: ${wrong.take(8)}:"
      ) {
        wrong shouldBe empty
      }
    }

    "0 and positive values are read as they are, whatever the strategy (holds on 1.5.0)" in {
      NonNegativeSizes.foreach(_ should be >= 0)
      Strategies.foreach { strategy =>
        NonNegativeSizes.foreach { size =>
          withClue(s"queue-overflow-strategy = $strategy, queue-buffer-size = $size:") {
            JournalPluginConfig.fromConfig(journalConfig(size, strategy)).queueBufferSize shouldBe size
          }
        }
      }
    }
  }
}
