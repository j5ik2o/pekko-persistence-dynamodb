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

import com.typesafe.config.{ Config, ConfigFactory }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** C5 of the design of the check (#1026): `JournalPluginConfig.fromConfig`, which the journal, the migrations, and the
  * preflight call first, refuses a `columns-def` whose write-token column shares its name with another column when it
  * reads the config. The test is in journal-v2 because `fromConfig` checks classes that the test class path of
  * journal-base does not have.
  */
final class JournalColumnsDefPluginConfigSpec extends AnyFreeSpec with Matchers {

  import JournalColumnsDefConfig._

  private lazy val defaults: Config = ConfigFactory.load().getConfig("j5ik2o.dynamo-db-journal")

  private def pluginConfigOf(columnsDef: String): JournalPluginConfig =
    JournalPluginConfig.fromConfig(ConfigFactory.parseString(columnsDef).withFallback(defaults))

  private val tokenName = defaultWriteTokenColumnName

  /** The refusal, word for word as `requireWriteTokenOfItsOwn` writes it at b7454d0c; the design keeps the wording. */
  private def clashMessage(key: String, name: String): String =
    s"the column of $key and the column of $writeTokenColumnNameKey have the same name " + "\"" + name + "\"; set " +
    s"$writeTokenColumnNameKey to another name"

  private val otherColumnKeys: Seq[String] = Seq(
    partitionKeyColumnNameKey,
    sortKeyColumnNameKey,
    persistenceIdColumnNameKey,
    sequenceNrColumnNameKey,
    deletedColumnNameKey,
    messageColumnNameKey,
    orderingColumnNameKey,
    tagsColumnNameKey
  )

  "C5: JournalPluginConfig.fromConfig refuses a column of columns-def named as the write-token column" - {
    for (key <- otherColumnKeys) {
      s"naming $key" in {
        val failure = intercept[IllegalArgumentException] {
          pluginConfigOf("columns-def." + key + " = \"" + tokenName + "\"")
        }
        failure.getMessage shouldBe clashMessage(key, tokenName)
      }
    }
  }

  "C5: JournalPluginConfig.fromConfig reads the columns-def of the reference and of the fix" in {
    pluginConfigOf("").columnsDefConfig.writeTokenColumnName shouldBe tokenName
    val fixed = pluginConfigOf(
      "columns-def." + messageColumnNameKey + " = \"" + tokenName + "\"\ncolumns-def." + writeTokenColumnNameKey +
      " = \"mark-of-write\""
    )
    fixed.columnsDefConfig.messageColumnName shouldBe tokenName
    fixed.columnsDefConfig.writeTokenColumnName shouldBe "mark-of-write"
  }
}
