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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema

import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{ AttributeName, DdbValue, TableName }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalColumnsDefConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** #1026: the public ways to build a schema (the constructor and the apply of ten column names, the factory, and a copy
  * of each) and to encode a row with it (`JournalRowCodec(schema).encode`) keep working as before when no column shares
  * its name with the write-token column. The mark of a write goes under the write-token column of the schema, and the
  * other columns keep what they carry.
  */
final class JournalSchemaPublicBuildersSpec extends AnyFreeSpec with Matchers {

  import JournalTestSupport.{ row, sortKeyResolver, ShardedPartitionKeyResolver }

  private val W = WriteTokenColumnSupport

  private val persistenceId = PersistenceId("account-1")
  private val resolver      = new ShardedPartitionKeyResolver(4)
  private val token         = Vector[Byte](1, 2, 3)

  private val fixNames = W.baseNames.updated(JournalColumnsDefConfig.messageColumnNameKey, W.defaultTokenName)

  /** Each public way to build a schema, with the write-token column it must name. */
  private val builders: Seq[(String, () => JournalSchema, AttributeName)] = Seq(
    ("the constructor of ten column names", () => W.construct(W.baseNames), JournalSchema.defaultWriteToken),
    ("the apply of ten column names", () => W.applyOf(W.baseNames), JournalSchema.defaultWriteToken),
    (
      "a copy of a schema of the constructor",
      () => W.construct(W.baseNames).copy(tags = AttributeName("labels")),
      JournalSchema.defaultWriteToken
    ),
    (
      "the factory with no write-token column set",
      () => W.factoryOf(W.columnsOf(W.baseNames, None)),
      JournalSchema.defaultWriteToken
    ),
    (
      "the factory with the write-token column set",
      () => W.factoryOf(W.columnsOf(W.baseNames, Some("mark-of-write"))),
      AttributeName("mark-of-write")
    ),
    (
      "a copy of a schema of the factory",
      () => W.factoryOf(W.columnsOf(W.baseNames, Some("mark-of-write"))).copy(table = TableName("OtherJournal")),
      AttributeName("mark-of-write")
    ),
    (
      "the factory with the columns of the fix (message = write-token)",
      () => W.factoryOf(W.columnsOf(fixNames, Some("mark-of-write"))),
      AttributeName("mark-of-write")
    ),
    (
      "a copy of a schema of the fix",
      () => W.factoryOf(W.columnsOf(fixNames, Some("mark-of-write"))).copy(tags = AttributeName("labels")),
      AttributeName("mark-of-write")
    )
  )

  for ((name, build, expectedToken) <- builders) {
    s"$name builds a schema, and JournalRowCodec(schema).encode writes the mark under its write-token column" in {
      val schema = build()
      schema.writeToken shouldBe expectedToken
      val key = new JournalKeyCodec(schema)
        .keyOf(persistenceId, SequenceNumber(1L), resolver, sortKeyResolver)
        .toOption
        .getOrElse(fail("no key"))
      val codec   = new JournalRowCodec(schema)
      val written = row(persistenceId, 1L, "payload", tags = Some("tag-a"))
      val encoded = codec.encode(written, key, Some(token))
      encoded.get(schema.writeToken) shouldBe Some(DdbValue.Bin(token))
      encoded.get(schema.message) shouldBe Some(DdbValue.Bin(written.message.toVector))
      codec.decode(encoded) match {
        case Right(decoded) =>
          decoded.message.toSeq shouldBe written.message.toSeq
          decoded.tags shouldBe written.tags
        case Left(error) => fail(s"the row did not decode: $error")
      }
      codec.encode(written, key).get(schema.writeToken) shouldBe None
    }
  }
}
