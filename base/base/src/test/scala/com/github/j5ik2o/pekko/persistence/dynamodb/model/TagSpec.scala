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
package com.github.j5ik2o.pekko.persistence.dynamodb.model

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

final class TagSpec extends AnyFreeSpec with Matchers {

  "Tag" - {
    "rejects empty and null strings in fromString and parse" in {
      Tag.fromString("") shouldBe None
      Tag.fromString(null) shouldBe None
      Tag.parse("") shouldBe Left("Tag must not be empty")
      Tag.parse(null) shouldBe Left("Tag must not be empty")
    }

    "accepts non-empty strings including whitespace" in {
      val tag = Tag.fromString("orders").get
      tag.value shouldBe "orders"
      tag.asString shouldBe "orders"
      tag.toString shouldBe "Tag(orders)"
      Tag.parse("orders") shouldBe Right(tag)

      val blank = Tag.fromString(" ").get
      blank.value shouldBe " "
    }

    "normalizes optional strings via fromOption" in {
      Tag.fromOption(None) shouldBe None
      Tag.fromOption(Some("")) shouldBe None
      Tag.fromOption(Some("orders")).map(_.value) shouldBe Some("orders")
    }

    "encodes and decodes tag sets without empty tokens" in {
      val tags    = Set(Tag.fromString("a").get, Tag.fromString("b").get)
      val encoded = Tag.encodeAll(tags, ",")
      encoded should not be empty
      Tag.decodeAll(encoded, ",") shouldBe tags

      Tag.encodeAll(Set.empty, ",") shouldBe None
      Tag.decodeAll(None, ",") shouldBe Set.empty
      Tag.decodeAll(Some(""), ",") shouldBe Set.empty
      Tag.decodeAll(Some(",,,"), ",") shouldBe Set.empty
      Tag.decodeAll(Some(",a,,b,"), ",") shouldBe tags
      Tag.decodeAll(Some("a|b"), "|") shouldBe tags
      Tag.decodeAll(Some("a,b"), "") shouldBe Set(Tag.fromString("a,b").get)
      Tag.decodeAll(Some("a,b"), null) shouldBe Set(Tag.fromString("a,b").get)
    }
  }
}
