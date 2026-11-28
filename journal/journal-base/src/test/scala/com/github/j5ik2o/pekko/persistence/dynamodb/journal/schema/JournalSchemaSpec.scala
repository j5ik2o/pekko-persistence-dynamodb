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

import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{ AttributeName, TableName }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalColumnsDefConfig
import com.typesafe.config.ConfigFactory
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** Issue #1026: the name of the column of the write-token (`columns-def.write-token-column-name`) is part of the
  * schema, so every schema derived from a configured one names the same column.
  */
final class JournalSchemaSpec extends AnyFreeSpec with Matchers {

  private val configuredName = "mark-of-write"

  private val columns: JournalColumnsDefConfig = JournalColumnsDefConfig.fromConfig(
    ConfigFactory
      .parseString(s"""write-token-column-name = "$configuredName"""")
      .withFallback(ConfigFactory.defaultReference().getConfig("j5ik2o.dynamo-db-journal.columns-def"))
  )

  private val configured: JournalSchema = JournalSchema("Journal", "GetJournalRowsIndex", columns)

  "the factory takes the write-token column from the columns config" in {
    columns.writeTokenColumnName shouldBe configuredName
    configured.writeToken shouldBe AttributeName(configuredName)
  }

  "a copy of the columns config keeps the write-token column" in {
    columns.copy(tagsColumnName = "labels").writeTokenColumnName shouldBe configuredName
  }

  "a copy of a configured schema keeps the write-token column" in {
    configured.copy().writeToken shouldBe AttributeName(configuredName)
    configured.copy(table = TableName("OtherJournal")).writeToken shouldBe AttributeName(configuredName)
    configured.copy(tags = AttributeName("labels")).writeToken shouldBe AttributeName(configuredName)
  }

  "two schemas that name different write-token columns are not equal" in {
    val byDefault = JournalSchema(
      "Journal",
      "GetJournalRowsIndex",
      columns.copy(sourceConfig = ConfigFactory.empty())
    )
    byDefault.writeToken shouldBe JournalSchema.defaultWriteToken
    configured should not equal byDefault
  }

  // --- the write-token column must not be another column (review of #1055) ----------------------------------------

  /** The keys of the columns that the write-token column must not share a name with. */
  private val otherColumnKeys: Seq[String] = Seq(
    JournalColumnsDefConfig.partitionKeyColumnNameKey,
    JournalColumnsDefConfig.sortKeyColumnNameKey,
    JournalColumnsDefConfig.persistenceIdColumnNameKey,
    JournalColumnsDefConfig.sequenceNrColumnNameKey,
    JournalColumnsDefConfig.deletedColumnNameKey,
    JournalColumnsDefConfig.messageColumnNameKey,
    JournalColumnsDefConfig.orderingColumnNameKey,
    JournalColumnsDefConfig.tagsColumnNameKey
  )

  /** Builds the schema from `columns-def` as the journal does when it starts, with `overrides` over the reference. */
  private def schemaOf(overrides: String): JournalSchema =
    JournalSchema(
      "Journal",
      "GetJournalRowsIndex",
      JournalColumnsDefConfig.fromConfig(
        ConfigFactory
          .parseString(overrides)
          .withFallback(ConfigFactory.defaultReference().getConfig("j5ik2o.dynamo-db-journal.columns-def"))
      )
    )

  /** The failure of building the schema; the journal stops at its start with it, before anything is written. */
  private def refusal(overrides: String): RuntimeException =
    intercept[RuntimeException](schemaOf(overrides))

  /** The message names the key that shares the name, the name itself, and the key to set to another name. */
  private def expectGuidance(failure: RuntimeException, key: String, name: String): Unit = {
    val message = Option(failure.getMessage).getOrElse("")
    withClue(s"the message <$message> names the key that shares the name: ")(message should include(key))
    withClue(s"the message <$message> names the shared name: ")(message should include(name))
    withClue(s"the message <$message> tells to set the write-token column to another name: ") {
      message should include(JournalColumnsDefConfig.writeTokenColumnNameKey)
    }
  }

  "a columns config whose column has the default name of the write-token column, with no write-token column set" - {
    for (key <- otherColumnKeys) {
      s"is refused when the schema is built, naming $key" in {
        val name = JournalColumnsDefConfig.defaultWriteTokenColumnName
        expectGuidance(refusal(s"""$key = "$name""""), key, name)
      }
    }
  }

  "a columns config whose write-token column is set to the name of another column" - {
    for (key <- otherColumnKeys) {
      s"is refused when the schema is built, naming $key" in {
        // A name that no key contains, so the message must name the shared name itself.
        val name = Seq("shared", "journal", "column").mkString("-")
        expectGuidance(
          refusal(s"""$key = "$name"
                     |${JournalColumnsDefConfig.writeTokenColumnNameKey} = "$name"""".stripMargin),
          key,
          name
        )
      }
    }
  }

  "a columns config whose write-token column shares no name with another column builds the schema" in {
    schemaOf(s"""${JournalColumnsDefConfig.writeTokenColumnNameKey} = "$configuredName"""").writeToken shouldBe
    AttributeName(configuredName)
    schemaOf("").writeToken shouldBe JournalSchema.defaultWriteToken
  }

  "a columns config that keeps an existing column named as the default write-token column builds the schema" - {
    for (key <- otherColumnKeys) {
      s"when the write-token column is set to another name, with $key named as the default" in {
        val name = JournalColumnsDefConfig.defaultWriteTokenColumnName
        val schema = schemaOf(s"""$key = "$name"
                                 |${JournalColumnsDefConfig.writeTokenColumnNameKey} = "$configuredName"""".stripMargin)
        schema.writeToken shouldBe AttributeName(configuredName)
        withClue(s"the column of $key keeps the name it was set to: ") {
          columnOf(schema, key) shouldBe AttributeName(name)
        }
      }
    }
  }

  "the names of the columns are compared with the case distinguished, as DynamoDB compares attribute names" - {
    for (key <- otherColumnKeys) {
      s"so $key named as the default write-token column in other case shares no name with it" in {
        val name   = JournalColumnsDefConfig.defaultWriteTokenColumnName.split('-').map(_.capitalize).mkString("-")
        val schema = schemaOf(s"""$key = "$name"""")
        schema.writeToken shouldBe JournalSchema.defaultWriteToken
        columnOf(schema, key) shouldBe AttributeName(name)
      }
    }
  }

  "a columns config whose write-token column has an empty name is refused when the schema is built" in {
    val failure = refusal(JournalColumnsDefConfig.writeTokenColumnNameKey + " = \"\"")
    val message = Option(failure.getMessage).getOrElse("")
    withClue(s"the message <$message> names the key of the write-token column: ") {
      message should include(JournalColumnsDefConfig.writeTokenColumnNameKey)
    }
  }

  /** The column of the schema that the config key `key` names. */
  private def columnOf(schema: JournalSchema, key: String): AttributeName = key match {
    case JournalColumnsDefConfig.partitionKeyColumnNameKey  => schema.partitionKey
    case JournalColumnsDefConfig.sortKeyColumnNameKey       => schema.sortKey
    case JournalColumnsDefConfig.persistenceIdColumnNameKey => schema.persistenceId
    case JournalColumnsDefConfig.sequenceNrColumnNameKey    => schema.sequenceNr
    case JournalColumnsDefConfig.deletedColumnNameKey       => schema.deleted
    case JournalColumnsDefConfig.messageColumnNameKey       => schema.message
    case JournalColumnsDefConfig.orderingColumnNameKey      => schema.ordering
    case JournalColumnsDefConfig.tagsColumnNameKey          => schema.tags
    case other                                              => fail(s"no column for the key $other")
  }
}
