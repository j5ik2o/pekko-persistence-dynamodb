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

import scala.deriving.Mirror

/** S9 of the design of the check (#1026): Scala 3 builds a case class from a tuple with `Mirror.fromProduct`, which
  * runs the constructor, so the check in the body of the schema refuses it as it refuses the constructor.
  */
final class JournalSchemaMirrorSpec extends AnyFreeSpec with Matchers {

  private val W = WriteTokenColumnSupport

  private def tupleOf(names: Map[String, String]) = {
    import JournalColumnsDefConfig._
    (
      TableName(W.tableName),
      IndexName(W.indexName),
      AttributeName(names(partitionKeyColumnNameKey)),
      AttributeName(names(sortKeyColumnNameKey)),
      AttributeName(names(persistenceIdColumnNameKey)),
      AttributeName(names(sequenceNrColumnNameKey)),
      AttributeName(names(deletedColumnNameKey)),
      AttributeName(names(messageColumnNameKey)),
      AttributeName(names(orderingColumnNameKey)),
      AttributeName(names(tagsColumnNameKey))
    )
  }

  private val mirror = summon[Mirror.ProductOf[JournalSchema]]

  "S9: Mirror.fromProduct refuses a column named as the default write-token column" - {
    for (key <- W.otherColumnKeys) {
      s"naming $key" in {
        val failure = intercept[IllegalArgumentException] {
          mirror.fromProduct(tupleOf(W.baseNames.updated(key, W.defaultTokenName)))
        }
        failure.getMessage shouldBe W.clashMessage(key, W.defaultTokenName)
      }
    }
  }

  "S9: Mirror.fromProduct builds a schema whose columns share no name with the write-token column" in {
    mirror.fromProduct(tupleOf(W.baseNames)).writeToken shouldBe JournalSchema.defaultWriteToken
  }
}
