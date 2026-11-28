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

object ReplayBatchSizeConfigSpec {

  /** The refusal of `replay-batch-size`, word for word as section 4.4 of the 1.5.0 design writes it. */
  def refusal(value: Int): String =
    "replay-batch-size must be greater than 0, but was <n>. With 0 a replay never finishes, and with a negative value a replay can end without the events that exist. Pekko 2.0 also refuses this value. Set a positive value such as 512."
      .replace("<n>", value.toString)

  private lazy val defaults: Config = ConfigFactory.load().getConfig("j5ik2o.dynamo-db-journal")

  /** The journal configuration of reference.conf with the given settings in front. */
  def journalConfig(settings: String): Config = ConfigFactory.parseString(settings).withFallback(defaults)

  /** Zero, one, minus one, and both ends of `Int` first, then values from all of `Int` and from near zero. */
  val ReplayBatchSizes: Seq[Int] =
    Seq(0, 1, -1, Int.MinValue, Int.MaxValue) ++
    (0 until 300).map { i =>
      val rnd = new Random(new java.util.SplittableRandom(0x4c5L + i).nextLong())
      if (rnd.nextBoolean()) rnd.nextInt() else rnd.nextInt(21) - 10
    }
}

/** What `JournalPluginConfig.fromConfig` does with `replay-batch-size` in 1.5.0 (design section 4.4, test T5 (b)). The
  * test is in journal-v2 because `fromConfig` checks classes that the test class path of journal-base does not have.
  */
final class ReplayBatchSizeConfigSpec extends AnyFreeSpec with Matchers {
  import ReplayBatchSizeConfigSpec._

  "replay-batch-size" - {

    "T5 (b): a value greater than 0 is read as it is (holds on 1.4.0)" in {
      var positive = 0
      ReplayBatchSizes.foreach { n =>
        if (n > 0) {
          positive += 1
          withClue(s"replay-batch-size = $n:") {
            JournalPluginConfig.fromConfig(journalConfig(s"replay-batch-size = $n")).replayBatchSize shouldBe n
          }
        }
      }
      withClue("values greater than 0:")(positive should be >= 1)
    }

    "T5 (b): 0 or less fails with IllegalArgumentException and the text of ReplayBatchSizeSetting.parse" in {
      var nonPositive = 0
      ReplayBatchSizes.foreach { n =>
        if (n <= 0) {
          nonPositive += 1
          withClue(s"replay-batch-size = $n:") {
            val thrown = the[IllegalArgumentException] thrownBy {
              JournalPluginConfig.fromConfig(journalConfig(s"replay-batch-size = $n"))
            }
            thrown.getMessage shouldBe refusal(n)
            thrown.getMessage shouldBe ReplayBatchSizeSetting.parse(n).left.toOption.get
          }
        }
      }
      withClue("values of 0 or less:")(nonPositive should be >= 1)
    }
  }
}
