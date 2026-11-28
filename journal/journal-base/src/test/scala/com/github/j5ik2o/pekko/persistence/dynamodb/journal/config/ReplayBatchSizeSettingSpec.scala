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

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Random

object ReplayBatchSizeSettingSpec {

  /** The refusal, word for word as section 4.4 of the 1.5.0 design writes it, with `<n>` replaced by the value. */
  def refusal(value: Int): String =
    "replay-batch-size must be greater than 0, but was <n>. With 0 a replay never finishes, and with a negative value a replay can end without the events that exist. Pekko 2.0 also refuses this value. Set a positive value such as 512."
      .replace("<n>", value.toString)

  /** Zero, one, minus one, and both ends of `Int` first, then values from all of `Int` and from near zero. */
  val Inputs: Seq[Int] =
    Seq(0, 1, -1, Int.MinValue, Int.MaxValue) ++
    (0 until 2000).map { i =>
      val rnd = new Random(new java.util.SplittableRandom(0x4c4L + i).nextLong())
      if (rnd.nextBoolean()) rnd.nextInt() else rnd.nextInt(21) - 10
    }
}

/** `replay-batch-size` of 1.5.0 (design sections 4.4 and 6.1 I4, test T5 (a)). The half of T5 that reads a whole
  * configuration with `JournalPluginConfig.fromConfig` is in journal-v2, whose test class path has the classes that
  * `fromConfig` checks.
  */
final class ReplayBatchSizeSettingSpec extends AnyFreeSpec with Matchers {
  import ReplayBatchSizeSettingSpec._

  "ReplayBatchSizeSetting.parse" - {

    "T5 (a): accepts a value greater than 0 as it is and refuses 0 or less with a text that names the value" in {
      var positive    = 0
      var nonPositive = 0
      Inputs.foreach { n =>
        withClue(s"replay-batch-size = $n:") {
          if (n > 0) {
            positive += 1
            ReplayBatchSizeSetting.parse(n) shouldBe Right(n)
          } else {
            nonPositive += 1
            val answer = ReplayBatchSizeSetting.parse(n)
            answer shouldBe a[Left[_, _]]
            answer.left.toOption.get should include("replay-batch-size")
            answer.left.toOption.get should include(n.toString)
          }
        }
      }
      info(s"${Inputs.size} inputs; greater than 0: $positive, 0 or less: $nonPositive")
      withClue("values greater than 0:")(positive should be >= 1)
      withClue("values of 0 or less:")(nonPositive should be >= 1)
    }

    "T5 (a): refuses 0, -1 and Int.MinValue with the text of the design" in {
      Seq(0, -1, Int.MinValue).foreach { n =>
        ReplayBatchSizeSetting.parse(n) shouldBe Left(refusal(n))
      }
    }
  }
}
