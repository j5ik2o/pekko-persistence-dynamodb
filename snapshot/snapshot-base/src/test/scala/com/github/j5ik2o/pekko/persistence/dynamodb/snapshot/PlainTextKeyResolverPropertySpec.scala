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
package com.github.j5ik2o.pekko.persistence.dynamodb.snapshot

import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, PersistenceIdKeyParts, SequenceNumber }
import org.scalacheck.Gen
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import java.nio.charset.StandardCharsets

final class PlainTextKeyResolverPropertySpec extends AnyFreeSpec with Matchers with ScalaCheckPropertyChecks {

  override implicit val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 200)

  private val specialSeparators: Seq[String] =
    Seq("", "-", "|", ".", "+", "*", "?", "(", ")", "[", "]", "{", "}", "\\", "$", "^", "::", "-+", "a.", "・")

  private val nonRegexSeparators: Seq[String] = Seq("-", "_", "::", "]", "}")

  private val separatorGen: Gen[String] = Gen.oneOf(
    Gen.oneOf(specialSeparators),
    Gen.chooseNum(0, 3).flatMap(n => Gen.listOfN(n, Gen.oneOf("a", "-", "|", ".", "+", "$", "#")).map(_.mkString))
  )

  private val shardCountGen: Gen[Int] = Gen.oneOf(1, 2, 16, 64, 1024)

  private val seqNrGen: Gen[SequenceNumber] = Gen.oneOf(
    Gen.const(SequenceNumber(0L)),
    Gen.const(SequenceNumber(1L)),
    Gen.const(SequenceNumber(Long.MaxValue)),
    Gen.chooseNum(0L, 10000L).map(SequenceNumber(_))
  )

  private def persistenceIdGen(separator: String): Gen[PersistenceId] = {
    val sepToken = if (separator.isEmpty) "-" else separator
    val atomGen = Gen.oneOf(
      Gen.const(""),
      Gen.const("order"),
      Gen.const("cart"),
      Gen.const("1"),
      Gen.const("2"),
      Gen.const("é"),
      Gen.const("#h1#"),
      Gen.const("#"),
      Gen.const(sepToken),
      Gen.chooseNum(1, 6).flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))
    )
    val shortGen = for {
      parts <- Gen.chooseNum(1, 5).flatMap(n => Gen.listOfN(n, atomGen))
      raw = parts.mkString
      if raw.nonEmpty && raw.length <= 2048
    } yield PersistenceId(raw)

    val longGen = for {
      prefixLen <- Gen.oneOf(0, 5, 2007, 2008)
      bodyLen <- Gen.oneOf(0, 5, 1004, 1005)
      ch <- Gen.oneOf("a", "b", "é")
      useSep <- Gen.oneOf(true, false)
      raw =
        if (useSep && separator.nonEmpty) (ch * prefixLen) + separator + (ch * bodyLen)
        else ch * math.max(1, bodyLen)
      bounded = raw.take(2048)
      if bounded.nonEmpty
    } yield PersistenceId(bounded)

    Gen.frequency(4 -> shortGen, 1 -> longGen)
  }

  private def plainTextKeys(
      pid: PersistenceId,
      seqNr: SequenceNumber,
      separator: String,
      shardCount: Int
  ): (String, String) = {
    val prefix = PersistenceIdKeyParts.split(pid, separator).map(_._1)
    val pkey   = PartitionKeyResolver.persistenceIdBased(pid, prefix, shardCount).asString
    val skey   = SortKeyResolver.persistenceIdWithSeqNrSKey(pid, seqNr, separator)
    (pkey, skey)
  }

  "Snapshot PlainText resolvers" - {
    "P2: produce distinct (pkey, skey) for any distinct (persistenceId, sequenceNumber) under any separator" in {
      forAll(separatorGen, shardCountGen) { (separator, shardCount) =>
        val pairGen = for {
          pid1 <- persistenceIdGen(separator)
          pid2 <- persistenceIdGen(separator)
          seq1 <- seqNrGen
          seq2 <- seqNrGen
        } yield (pid1, seq1, pid2, seq2)

        forAll(pairGen) { case (pid1, seq1, pid2, seq2) =>
          if (pid1 != pid2 || seq1 != seq2) {
            plainTextKeys(pid1, seq1, separator, shardCount) should not be plainTextKeys(
              pid2,
              seq2,
              separator,
              shardCount
            )
          }
        }
      }
    }

    "P5: keep pkey within 2048 UTF-8 bytes and skey within 1024 UTF-8 bytes" in {
      forAll(separatorGen, shardCountGen) { (separator, shardCount) =>
        forAll(persistenceIdGen(separator), seqNrGen) { (pid, seqNr) =>
          val (pkey, skey) = plainTextKeys(pid, seqNr, separator, shardCount)
          pkey.getBytes(StandardCharsets.UTF_8).length should be <= PersistenceIdKeyParts.MaxPartitionKeyBytes
          skey.getBytes(StandardCharsets.UTF_8).length should be <= PersistenceIdKeyParts.MaxSortKeyBytes
        }
      }
    }

    "P7: keep pkey and skey hash-form identical across all sequence numbers of the same persistenceId" in {
      forAll(separatorGen, shardCountGen) { (separator, shardCount) =>
        forAll(persistenceIdGen(separator), seqNrGen, seqNrGen) { (pid, seq1, seq2) =>
          val (pkey1, skey1) = plainTextKeys(pid, seq1, separator, shardCount)
          val (pkey2, skey2) = plainTextKeys(pid, seq2, separator, shardCount)
          pkey1 shouldBe pkey2
          skey1.startsWith(PersistenceIdKeyParts.HashMarker) shouldBe skey2.startsWith(PersistenceIdKeyParts.HashMarker)
        }
      }
    }

    "P9: match default resolvers byte-for-byte for non-regex separators with 0 or 1 non-trailing separator within limits" in {
      forAll(Gen.oneOf(nonRegexSeparators), shardCountGen) { (separator, shardCount) =>
        val partGen = Gen.chooseNum(1, 16).flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))
        val idGen = Gen.oneOf(
          partGen.map(PersistenceId(_)),
          for {
            p <- partGen
            b <- partGen
          } yield PersistenceId(s"$p$separator$b")
        )
        forAll(idGen, seqNrGen) { (pid, seqNr) =>
          val legacyPkey = PartitionKeyResolver
            .legacyPersistenceIdBased(pid, new PersistenceIdOps(pid, separator).prefix, shardCount).asString
          val legacySkey = SortKeyResolver.legacyPersistenceIdWithSeqNrSKey(pid, seqNr, separator)
          plainTextKeys(pid, seqNr, separator, shardCount) shouldBe (legacyPkey, legacySkey)
        }
      }
    }
  }
}
