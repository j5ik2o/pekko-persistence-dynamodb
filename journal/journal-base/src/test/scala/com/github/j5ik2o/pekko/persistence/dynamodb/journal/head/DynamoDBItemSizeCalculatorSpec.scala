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

import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.{
  JournalColumnsDefConfig,
  JournalHeadColumnsDefConfig,
  JournalHeadConfig
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{
  JournalRow,
  PartitionKey,
  PartitionKeyResolver,
  SortKey,
  SortKeyResolver
}
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.typesafe.config.ConfigFactory
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class DynamoDBItemSizeCalculatorSpec extends AnyWordSpec with Matchers {

  private val headColumns = JournalHeadColumnsDefConfig(
    persistenceIdColumnName = "persistence-id",
    sequenceNrColumnName = "sequence-nr",
    eventsColumnName = "events",
    eventSequenceNrColumnName = "sequence-nr",
    eventMessageColumnName = "message"
  )

  private val journalColumns = JournalColumnsDefConfig(
    sourceConfig = ConfigFactory.empty(),
    partitionKeyColumnName = "pkey",
    sortKeyColumnName = "skey",
    persistenceIdColumnName = "persistence-id",
    sequenceNrColumnName = "sequence-nr",
    deletedColumnName = "deleted",
    messageColumnName = "message",
    orderingColumnName = "ordering",
    tagsColumnName = "tags"
  )

  private val headConfig = JournalHeadConfig(
    enabled = true,
    tableName = "JournalHead",
    columnsDefConfig = headColumns
  )

  private val partitionKeyResolver = new PartitionKeyResolver {
    override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
      PartitionKey(s"${persistenceId.asString}-${sequenceNumber.value}")
  }

  private val sortKeyResolver = new SortKeyResolver {
    override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): SortKey =
      SortKey(s"${persistenceId.asString}-${sequenceNumber.value}")
  }

  private val persistenceId = PersistenceId("head-size-1")

  private def event(sequenceNr: Long, messageLength: Int): JournalHeadEvent =
    JournalHeadEvent(SequenceNumber(sequenceNr), Array.fill(messageLength)(0x41.toByte))

  private def journalRow(sequenceNr: Long, messageLength: Int, tags: Option[String] = None): JournalRow =
    JournalRow(
      persistenceId = persistenceId,
      sequenceNumber = SequenceNumber(sequenceNr),
      deleted = false,
      message = Array.fill(messageLength)(0x41.toByte),
      ordering = sequenceNr,
      tags = tags
    )

  /** The size of the journal row that the JournalHead transaction puts, summed by hand from the DynamoDB size rule.
    * That transaction puts no write-token, so the size counts none (review of #1055).
    */
  private def journalRowSize(row: JournalRow): Int = {
    val partitionKey = partitionKeyResolver.resolve(persistenceId, row.sequenceNumber).asString
    val sortKey      = sortKeyResolver.resolve(persistenceId, row.sequenceNumber).asString
    def attribute(name: String, valueSize: Int): Int = DynamoDBItemSizeCalculator.stringSize(name) + valueSize
    attribute(journalColumns.partitionKeyColumnName, DynamoDBItemSizeCalculator.stringSize(partitionKey)) +
    attribute(journalColumns.sortKeyColumnName, DynamoDBItemSizeCalculator.stringSize(sortKey)) +
    attribute(
      journalColumns.persistenceIdColumnName,
      DynamoDBItemSizeCalculator.stringSize(row.persistenceId.asString)
    ) +
    attribute(journalColumns.sequenceNrColumnName, DynamoDBItemSizeCalculator.numberSize(row.sequenceNumber.value)) +
    attribute(journalColumns.orderingColumnName, DynamoDBItemSizeCalculator.numberSize(row.ordering)) +
    attribute(journalColumns.deletedColumnName, 1) +
    attribute(journalColumns.messageColumnName, row.message.length) +
    row.tags.fold(0)(tags => attribute(journalColumns.tagsColumnName, DynamoDBItemSizeCalculator.stringSize(tags)))
  }

  private def headItemSize(messageLengths: Int*): Int =
    DynamoDBItemSizeCalculator.journalHeadItemSize(
      JournalHeadRow(
        persistenceId,
        SequenceNumber(messageLengths.size.toLong),
        messageLengths.zipWithIndex.map { case (messageLength, index) => event(index + 1L, messageLength) }
      ),
      headColumns
    )

  private def attribute(name: String, valueSize: Int): Int =
    DynamoDBItemSizeCalculator.stringSize(name) + valueSize

  private def stringSize(value: String): Int = DynamoDBItemSizeCalculator.stringSize(value)

  private def numberSize(value: Long): Int = DynamoDBItemSizeCalculator.numberSize(value)

  "DynamoDBItemSizeCalculator" should {

    "keep uncast Java null calls bound to the String methods" in {
      val calls = compatibility.JournalSizeJavaCalls.nullKeyCalls(journalRow(1, 1), journalColumns)
      calls.foreach { call =>
        intercept[NullPointerException](call.getAsInt())
      }
    }

    "count the same UTF-8 key bytes through both APIs at the journal item limit" in {
      for {
        deleted <- Seq(false, true)
        countToken <- Seq(false, true)
        (pk, sk, expected) <- Seq(("a", "bb", 409600), ("aa", "bb", 409601), ("é", "bb", 409601), ("a", "b界", 409602))
      } {
        val tags = "t" * (if (countToken && !deleted) 409504 else 409531)
        val row  = journalRow(1, 1, Some(tags)).copy(persistenceId = PersistenceId("i"), deleted = deleted)
        val typed =
          if (countToken)
            JournalRowSize.withWriteToken(row, journalColumns, PartitionKey(pk), SortKey(sk))
          else
            JournalRowSize.withoutWriteToken(
              row,
              journalColumns,
              PartitionKey(pk),
              SortKey(sk)
            )
        val raw =
          if (countToken) DynamoDBItemSizeCalculator.journalItemSize(row, journalColumns, pk, sk)
          else DynamoDBItemSizeCalculator.journalItemSizeWithoutWriteToken(row, journalColumns, pk, sk)
        raw shouldBe expected
        typed shouldBe expected
      }
    }

    "preserve raw size arithmetic outside the physical key domain" in {
      val row = journalRow(1, 1).copy(persistenceId = PersistenceId("i"))
      val pk  = "é" * 1024
      val sk  = "é" * 512
      for (
        (p, s, bytes) <- Seq(
          ("", "bb", 64),
          ("a", "", 63),
          ("", "", 62),
          (pk, sk, 3134),
          (pk + "a", sk, 3135),
          (pk, sk + "a", 3135)
        )
      ) {
        DynamoDBItemSizeCalculator.journalItemSizeWithoutWriteToken(row, journalColumns, p, s) shouldBe bytes
        DynamoDBItemSizeCalculator.journalItemSize(row, journalColumns, p, s) shouldBe bytes + 27
      }
      JournalRowSize.withoutWriteToken(
        row,
        journalColumns,
        PartitionKey(pk),
        SortKey(sk)
      ) shouldBe 3134
    }

    "count the list element and map entry overhead of every event" in {
      val head = JournalHeadRow(
        persistenceId,
        SequenceNumber(2),
        Seq(event(1, 10), event(2, 20))
      )

      val expected =
        attribute("persistence-id", stringSize(persistenceId.asString)) +
        attribute("sequence-nr", numberSize(2)) +
        // 3 bytes for the list itself and 1 byte for each of its two elements
        attribute("events", 3 + 2) +
        (attribute("sequence-nr", numberSize(1)) +
        attribute("message", 10) +
        // 3 bytes for the map itself and 1 byte for each of its two key-value pairs
        3 + 2) +
        (attribute("sequence-nr", numberSize(2)) +
        attribute("message", 20) +
        3 + 2)

      DynamoDBItemSizeCalculator.journalHeadItemSize(head, headColumns) shouldBe expected
    }

    "accept a JournalHead item exactly at the item size limit and reject one byte more" in {
      // Two events keep each journal row under 400 KB while the head item reaches the exact item size limit. One event
      // at the head limit would put the journal row itself over the limit, and the row check would reject it first.
      val available         = JournalHeadLimits.MaxItemSizeBytes - headItemSize(0, 0)
      val firstMessageSize  = available / 2
      val secondMessageSize = available - firstMessageSize

      headItemSize(firstMessageSize, secondMessageSize) shouldBe JournalHeadLimits.MaxItemSizeBytes
      headItemSize(firstMessageSize, secondMessageSize + 1) shouldBe JournalHeadLimits.MaxItemSizeBytes + 1

      val accepted = JournalHeadWriteRequest.of(
        Seq(journalRow(1L, firstMessageSize), journalRow(2L, secondMessageSize)),
        headConfig,
        journalColumns,
        partitionKeyResolver,
        sortKeyResolver
      )
      accepted.isRight shouldBe true

      val rejected = JournalHeadWriteRequest.of(
        Seq(journalRow(1L, firstMessageSize), journalRow(2L, secondMessageSize + 1)),
        headConfig,
        journalColumns,
        partitionKeyResolver,
        sortKeyResolver
      )
      rejected match {
        case Left(exception: JournalHeadItemTooLargeException) =>
          exception.itemSizeBytes shouldBe JournalHeadLimits.MaxItemSizeBytes + 1
          exception.limitBytes shouldBe JournalHeadLimits.MaxItemSizeBytes
        case other =>
          fail(s"expected Left(JournalHeadItemTooLargeException) but got $other")
      }
    }

    "reject a journal row exactly one byte over the item size limit while the head item is small" in {
      // The journal row carries its tags and the JournalHead item does not.
      val rowWithoutTags = journalRow(1L, messageLength = 1)
      val tagsAtLimit =
        "t" * (JournalHeadLimits.MaxItemSizeBytes - journalRowSize(rowWithoutTags) -
        DynamoDBItemSizeCalculator.stringSize(journalColumns.tagsColumnName))

      val accepted = JournalHeadWriteRequest.of(
        Seq(journalRow(1L, messageLength = 1, tags = Some(tagsAtLimit))),
        headConfig,
        journalColumns,
        partitionKeyResolver,
        sortKeyResolver
      )
      accepted.isRight shouldBe true

      val rejected = JournalHeadWriteRequest.of(
        Seq(journalRow(1L, messageLength = 1, tags = Some(tagsAtLimit + "t"))),
        headConfig,
        journalColumns,
        partitionKeyResolver,
        sortKeyResolver
      )
      rejected match {
        case Left(exception: JournalHeadJournalRowTooLargeException) =>
          exception.sequenceNr shouldBe 1L
          exception.itemSizeBytes shouldBe JournalHeadLimits.MaxItemSizeBytes + 1
          exception.limitBytes shouldBe JournalHeadLimits.MaxItemSizeBytes
        case Left(other) =>
          fail(s"expected Left(JournalHeadJournalRowTooLargeException) but got $other")
        case Right(_) =>
          fail("expected Left(JournalHeadJournalRowTooLargeException) but got an accepted write")
      }
    }
  }

}
