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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.head

import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ JournalRow, PartitionKey, SortKey }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.{
  JournalColumnsDefConfig,
  JournalHeadColumnsDefConfig
}

import java.nio.charset.StandardCharsets

/** Estimates the DynamoDB item size of the rows written by the JournalHead path.
  *
  * The estimate follows the documented DynamoDB rule: the attribute name length plus the attribute value length, 3
  * bytes of overhead for a list or map value, and one byte for each element of a list and each key-value pair of a map.
  * Numbers are rounded up, so the estimate never under-estimates. Rounding up means a write can be rejected a few bytes
  * before DynamoDB itself would reject it; that is safe, because the write is rejected before anything is sent and a
  * write that DynamoDB would refuse is never attempted.
  */
object DynamoDBItemSizeCalculator {

  private val ListOverheadBytes: Int              = 3
  private val ListElementOverheadBytes: Int       = 1
  private val MapOverheadBytes: Int               = 3
  private val MapEntryOverheadBytes: Int          = 1
  private val JournalHeadEventAttributeCount: Int = 2
  private val BooleanSizeBytes: Int               = 1

  /** The mark of one write is a 16-byte binary value; a new event carries it, a rewrite by a soft delete does not. */
  private val WriteTokenValueSizeBytes: Int = 16

  def stringSize(value: String): Int = value.getBytes(StandardCharsets.UTF_8).length

  /** Numbers take about (significant digits / 2) + 1 bytes; round up by one byte. */
  def numberSize(value: Long): Int = java.lang.Long.toString(value).length / 2 + 2

  def binarySize(value: Array[Byte]): Int = value.length

  def journalItemSize(
      row: JournalRow,
      columnsDefConfig: JournalColumnsDefConfig,
      partitionKey: String,
      sortKey: String
  ): Int =
    itemSize(row, columnsDefConfig, partitionKey, sortKey, countWriteToken = true)

  /** The size of the journal row that the transaction of the JournalHead path puts. That put writes the row without the
    * mark of a write, so the size counts no write-token, whatever the row.
    */
  def journalItemSizeWithoutWriteToken(
      row: JournalRow,
      columnsDefConfig: JournalColumnsDefConfig,
      partitionKey: String,
      sortKey: String
  ): Int =
    itemSize(row, columnsDefConfig, partitionKey, sortKey, countWriteToken = false)

  private def itemSize(
      row: JournalRow,
      columnsDefConfig: JournalColumnsDefConfig,
      partitionKey: String,
      sortKey: String,
      countWriteToken: Boolean
  ): Int = {
    val fixed =
      attributeSize(columnsDefConfig.partitionKeyColumnName, stringSize(partitionKey)) +
      attributeSize(columnsDefConfig.sortKeyColumnName, stringSize(sortKey)) +
      attributeSize(columnsDefConfig.persistenceIdColumnName, stringSize(row.persistenceId.asString)) +
      attributeSize(columnsDefConfig.sequenceNrColumnName, numberSize(row.sequenceNumber.value)) +
      attributeSize(columnsDefConfig.orderingColumnName, numberSize(row.ordering)) +
      attributeSize(columnsDefConfig.deletedColumnName, BooleanSizeBytes) +
      attributeSize(columnsDefConfig.messageColumnName, binarySize(row.message))
    val writeToken =
      if (countWriteToken && !row.deleted)
        attributeSize(columnsDefConfig.writeTokenColumnName, WriteTokenValueSizeBytes)
      else 0
    fixed + writeToken + row.tags.fold(0)(tags => attributeSize(columnsDefConfig.tagsColumnName, stringSize(tags)))
  }

  def journalHeadItemSize(head: JournalHeadRow, columnsDefConfig: JournalHeadColumnsDefConfig): Int = {
    val eventsSize = head.events.map { event =>
      val eventMapSize =
        attributeSize(columnsDefConfig.eventSequenceNrColumnName, numberSize(event.sequenceNumber.value)) +
        attributeSize(columnsDefConfig.eventMessageColumnName, binarySize(event.message)) +
        MapOverheadBytes +
        // DynamoDB charges one byte for each key-value pair of a map.
        JournalHeadEventAttributeCount * MapEntryOverheadBytes
      // DynamoDB charges one byte for each element of a list.
      eventMapSize + ListElementOverheadBytes
    }.sum
    attributeSize(columnsDefConfig.persistenceIdColumnName, stringSize(head.persistenceId.asString)) +
    attributeSize(columnsDefConfig.sequenceNrColumnName, numberSize(head.sequenceNumber.value)) +
    attributeSize(columnsDefConfig.eventsColumnName, eventsSize + ListOverheadBytes)
  }

  private def attributeSize(name: String, valueSize: Int): Int = stringSize(name) + valueSize

}

// Keep typed keys on a separate owner so Java can still resolve the public methods with null literals.
private[dynamodb] object JournalRowSize {
  def withWriteToken(
      row: JournalRow,
      columnsDefConfig: JournalColumnsDefConfig,
      partitionKey: PartitionKey,
      sortKey: SortKey
  ): Int =
    DynamoDBItemSizeCalculator.journalItemSize(row, columnsDefConfig, partitionKey.asString, sortKey.asString)

  def withoutWriteToken(
      row: JournalRow,
      columnsDefConfig: JournalColumnsDefConfig,
      partitionKey: PartitionKey,
      sortKey: SortKey
  ): Int =
    DynamoDBItemSizeCalculator.journalItemSizeWithoutWriteToken(
      row,
      columnsDefConfig,
      partitionKey.asString,
      sortKey.asString
    )
}
