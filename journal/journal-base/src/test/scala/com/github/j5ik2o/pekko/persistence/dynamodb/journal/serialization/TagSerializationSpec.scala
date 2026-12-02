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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization

import org.scalacheck.Gen
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks

final class TagSerializationSpec extends AnyFreeSpec with Matchers with ScalaCheckDrivenPropertyChecks {

  private val separatorGen: Gen[String] =
    Gen.oneOf(",", ";", "|", ".", ":", "::", "/")

  private def nonEmptyTagGen(separator: String): Gen[String] =
    Gen.nonEmptyListOf(Gen.alphaNumChar).map(_.mkString).suchThat(s => s.nonEmpty && !s.contains(separator))

  "decodeTags" - {
    "returns an empty set for None" in {
      decodeTags(None, ",") shouldBe Set.empty[String]
    }

    "returns an empty set for Some empty string" in {
      decodeTags(Some(""), ",") shouldBe Set.empty[String]
    }

    "returns an empty set for separator-only strings" in {
      decodeTags(Some(","), ",") shouldBe Set.empty[String]
      decodeTags(Some(",,,"), ",") shouldBe Set.empty[String]
    }

    "excludes empty tokens from leading, trailing, and consecutive separators" in {
      decodeTags(Some(",a"), ",") shouldBe Set("a")
      decodeTags(Some("a,"), ",") shouldBe Set("a")
      decodeTags(Some(",a,"), ",") shouldBe Set("a")
      decodeTags(Some("a,,b"), ",") shouldBe Set("a", "b")
      decodeTags(Some(",,a,,,b,,"), ",") shouldBe Set("a", "b")
    }

    "treats regex metacharacter separators literally" in {
      decodeTags(Some("a|b"), "|") shouldBe Set("a", "b")
      decodeTags(Some("a.b"), ".") shouldBe Set("a", "b")
      decodeTags(Some("a+b"), "+") shouldBe Set("a", "b")
    }

    "never produces an empty token for any raw input and separator" in {
      val rawGen = Gen.option(
        Gen.oneOf(
          Gen.oneOf("", ",", ",,", ",a", "a,", "a,,b", "a|b", "a.b"),
          Gen.asciiStr
        )
      )
      forAll(rawGen, separatorGen) { (raw, sep) =>
        decodeTags(raw, sep).forall(_.nonEmpty) shouldBe true
      }
    }
  }

  "encodeTags" - {
    "returns None for an empty set" in {
      encodeTags(Set.empty, ",") shouldBe None
    }

    "returns None when all tags are empty" in {
      encodeTags(Set(""), ",") shouldBe None
    }

    "drops empty tags when encoding mixed sets" in {
      encodeTags(Set("a", ""), ",") shouldBe Some("a")
    }

    "round-trips non-empty tags that do not contain the separator" in {
      val gen = for {
        sep <- separatorGen
        tags <- Gen.containerOf[Set, String](nonEmptyTagGen(sep))
      } yield (sep, tags)

      forAll(gen) { case (sep, tags) =>
        whenever(sep.nonEmpty && tags.forall(t => t.nonEmpty && !t.contains(sep))) {
          val encoded = encodeTags(tags, sep)
          if (tags.isEmpty) encoded shouldBe None
          else encoded.exists(_.nonEmpty) shouldBe true
          decodeTags(encoded, sep) shouldBe tags
        }
      }
    }
  }
}
