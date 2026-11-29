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
import com.typesafe.config.ConfigFactory

/** The ways to build a schema and a columns config with chosen column names, and the refusals that #1026 asks for when
  * the write-token column shares its name with another column (design of the check, section 4).
  */
object WriteTokenColumnSupport {

  import JournalColumnsDefConfig._

  /** The keys of the eight columns that the write-token column must not share a name with, in the order of the check.
    */
  val otherColumnKeys: Seq[String] = Seq(
    partitionKeyColumnNameKey,
    sortKeyColumnNameKey,
    persistenceIdColumnNameKey,
    sequenceNrColumnNameKey,
    deletedColumnNameKey,
    messageColumnNameKey,
    orderingColumnNameKey,
    tagsColumnNameKey
  )

  /** The names of the eight columns of `JournalTestSupport.schema`, none of them the name of a write-token column. */
  val baseNames: Map[String, String] = Map(
    partitionKeyColumnNameKey  -> "pkey",
    sortKeyColumnNameKey       -> "skey",
    persistenceIdColumnNameKey -> "persistence-id",
    sequenceNrColumnNameKey    -> "sequence-nr",
    deletedColumnNameKey       -> "deleted",
    messageColumnNameKey       -> "message",
    orderingColumnNameKey      -> "ordering",
    tagsColumnNameKey          -> "tags"
  )

  val defaultTokenName: String = defaultWriteTokenColumnName

  /** The refusal of a column that shares its name with the write-token column, with the keys as a user writes them
    * under the journal config (`columns-def.<key>`), as decided for #1055.
    */
  def clashMessage(key: String, name: String): String =
    s"the column of columns-def.$key and the column of columns-def.$writeTokenColumnNameKey have the same name " +
    "\"" + name + "\"; set " + s"columns-def.$writeTokenColumnNameKey to another name"

  /** The refusal of an empty write-token column, with the key as a user writes it (`columns-def.<key>`). */
  val emptyMessage: String =
    s"the columns-def.$writeTokenColumnNameKey is empty; " +
    s"set columns-def.$writeTokenColumnNameKey to the name of a column of its own"

  val tableName: String = "Journal"
  val indexName: String = "GetJournalRowsIndex"

  /** A schema built with the public constructor of ten column names. */
  def construct(names: Map[String, String]): JournalSchema =
    new JournalSchema(
      TableName(tableName),
      IndexName(indexName),
      AttributeName(names(partitionKeyColumnNameKey)),
      AttributeName(names(sortKeyColumnNameKey)),
      AttributeName(names(persistenceIdColumnNameKey)),
      AttributeName(names(sequenceNrColumnNameKey)),
      AttributeName(names(deletedColumnNameKey)),
      AttributeName(names(messageColumnNameKey)),
      AttributeName(names(orderingColumnNameKey)),
      AttributeName(names(tagsColumnNameKey))
    )

  /** A schema built with the apply of ten column names that the compiler synthesizes for the case class. */
  def applyOf(names: Map[String, String]): JournalSchema =
    JournalSchema(
      TableName(tableName),
      IndexName(indexName),
      AttributeName(names(partitionKeyColumnNameKey)),
      AttributeName(names(sortKeyColumnNameKey)),
      AttributeName(names(persistenceIdColumnNameKey)),
      AttributeName(names(sequenceNrColumnNameKey)),
      AttributeName(names(deletedColumnNameKey)),
      AttributeName(names(messageColumnNameKey)),
      AttributeName(names(orderingColumnNameKey)),
      AttributeName(names(tagsColumnNameKey))
    )

  /** The columns config with the eight names given; `token` sets `write-token-column-name` in its source config. */
  def columnsOf(names: Map[String, String], token: Option[String]): JournalColumnsDefConfig =
    JournalColumnsDefConfig(
      sourceConfig =
        token.fold(ConfigFactory.empty())(t => ConfigFactory.parseString(writeTokenColumnNameKey + " = \"" + t + "\"")),
      partitionKeyColumnName = names(partitionKeyColumnNameKey),
      sortKeyColumnName = names(sortKeyColumnNameKey),
      persistenceIdColumnName = names(persistenceIdColumnNameKey),
      sequenceNrColumnName = names(sequenceNrColumnNameKey),
      deletedColumnName = names(deletedColumnNameKey),
      messageColumnName = names(messageColumnNameKey),
      orderingColumnName = names(orderingColumnNameKey),
      tagsColumnName = names(tagsColumnNameKey)
    )

  /** A schema built with the factory of the companion from the columns config, as the journal builds it. */
  def factoryOf(columns: JournalColumnsDefConfig): JournalSchema =
    JournalSchema(tableName, indexName, columns)

  /** A copy of the schema with the column of `key` named `name`. */
  def copyWith(schema: JournalSchema, key: String, name: String): JournalSchema = {
    val n = AttributeName(name)
    key match {
      case `partitionKeyColumnNameKey`  => schema.copy(partitionKey = n)
      case `sortKeyColumnNameKey`       => schema.copy(sortKey = n)
      case `persistenceIdColumnNameKey` => schema.copy(persistenceId = n)
      case `sequenceNrColumnNameKey`    => schema.copy(sequenceNr = n)
      case `deletedColumnNameKey`       => schema.copy(deleted = n)
      case `messageColumnNameKey`       => schema.copy(message = n)
      case `orderingColumnNameKey`      => schema.copy(ordering = n)
      case `tagsColumnNameKey`          => schema.copy(tags = n)
      case other                        => throw new IllegalStateException(s"no column for the key $other")
    }
  }

  /** A copy of the columns config with the column of `key` named `name`. */
  def copyWith(columns: JournalColumnsDefConfig, key: String, name: String): JournalColumnsDefConfig =
    key match {
      case `partitionKeyColumnNameKey`  => columns.copy(partitionKeyColumnName = name)
      case `sortKeyColumnNameKey`       => columns.copy(sortKeyColumnName = name)
      case `persistenceIdColumnNameKey` => columns.copy(persistenceIdColumnName = name)
      case `sequenceNrColumnNameKey`    => columns.copy(sequenceNrColumnName = name)
      case `deletedColumnNameKey`       => columns.copy(deletedColumnName = name)
      case `messageColumnNameKey`       => columns.copy(messageColumnName = name)
      case `orderingColumnNameKey`      => columns.copy(orderingColumnName = name)
      case `tagsColumnNameKey`          => columns.copy(tagsColumnName = name)
      case other                        => throw new IllegalStateException(s"no column for the key $other")
    }

  /** The column of the schema that the config key `key` names. */
  def columnOf(schema: JournalSchema, key: String): AttributeName = key match {
    case `partitionKeyColumnNameKey`  => schema.partitionKey
    case `sortKeyColumnNameKey`       => schema.sortKey
    case `persistenceIdColumnNameKey` => schema.persistenceId
    case `sequenceNrColumnNameKey`    => schema.sequenceNr
    case `deletedColumnNameKey`       => schema.deleted
    case `messageColumnNameKey`       => schema.message
    case `orderingColumnNameKey`      => schema.ordering
    case `tagsColumnNameKey`          => schema.tags
    case other                        => throw new IllegalStateException(s"no column for the key $other")
  }

  /** A key other than `key`, to change a column that does not take part in the clash. */
  def anotherKey(key: String): String =
    if (key == tagsColumnNameKey) messageColumnNameKey else tagsColumnNameKey
}
