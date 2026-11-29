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

import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{ AttributeName, IndexName, TableName, TableSpec }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.{ JournalColumnsDefConfig, JournalPluginConfig }

final case class JournalSchema(
    table: TableName,
    journalRowsIndex: IndexName,
    partitionKey: AttributeName,
    sortKey: AttributeName,
    persistenceId: AttributeName,
    sequenceNr: AttributeName,
    deleted: AttributeName,
    message: AttributeName,
    ordering: AttributeName,
    tags: AttributeName
) {

  // The check below needs the write-token name, which is not one of the ten fields, so the factory and `copy` hand it
  // in through a ThreadLocal of the companion (docs/design/journal-schema-write-token-check.md). Keep this val the
  // first statement of the body: a statement before it that builds a schema would take the name, and a check before
  // it would read null.
  private val writeTokenName: AttributeName = JournalSchema.takeHandedWriteTokenName()

  JournalSchema.requireWriteTokenOfItsOwn(this)

  /** The name of the attribute that carries the mark of one write. The factory in the companion sets it from the
    * columns config; a schema built directly from the column names carries the default name.
    */
  def writeToken: AttributeName = writeTokenName

  def tableSpec: TableSpec = JournalTableSpec.of(this)

  /** A copy of this schema with the given column names; the copy names the same write-token column as this schema. */
  def copy(
      table: TableName = this.table,
      journalRowsIndex: IndexName = this.journalRowsIndex,
      partitionKey: AttributeName = this.partitionKey,
      sortKey: AttributeName = this.sortKey,
      persistenceId: AttributeName = this.persistenceId,
      sequenceNr: AttributeName = this.sequenceNr,
      deleted: AttributeName = this.deleted,
      message: AttributeName = this.message,
      ordering: AttributeName = this.ordering,
      tags: AttributeName = this.tags
  ): JournalSchema =
    JournalSchema.build(
      writeTokenName.value,
      table,
      journalRowsIndex,
      partitionKey,
      sortKey,
      persistenceId,
      sequenceNr,
      deleted,
      message,
      ordering,
      tags
    )

  override def equals(other: Any): Boolean = other match {
    case that: JournalSchema =>
      this.table == that.table &&
      this.journalRowsIndex == that.journalRowsIndex &&
      this.partitionKey == that.partitionKey &&
      this.sortKey == that.sortKey &&
      this.persistenceId == that.persistenceId &&
      this.sequenceNr == that.sequenceNr &&
      this.deleted == that.deleted &&
      this.message == that.message &&
      this.ordering == that.ordering &&
      this.tags == that.tags &&
      this.writeToken == that.writeToken
    case _ => false
  }

  override def hashCode: Int = {
    val names = Seq(
      table,
      journalRowsIndex,
      partitionKey,
      sortKey,
      persistenceId,
      sequenceNr,
      deleted,
      message,
      ordering,
      tags,
      writeToken
    )
    names.foldLeft(1) { (result, name) => 31 * result + name.## }
  }
}

object JournalSchema {

  // Carries the write-token name from `build` to the first statement of the body of the class, on one thread
  // (docs/design/journal-schema-write-token-check.md). Declare no val that builds a JournalSchema before this one:
  // the body would run while this field is still null.
  private val handedWriteTokenName = new ThreadLocal[String]

  val defaultWriteToken: AttributeName = AttributeName("write-token")

  private def takeHandedWriteTokenName(): AttributeName = {
    val name = handedWriteTokenName.get()
    handedWriteTokenName.remove()
    if (name == null) defaultWriteToken else AttributeName(name)
  }

  // Takes values, not a by-name block: the caller evaluates every argument before the name is set, so a schema built
  // inside them cannot take it. The name is removed twice, as the body reads it and here in `finally`.
  private def build(
      writeTokenName: String,
      table: TableName,
      journalRowsIndex: IndexName,
      partitionKey: AttributeName,
      sortKey: AttributeName,
      persistenceId: AttributeName,
      sequenceNr: AttributeName,
      deleted: AttributeName,
      message: AttributeName,
      ordering: AttributeName,
      tags: AttributeName
  ): JournalSchema = {
    handedWriteTokenName.set(writeTokenName)
    try {
      new JournalSchema(
        table,
        journalRowsIndex,
        partitionKey,
        sortKey,
        persistenceId,
        sequenceNr,
        deleted,
        message,
        ordering,
        tags
      )
    } finally {
      handedWriteTokenName.remove()
    }
  }

  def apply(
      tableName: String,
      journalRowsIndexName: String,
      columns: JournalColumnsDefConfig
  ): JournalSchema =
    build(
      columns.writeTokenColumnName,
      TableName(tableName),
      IndexName(journalRowsIndexName),
      AttributeName(columns.partitionKeyColumnName),
      AttributeName(columns.sortKeyColumnName),
      AttributeName(columns.persistenceIdColumnName),
      AttributeName(columns.sequenceNrColumnName),
      AttributeName(columns.deletedColumnName),
      AttributeName(columns.messageColumnName),
      AttributeName(columns.orderingColumnName),
      AttributeName(columns.tagsColumnName)
    )

  /** Refuses a schema whose write-token column shares its name with another column, or has no name: such a schema would
    * write the mark of a write over that column, or under a name that DynamoDB refuses. The names are compared as
    * DynamoDB compares attribute names, with the case distinguished.
    */
  private def requireWriteTokenOfItsOwn(schema: JournalSchema): Unit =
    JournalColumnsDefConfig.requireWriteTokenColumnOfItsOwn(
      schema.writeToken.value,
      Seq(
        JournalColumnsDefConfig.partitionKeyColumnNameKey  -> schema.partitionKey.value,
        JournalColumnsDefConfig.sortKeyColumnNameKey       -> schema.sortKey.value,
        JournalColumnsDefConfig.persistenceIdColumnNameKey -> schema.persistenceId.value,
        JournalColumnsDefConfig.sequenceNrColumnNameKey    -> schema.sequenceNr.value,
        JournalColumnsDefConfig.deletedColumnNameKey       -> schema.deleted.value,
        JournalColumnsDefConfig.messageColumnNameKey       -> schema.message.value,
        JournalColumnsDefConfig.orderingColumnNameKey      -> schema.ordering.value,
        JournalColumnsDefConfig.tagsColumnNameKey          -> schema.tags.value
      )
    )

  def fromPluginConfig(config: JournalPluginConfig): JournalSchema =
    JournalSchema(config.tableName, config.getJournalRowsIndexName, config.columnsDefConfig)
}
