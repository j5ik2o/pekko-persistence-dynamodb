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

  // --- the check in the body of the schema (design of the check, section 4, S1 to S8) --------------------------------
  //
  // The tests above build every schema through the factory, so after the change they stop at the check in the body of
  // the columns config. The tests below build the schema without a columns config, or copy one, so only the check in
  // the body of the schema can refuse it.

  private val W = WriteTokenColumnSupport

  /** The refusal of `build`, which must be an `IllegalArgumentException` with the text of the clash. */
  private def expectClash(key: String, name: String)(build: => JournalSchema): Unit = {
    val failure = intercept[IllegalArgumentException](build)
    failure.getMessage shouldBe W.clashMessage(key, name)
  }

  "S1: the constructor of ten column names refuses a column named as the default write-token column" - {
    for (key <- W.otherColumnKeys) {
      s"naming $key" in {
        expectClash(key, W.defaultTokenName)(W.construct(W.baseNames.updated(key, W.defaultTokenName)))
      }
    }
  }

  "S2: the synthesized apply of ten column names refuses a column named as the default write-token column" - {
    for (key <- W.otherColumnKeys) {
      s"naming $key" in {
        expectClash(key, W.defaultTokenName)(W.applyOf(W.baseNames.updated(key, W.defaultTokenName)))
      }
    }
  }

  "S3: the constructor of ten column names builds a schema with the default write-token column" in {
    W.construct(W.baseNames).writeToken shouldBe JournalSchema.defaultWriteToken
    W.applyOf(W.baseNames).writeToken shouldBe JournalSchema.defaultWriteToken
  }

  "S4: the constructor builds a schema whose column is named as the default write-token column in other case" - {
    for (key <- W.otherColumnKeys) {
      s"naming $key" in {
        val name   = "Write-Token"
        val schema = W.construct(W.baseNames.updated(key, name))
        schema.writeToken shouldBe JournalSchema.defaultWriteToken
        W.columnOf(schema, key) shouldBe AttributeName(name)
      }
    }
  }

  "S5: a copy of a schema built with the constructor refuses a column named as the default write-token column" - {
    for (key <- W.otherColumnKeys) {
      s"naming $key" in {
        val built = W.construct(W.baseNames)
        expectClash(key, W.defaultTokenName)(W.copyWith(built, key, W.defaultTokenName))
      }
    }
  }

  "S6: a copy of a schema built from columns-def refuses a column named as the configured write-token column" - {
    for (key <- W.otherColumnKeys) {
      s"naming $key" in {
        expectClash(key, configuredName)(W.copyWith(configured, key, configuredName))
      }
    }
  }

  "S7: a schema of the fix (a column named write-token, the write-token column named otherwise) keeps its name" - {
    for (key <- W.otherColumnKeys) {
      s"through the factory and its copies, with $key named write-token" in {
        val fixed  = W.factoryOf(W.columnsOf(W.baseNames.updated(key, W.defaultTokenName), Some(configuredName)))
        val copied = W.copyWith(fixed, W.anotherKey(key), "labels")
        val moved  = copied.copy(table = TableName("OtherJournal"))
        for (schema <- Seq(fixed, copied, moved)) {
          schema.writeToken shouldBe AttributeName(configuredName)
          W.columnOf(schema, key) shouldBe AttributeName(W.defaultTokenName)
        }
      }
    }
  }

  "S8: nothing is left on the thread after a copy is refused, or after a schema is built from columns-def" - {
    "the next schema built with the constructor names the default write-token column" in {
      intercept[IllegalArgumentException](configured.copy(message = AttributeName(configuredName)))
      W.factoryOf(columns)
      W.construct(W.baseNames).writeToken shouldBe JournalSchema.defaultWriteToken
    }
    "the next schema built with the constructor is still refused when a column is named write-token" in {
      intercept[IllegalArgumentException](configured.copy(message = AttributeName(configuredName)))
      W.factoryOf(columns)
      expectClash(JournalColumnsDefConfig.messageColumnNameKey, W.defaultTokenName) {
        W.construct(W.baseNames.updated(JournalColumnsDefConfig.messageColumnNameKey, W.defaultTokenName))
      }
    }
  }

  "E1: a copy of the schema of the fix, refused in the body of the schema, leaves nothing on the thread" - {
    val fixed = W.factoryOf(
      W.columnsOf(W.baseNames.updated(JournalColumnsDefConfig.messageColumnNameKey, W.defaultTokenName), Some("mark"))
    )
    "the copy is refused with the configured name" in {
      expectClash(JournalColumnsDefConfig.messageColumnNameKey, "mark")(fixed.copy(message = AttributeName("mark")))
    }
    "E1': after it, the constructor names the default write-token column" in {
      intercept[IllegalArgumentException](fixed.copy(message = AttributeName("mark")))
      W.construct(W.baseNames).writeToken shouldBe JournalSchema.defaultWriteToken
    }
    "E1'': after it, the constructor still refuses a column named write-token" in {
      intercept[IllegalArgumentException](fixed.copy(message = AttributeName("mark")))
      expectClash(JournalColumnsDefConfig.messageColumnNameKey, W.defaultTokenName) {
        W.construct(W.baseNames.updated(JournalColumnsDefConfig.messageColumnNameKey, W.defaultTokenName))
      }
    }
    "after it, a copy of another configured schema carries that schema's name" in {
      intercept[IllegalArgumentException](fixed.copy(message = AttributeName("mark")))
      configured.copy(tags = AttributeName("labels")).writeToken shouldBe AttributeName(configuredName)
    }
  }

  "E3: an argument of a copy that throws leaves nothing on the thread" in {
    an[IllegalStateException] should be thrownBy configured.copy(message = throw new IllegalStateException("boom"))
    W.construct(W.baseNames).writeToken shouldBe JournalSchema.defaultWriteToken
    configured.copy().writeToken shouldBe AttributeName(configuredName)
  }

  "E4: a schema built with the constructor and refused in its body leaves nothing on the thread" - {
    val clashing = W.baseNames.updated(JournalColumnsDefConfig.tagsColumnNameKey, W.defaultTokenName)
    "the refusal" in {
      expectClash(JournalColumnsDefConfig.tagsColumnNameKey, W.defaultTokenName)(W.construct(clashing))
    }
    "after it, a copy of a configured schema carries the configured name and the constructor the default name" in {
      try W.construct(clashing)
      catch { case _: IllegalArgumentException => () }
      configured.copy(tags = AttributeName("labels")).writeToken shouldBe AttributeName(configuredName)
      W.construct(W.baseNames).writeToken shouldBe JournalSchema.defaultWriteToken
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
