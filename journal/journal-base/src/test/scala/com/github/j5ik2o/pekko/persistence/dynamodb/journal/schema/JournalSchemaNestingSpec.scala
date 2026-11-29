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

import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{ AttributeName, IndexName, TableName }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalColumnsDefConfig
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/** #1026, review of the hand-over of the write-token column (N3 to N5): a schema built while the arguments of another
  * build are evaluated (of the factory, of a copy, or of the constructor) takes its own write-token column, and the
  * outer schema takes its own, not the default one and not the inner one.
  */
final class JournalSchemaNestingSpec extends AnyFreeSpec with Matchers {

  import JournalColumnsDefConfig.{ messageColumnNameKey, tagsColumnNameKey }

  private val W = WriteTokenColumnSupport

  private def configuredWith(token: String): JournalColumnsDefConfig = W.columnsOf(W.baseNames, Some(token))

  /** A columns config of the fix: the message column is named write-token, the write-token column `token`. */
  private def fixedWith(token: String): JournalColumnsDefConfig =
    W.columnsOf(W.baseNames.updated(messageColumnNameKey, W.defaultTokenName), Some(token))

  "N3: the arguments of a copy build schemas with the factory and the constructor" in {
    val outer                 = W.factoryOf(fixedWith("outer-mark"))
    var inner: JournalSchema  = null
    var direct: JournalSchema = null
    val copied = outer.copy(tags = {
      inner = W.factoryOf(fixedWith("inner-mark"))
      direct = W.construct(W.baseNames)
      AttributeName("labels")
    })
    copied.writeToken shouldBe AttributeName("outer-mark")
    copied.message shouldBe AttributeName(W.defaultTokenName)
    inner.writeToken shouldBe AttributeName("inner-mark")
    direct.writeToken shouldBe JournalSchema.defaultWriteToken
  }

  "N4: the arguments of a copy copy another configured schema" in {
    val a = W.factoryOf(configuredWith("mark-a"))
    val b = W.factoryOf(configuredWith("mark-b"))
    val copied = a.copy(tags = {
      val bb = b.copy(tags = AttributeName("x"))
      AttributeName(bb.writeToken.value + "-tags")
    })
    copied.writeToken shouldBe AttributeName("mark-a")
    copied.tags shouldBe AttributeName("mark-b-tags")
  }

  "N4: a copy of a copy, each nested in the arguments of the other, keeps each name" in {
    val a = W.factoryOf(fixedWith("mark-a"))
    val b = W.factoryOf(fixedWith("mark-b"))
    val copied = a.copy(table = {
      val bb = b.copy(table = {
        val aa = a.copy(table = TableName("A2"))
        TableName(aa.writeToken.value + "-in-b")
      })
      TableName(bb.writeToken.value + "/" + bb.table.value)
    })
    copied.writeToken shouldBe AttributeName("mark-a")
    copied.table shouldBe TableName("mark-b/mark-a-in-b")
  }

  "N5: the arguments of the factory build another schema with the factory" in {
    var inner: JournalSchema = null
    val outer = JournalSchema(
      {
        inner = W.factoryOf(fixedWith("inner-mark"))
        W.tableName
      },
      W.indexName, {
        val built = W.factoryOf(configuredWith("other-mark")).copy(tags = AttributeName("labels"))
        built.writeToken shouldBe AttributeName("other-mark")
        fixedWith("outer-mark")
      }
    )
    outer.writeToken shouldBe AttributeName("outer-mark")
    outer.message shouldBe AttributeName(W.defaultTokenName)
    inner.writeToken shouldBe AttributeName("inner-mark")
  }

  "N5: the arguments of the constructor build a configured schema, and the constructed schema names the default" in {
    var inner: JournalSchema = null
    val names                = W.baseNames
    val outer = W.construct(
      names.updated(
        tagsColumnNameKey, {
          inner = W.factoryOf(configuredWith("inner-mark")).copy(table = TableName("Other"))
          names(tagsColumnNameKey)
        }
      )
    )
    outer.writeToken shouldBe JournalSchema.defaultWriteToken
    inner.writeToken shouldBe AttributeName("inner-mark")
  }

  "N5: the arguments of the constructor build a configured schema, and the constructor still refuses write-token" in {
    val failure = intercept[IllegalArgumentException] {
      new JournalSchema(
        TableName(W.tableName),
        IndexName(W.indexName),
        AttributeName(W.baseNames(JournalColumnsDefConfig.partitionKeyColumnNameKey)),
        AttributeName(W.baseNames(JournalColumnsDefConfig.sortKeyColumnNameKey)),
        AttributeName(W.baseNames(JournalColumnsDefConfig.persistenceIdColumnNameKey)),
        AttributeName(W.baseNames(JournalColumnsDefConfig.sequenceNrColumnNameKey)),
        AttributeName(W.baseNames(JournalColumnsDefConfig.deletedColumnNameKey)), {
          W.factoryOf(fixedWith("inner-mark")).copy(table = TableName("Other"))
          AttributeName(W.defaultTokenName)
        },
        AttributeName(W.baseNames(JournalColumnsDefConfig.orderingColumnNameKey)),
        AttributeName(W.baseNames(JournalColumnsDefConfig.tagsColumnNameKey))
      )
    }
    failure.getMessage shouldBe W.clashMessage(messageColumnNameKey, W.defaultTokenName)
  }
}
