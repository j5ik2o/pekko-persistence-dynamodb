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

final class DomainPrimitivesSpec extends AnyFreeSpec with Matchers {

  "PersistenceId.fromString" - {
    "accepts strings of length 1 through 2048" in {
      PersistenceId.fromString("a") shouldBe Right(PersistenceId("a"))
      val max = "a" * 2048
      PersistenceId.fromString(max) shouldBe Right(PersistenceId(max))
    }

    "rejects empty strings and strings longer than 2048 characters" in {
      PersistenceId.fromString("") shouldBe a[Left[_, _]]
      PersistenceId.fromString("a" * 2049) shouldBe a[Left[_, _]]
    }
  }

  "SequenceNumber.fromLong" - {
    "accepts 0 and Long.MaxValue" in {
      SequenceNumber.fromLong(0L) shouldBe Right(SequenceNumber(0L))
      SequenceNumber.fromLong(Long.MaxValue) shouldBe Right(SequenceNumber(Long.MaxValue))
    }

    "rejects negative values" in {
      SequenceNumber.fromLong(-1L) shouldBe a[Left[_, _]]
    }
  }

  "Revision.fromLong" - {
    "accepts 0 and Long.MaxValue" in {
      Revision.fromLong(0L) shouldBe Right(Revision(0L))
      Revision.fromLong(Long.MaxValue) shouldBe Right(Revision(Long.MaxValue))
    }

    "rejects negative values" in {
      Revision.fromLong(-1L) shouldBe a[Left[_, _]]
    }
  }
}
