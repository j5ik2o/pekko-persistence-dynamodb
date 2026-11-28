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

import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.WriteTokenColumnSupport
import com.typesafe.config.ConfigFactory
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** C1 to C4 and C6 of the design of the check (#1026): the columns config refuses, in its own body, a write-token
  * column that shares its name with another column or has no name. `DynamoDBItemSizeCalculator.journalItemSize` and
  * `JournalWritePlan.plan` take the columns config without a schema, so the check of the schema does not cover them. C5
  * (`JournalPluginConfig.fromConfig`) is in journal-v2, whose test class path has the classes that it checks.
  */
final class JournalColumnsDefConfigSpec extends AnyFreeSpec with Matchers {

  private val W = WriteTokenColumnSupport

  private val configuredName = "mark-of-write"

  /** A name that no key contains, so the text must carry the shared name itself. */
  private val sharedName = Seq("shared", "journal", "column").mkString("-")

  private def expectClash(key: String, name: String)(build: => JournalColumnsDefConfig): Unit = {
    val failure = intercept[IllegalArgumentException](build)
    failure.getMessage shouldBe W.clashMessage(key, name)
  }

  private def fromConfig(overrides: String): JournalColumnsDefConfig =
    JournalColumnsDefConfig.fromConfig(
      ConfigFactory
        .parseString(overrides)
        .withFallback(ConfigFactory.defaultReference().getConfig("j5ik2o.dynamo-db-journal.columns-def"))
    )

  "C1: the constructor with no write-token column set refuses a column named as the default write-token column" - {
    for (key <- W.otherColumnKeys) {
      s"naming $key" in {
        expectClash(key, W.defaultTokenName)(W.columnsOf(W.baseNames.updated(key, W.defaultTokenName), None))
      }
    }
  }

  "C2: the constructor refuses a column named as the write-token column of its source config" - {
    for (key <- W.otherColumnKeys) {
      s"naming $key" in {
        expectClash(key, sharedName)(W.columnsOf(W.baseNames.updated(key, sharedName), Some(sharedName)))
      }
    }
  }

  "C2: the constructor refuses a write-token column with an empty name" in {
    val failure = intercept[IllegalArgumentException](W.columnsOf(W.baseNames, Some("")))
    failure.getMessage shouldBe W.emptyMessage
  }

  "C3: a copy refuses a column named as the write-token column" - {
    for (key <- W.otherColumnKeys) {
      s"naming $key, with the default write-token column" in {
        val columns = W.columnsOf(W.baseNames, None)
        expectClash(key, W.defaultTokenName)(W.copyWith(columns, key, columns.writeTokenColumnName))
      }
      s"naming $key, with the write-token column set" in {
        val columns = W.columnsOf(W.baseNames, Some(configuredName))
        expectClash(key, configuredName)(W.copyWith(columns, key, columns.writeTokenColumnName))
      }
    }
  }

  "C4: fromConfig refuses the columns when it reads them, before a schema is built" - {
    for (key <- W.otherColumnKeys) {
      s"$key named as the default write-token column" in {
        expectClash(key, W.defaultTokenName)(fromConfig(key + " = \"" + W.defaultTokenName + "\""))
      }
      s"$key named as the write-token column that is set" in {
        expectClash(key, sharedName) {
          fromConfig(
            key + " = \"" + sharedName + "\"\n" + JournalColumnsDefConfig.writeTokenColumnNameKey + " = \"" +
            sharedName + "\""
          )
        }
      }
    }
    "an empty write-token column" in {
      val failure =
        intercept[IllegalArgumentException](fromConfig(JournalColumnsDefConfig.writeTokenColumnNameKey + " = \"\""))
      failure.getMessage shouldBe W.emptyMessage
    }
  }

  "C6: fromConfig reads the columns whose names the write-token column does not share" - {
    "the reference config" in {
      fromConfig("").writeTokenColumnName shouldBe W.defaultTokenName
    }
    for (key <- W.otherColumnKeys) {
      s"the fix: $key named write-token, with the write-token column set to another name" in {
        val columns = fromConfig(
          key + " = \"" + W.defaultTokenName + "\"\n" + JournalColumnsDefConfig.writeTokenColumnNameKey + " = \"" +
          configuredName + "\""
        )
        columns.writeTokenColumnName shouldBe configuredName
        columns.copy(sourceConfig = columns.sourceConfig).writeTokenColumnName shouldBe configuredName
      }
      s"$key named as the default write-token column in other case" in {
        fromConfig(key + " = \"Write-Token\"").writeTokenColumnName shouldBe W.defaultTokenName
      }
    }
  }
}
