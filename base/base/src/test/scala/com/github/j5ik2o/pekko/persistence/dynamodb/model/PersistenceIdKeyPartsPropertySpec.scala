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

import org.scalacheck.Gen
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import java.nio.charset.StandardCharsets

final class PersistenceIdKeyPartsPropertySpec extends AnyFreeSpec with Matchers with ScalaCheckPropertyChecks {

  override implicit val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 200)

  private val specialSeparators: Seq[String] =
    Seq("", "-", "|", ".", "+", "*", "?", "(", ")", "[", "]", "{", "}", "\\", "$", "^", "::", "-+", "a.", "・")

  private val separatorGen: Gen[String] = Gen.oneOf(
    Gen.oneOf(specialSeparators),
    Gen.chooseNum(0, 4).flatMap(n => Gen.listOfN(n, Gen.oneOf("a", "-", "|", ".", "+", "$", "#", "あ")).map(_.mkString))
  )

  private def persistenceIdGen(separator: String): Gen[PersistenceId] = {
    val sepToken = if (separator.isEmpty) "-" else separator
    val atomGen = Gen.oneOf(
      Gen.const(""),
      Gen.const("order"),
      Gen.const("account"),
      Gen.const("item"),
      Gen.const("é"),
      Gen.const("あ"),
      Gen.const("#h1#"),
      Gen.const("#"),
      Gen.const(sepToken),
      Gen.chooseNum(1, 8).flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))
    )
    val shortGen = for {
      parts <- Gen.chooseNum(1, 5).flatMap(n => Gen.listOfN(n, atomGen))
      raw = parts.mkString
      if raw.nonEmpty && raw.length <= 2048
    } yield PersistenceId(raw)

    val longGen = for {
      prefixLen <- Gen.oneOf(0, 5, 1005, 2007, 2008)
      bodyLen <- Gen.oneOf(0, 5, 502, 503, 1004, 1005)
      ch <- Gen.oneOf("a", "x", "é")
      useSep <- Gen.oneOf(true, false)
      raw =
        if (useSep && separator.nonEmpty) (ch * prefixLen) + separator + (ch * bodyLen)
        else ch * math.max(1, bodyLen)
      bounded = raw.take(2048)
      if bounded.nonEmpty
    } yield PersistenceId(bounded)

    Gen.frequency(4 -> shortGen, 1 -> longGen)
  }

  private val seqNrGen: Gen[SequenceNumber] = Gen.oneOf(
    Gen.const(SequenceNumber(0L)),
    Gen.const(SequenceNumber(1L)),
    Gen.const(SequenceNumber(Long.MaxValue)),
    Gen.chooseNum(0L, 100000L).map(SequenceNumber(_))
  )

  "PersistenceIdKeyParts properties" - {
    "split reconstructs the exact persistenceId and never loses data for any separator" in {
      forAll(separatorGen) { separator =>
        forAll(persistenceIdGen(separator)) { pid =>
          PersistenceIdKeyParts.split(pid, separator) match {
            case Some((prefix, body)) =>
              separator should not be empty
              prefix + separator + body shouldBe pid.asString
              prefix should not include separator
            case None =>
              if (separator.nonEmpty) {
                pid.asString should not include separator
              }
          }
        }
      }
    }

    "partitionKey and sortKey always stay within DynamoDB UTF-8 byte limits" in {
      val shard = "0" * 39 + "1"
      forAll(separatorGen) { separator =>
        forAll(persistenceIdGen(separator), seqNrGen) { (pid, seqNr) =>
          val split = PersistenceIdKeyParts.split(pid, separator)
          val pkey  = PersistenceIdKeyParts.partitionKey(split.map(_._1), shard)
          val skey  = PersistenceIdKeyParts.sortKey(split.fold(pid.asString)(_._2), seqNr)

          pkey.getBytes(StandardCharsets.UTF_8).length should be <= PersistenceIdKeyParts.MaxPartitionKeyBytes
          skey.getBytes(StandardCharsets.UTF_8).length should be <= PersistenceIdKeyParts.MaxSortKeyBytes
          PersistenceIdKeyParts.fitsDynamoDB(pkey, skey) shouldBe true
        }
      }
    }
  }
}
