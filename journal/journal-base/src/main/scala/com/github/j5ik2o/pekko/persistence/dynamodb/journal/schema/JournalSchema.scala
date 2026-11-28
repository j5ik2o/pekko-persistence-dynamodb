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

  private var customWriteToken: Option[AttributeName] = None

  /** The name of the attribute that carries the mark of one write. The factory in the companion sets it from the
    * columns config; a schema built directly from the column names carries the default name.
    */
  def writeToken: AttributeName = customWriteToken.getOrElse(JournalSchema.defaultWriteToken)

  def tableSpec: TableSpec = JournalTableSpec.of(this)
}

object JournalSchema {

  val defaultWriteToken: AttributeName = AttributeName("write-token")

  def apply(
      tableName: String,
      journalRowsIndexName: String,
      columns: JournalColumnsDefConfig
  ): JournalSchema = {
    val schema = JournalSchema(
      table = TableName(tableName),
      journalRowsIndex = IndexName(journalRowsIndexName),
      partitionKey = AttributeName(columns.partitionKeyColumnName),
      sortKey = AttributeName(columns.sortKeyColumnName),
      persistenceId = AttributeName(columns.persistenceIdColumnName),
      sequenceNr = AttributeName(columns.sequenceNrColumnName),
      deleted = AttributeName(columns.deletedColumnName),
      message = AttributeName(columns.messageColumnName),
      ordering = AttributeName(columns.orderingColumnName),
      tags = AttributeName(columns.tagsColumnName)
    )
    schema.customWriteToken = Some(AttributeName(columns.writeTokenColumnName))
    schema
  }

  def fromPluginConfig(config: JournalPluginConfig): JournalSchema =
    JournalSchema(config.tableName, config.getJournalRowsIndexName, config.columnsDefConfig)
}
