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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.store

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{
  AttributeMap,
  AttributeName,
  DdbValue,
  Operation,
  OperationResult,
  RowKey,
  TableName
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.{
  JournalColumnsDefConfig,
  JournalHeadColumnsDefConfig,
  JournalHeadConfig
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.{
  DynamoDBItemSizeCalculator,
  JournalHeadJournalRowTooLargeException,
  JournalHeadLimits,
  JournalHeadWriteRequest
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.{ JournalSchema, JournalTestSupport }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.write.JournalWritePlan
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.Await
import scala.concurrent.duration._

/** Issue #1026: the PutItem of a new event carries the write-token, so the item that DynamoDB stores is larger than the
  * journal row by the token attribute (the length of its column name plus the token). The 400 KB checks of a new event
  * row, before the head-less write and before an update, count that attribute under the configured column name. A
  * rewrite by a soft delete carries no token, and its check does not count one; nor does the check of a write with the
  * JournalHead, whose transaction puts the row without a token.
  *
  * Each boundary is computed: the size of the row without the token is summed by hand from the DynamoDB size rule, the
  * token attribute is measured on a row that a store wrote, and the tags of the row are padded so that the row with the
  * token is exactly at the limit (accepted) or one byte over it (rejected). Without the token the rejected row fits.
  */
final class WriteTokenItemSizeSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {

  import JournalTestSupport.{ disabledBackoff, row, sortKeyResolver, ShardedPartitionKeyResolver }

  private implicit val system: ActorSystem = ActorSystem("write-token-item-size-spec")

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds)
    super.afterAll()
  }

  private val limit                = JournalHeadLimits.MaxItemSizeBytes
  private val persistenceId        = PersistenceId("account-1")
  private val partitionKeyResolver = new ShardedPartitionKeyResolver(4)

  private val defaultColumns: JournalColumnsDefConfig =
    JournalColumnsDefConfig.fromConfig(
      ConfigFactory.defaultReference().getConfig("j5ik2o.dynamo-db-journal.columns-def")
    )

  /** A column name longer than the default `write-token`, so a check that counts the default name instead of the
    * configured one comes out short.
    */
  private val configuredTokenName = Seq("mark", "of", "one", "journal", "write").mkString("-")

  private val configuredColumns: JournalColumnsDefConfig =
    JournalColumnsDefConfig.fromConfig(
      ConfigFactory
        .parseString(s"""write-token-column-name = "$configuredTokenName"""")
        .withFallback(ConfigFactory.defaultReference().getConfig("j5ik2o.dynamo-db-journal.columns-def"))
    )

  private def schemaOf(columns: JournalColumnsDefConfig): JournalSchema =
    JournalSchema("Journal", "GetJournalRowsIndex", columns)

  private val headConfig = JournalHeadConfig(
    enabled = true,
    tableName = "JournalHead",
    columnsDefConfig = JournalHeadColumnsDefConfig(
      persistenceIdColumnName = "persistence-id",
      sequenceNrColumnName = "sequence-nr",
      eventsColumnName = "events",
      eventSequenceNrColumnName = "sequence-nr",
      eventMessageColumnName = "message"
    )
  )
  private val headTable = TableName(headConfig.tableName)

  private def await[T](source: Source[T, NotUsed]): T = Await.result(source.runWith(Sink.head), 30.seconds)

  private def newTables(schema: JournalSchema): InMemoryDdbAdapter =
    new InMemoryDdbAdapter(
      Map(
        schema.table -> Vector(schema.partitionKey, schema.sortKey),
        headTable    -> Vector(AttributeName(headConfig.columnsDefConfig.persistenceIdColumnName))
      )
    )

  private def storeOver(
      schema: JournalSchema,
      adapter: InMemoryDdbAdapter,
      head: Option[JournalHeadConfig]
  ): JournalRowStore =
    new JournalRowStore(
      schema = schema,
      partitionKeyResolver = partitionKeyResolver,
      sortKeyResolver = sortKeyResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = disabledBackoff,
      headConfig = head
    )

  private def keyOf(store: JournalRowStore, sequenceNr: Long): RowKey =
    store.keyCodec.keyOf(persistenceId, SequenceNumber(sequenceNr), partitionKeyResolver, sortKeyResolver).toOption.get

  private def keyPart(key: RowKey, name: AttributeName): String =
    key.values.get(name).collect { case DdbValue.Str(value) => value }.get

  private def storedAt(table: InMemoryDdbAdapter, store: JournalRowStore, sequenceNr: Long): AttributeMap =
    await(table.run(Operation.Get(store.schema.table, keyOf(store, sequenceNr), consistentRead = true))) match {
      case OperationResult.Item(Some(item)) => item
      case other                            => fail(s"unexpected result of a read: $other")
    }

  /** The size of the write-token attribute under `schema`, measured on a new event that a store wrote. */
  private def tokenAttributeSize(schema: JournalSchema): Int = {
    val table = newTables(schema)
    val store = storeOver(schema, table, None)
    await(store.write(Seq(row(persistenceId, 1L, "e1"))))
    val token = storedAt(table, store, 1L).get(schema.writeToken) match {
      case Some(DdbValue.Bin(bytes)) => bytes
      case other                     => fail(s"the new event carries no write-token under ${schema.writeToken}: $other")
    }
    DynamoDBItemSizeCalculator.stringSize(schema.writeToken.value) + token.size
  }

  /** The size of the journal row without the write-token, summed by hand from the DynamoDB size rule. */
  private def sizeWithoutToken(row: JournalRow, schema: JournalSchema, key: RowKey): Int = {
    def attribute(name: AttributeName, valueSize: Int): Int =
      DynamoDBItemSizeCalculator.stringSize(name.value) + valueSize
    def string(value: String): Int = DynamoDBItemSizeCalculator.stringSize(value)
    def number(value: Long): Int   = DynamoDBItemSizeCalculator.numberSize(value)
    attribute(schema.partitionKey, string(keyPart(key, schema.partitionKey))) +
    attribute(schema.sortKey, string(keyPart(key, schema.sortKey))) +
    attribute(schema.persistenceId, string(row.persistenceId.asString)) +
    attribute(schema.sequenceNr, number(row.sequenceNumber.value)) +
    attribute(schema.ordering, number(row.ordering)) +
    attribute(schema.deleted, 1) +
    attribute(schema.message, row.message.length) +
    row.tags.fold(0)(tags => attribute(schema.tags, string(tags)))
  }

  /** The row at `sequenceNr` whose tags are padded so that its size without the write-token is `size`. */
  private def rowOfSize(
      schema: JournalSchema,
      key: RowKey,
      sequenceNr: Long,
      size: Int,
      deleted: Boolean = false
  ): JournalRow = {
    def withTags(tags: String) =
      row(persistenceId, sequenceNr, s"e$sequenceNr", deleted = deleted, ordering = sequenceNr, tags = Some(tags))
    val padded = withTags("t" * (size - sizeWithoutToken(withTags(""), schema, key)))
    sizeWithoutToken(padded, schema, key) shouldBe size
    padded
  }

  private def plannedKey(schema: JournalSchema, sequenceNr: Long): RowKey =
    keyOf(storeOver(schema, newTables(schema), None), sequenceNr)

  private def headlessCheck(columns: JournalColumnsDefConfig, row: JournalRow): Option[Int] =
    JournalWritePlan
      .findJournalRowTooLarge(Seq(row), columns, partitionKeyResolver, sortKeyResolver)
      .map(_.itemSizeBytes)

  private def headPathCheck(columns: JournalColumnsDefConfig, row: JournalRow): Option[Int] =
    JournalHeadWriteRequest.of(Seq(row), headConfig, columns, partitionKeyResolver, sortKeyResolver) match {
      case Right(_)                                               => None
      case Left(tooLarge: JournalHeadJournalRowTooLargeException) => Some(tooLarge.itemSizeBytes)
      case Left(other)                                            => fail(s"expected the journal row check, got $other")
    }

  private val columnsByName = Seq("the default" -> defaultColumns, "a configured" -> configuredColumns)

  "the check of a new event row before the write counts the write-token on the head-less path" - {
    for ((columnsName, columns) <- columnsByName) {
      s"under $columnsName write-token column name" in {
        val schema    = schemaOf(columns)
        val key       = plannedKey(schema, 1L)
        val tokenSize = tokenAttributeSize(schema)

        val overByTheToken = rowOfSize(schema, key, 1L, limit + 1 - tokenSize)
        sizeWithoutToken(overByTheToken, schema, key) should be <= limit
        headlessCheck(columns, overByTheToken) shouldBe Some(limit + 1)

        val atTheLimit = rowOfSize(schema, key, 1L, limit - tokenSize)
        headlessCheck(columns, atTheLimit) shouldBe None
      }
    }
  }

  /** Review of #1055: with the JournalHead enabled, `V2JournalRowWriteDriver.createTransactWriteItemsRequest` puts the
    * journal row with `rowCodec.encode(row, key)`, which writes no write-token, so the check of that write counts none.
    * A row that the token alone would push over the limit is written with the JournalHead and refused without it.
    */
  "the check of a new event row before the write does not count a write-token on the JournalHead path" - {
    for ((columnsName, columns) <- columnsByName) {
      s"under $columnsName write-token column name" in {
        val schema    = schemaOf(columns)
        val key       = plannedKey(schema, 1L)
        val tokenSize = tokenAttributeSize(schema)

        val overByTheToken = rowOfSize(schema, key, 1L, limit + 1 - tokenSize)
        withClue("the head-less write puts the token, so it refuses the row: ") {
          headlessCheck(columns, overByTheToken) shouldBe Some(limit + 1)
        }
        withClue("the JournalHead write puts no token, so it takes the same row: ") {
          headPathCheck(columns, overByTheToken) shouldBe None
        }

        headPathCheck(columns, rowOfSize(schema, key, 1L, limit)) shouldBe None
        headPathCheck(columns, rowOfSize(schema, key, 1L, limit + 1)) shouldBe Some(limit + 1)
      }
    }
  }

  "the check of the rewrite by a soft delete does not count a write-token, which that rewrite does not carry" - {
    for ((columnsName, columns) <- columnsByName) {
      s"under $columnsName write-token column name" in {
        val schema = schemaOf(columns)
        val key    = plannedKey(schema, 1L)

        headlessCheck(columns, rowOfSize(schema, key, 1L, limit, deleted = true)) shouldBe None
        headlessCheck(columns, rowOfSize(schema, key, 1L, limit + 1, deleted = true)) shouldBe Some(limit + 1)
      }
    }
  }

  /** Seeds the JournalHead item of `persistenceId` with the event 1, as a write with the JournalHead leaves it. */
  private def seedHead(table: InMemoryDdbAdapter): Unit =
    table.seed(
      headTable,
      AttributeMap.of(
        AttributeName("persistence-id") -> DdbValue.Str(persistenceId.asString),
        AttributeName("sequence-nr")    -> DdbValue.Num(BigDecimal(1)),
        AttributeName("events") -> DdbValue.L(
          Vector(
            DdbValue.M(
              Vector(
                "sequence-nr" -> DdbValue.Num(BigDecimal(1)),
                "message"     -> DdbValue.Bin("e1".getBytes("UTF-8").toVector)
              )
            )
          )
        )
      )
    )

  /** Review of #1055 (Codex, the third review): a write with the JournalHead puts its journal row with
    * `rowCodec.encode(row, key)`, the encoding of `V2JournalRowWriteDriver.createTransactWriteItemsRequest`, which
    * writes no write-token, and the transaction of an update sets the content of the row without adding one. The check
    * of such an update counts no write-token: a row that the token alone would push over the limit is updated, and the
    * row keeps no token. A row that a write without the JournalHead put keeps its token, and the update of that row
    * counts it (the test below).
    */
  "an update with head mode does not count a write-token that the stored row does not carry" - {
    for ((columnsName, columns) <- columnsByName) {
      s"under $columnsName write-token column name" in {
        val schema    = schemaOf(columns)
        val tokenSize = tokenAttributeSize(schema)

        def update(sizeWithoutToken: Int): (Either[Throwable, Unit], AttributeMap) = {
          val table = newTables(schema)
          seedHead(table)
          val store = storeOver(schema, table, Some(headConfig))
          table.seed(schema.table, store.rowCodec.encode(row(persistenceId, 1L, "e1", ordering = 1L), keyOf(store, 1L)))
          storedAt(table, store, 1L).contains(schema.writeToken) shouldBe false
          val updated = rowOfSize(schema, keyOf(store, 1L), 1L, sizeWithoutToken)
          val result =
            Await.ready(store.update(updated).runWith(Sink.head), 30.seconds).value.get.toEither.map(_ => ())
          (result, storedAt(table, store, 1L))
        }

        val (overByTheToken, rowAfter) = update(limit + 1 - tokenSize)
        withClue("the stored row carries no write-token, so the update fits: ") {
          overByTheToken shouldBe Right(())
        }
        withClue("the update adds no write-token to the row: ") {
          rowAfter.contains(schema.writeToken) shouldBe false
        }
        update(limit)._1 shouldBe Right(())
        update(limit + 1)._1 match {
          case Left(tooLarge: JournalHeadJournalRowTooLargeException) => tooLarge.itemSizeBytes shouldBe limit + 1
          case other => fail(s"expected the journal row over the limit by one byte, got $other")
        }
      }
    }
  }

  "an update with head mode counts the write-token that the stored new event keeps" - {
    for ((columnsName, columns) <- columnsByName) {
      s"under $columnsName write-token column name" in {
        val schema    = schemaOf(columns)
        val tokenSize = tokenAttributeSize(schema)

        def update(sizeWithoutToken: Int): Either[Throwable, Unit] = {
          val table = newTables(schema)
          seedHead(table)
          val store = storeOver(schema, table, Some(headConfig))
          await(store.write(Seq(row(persistenceId, 1L, "e1", ordering = 1L))))
          storedAt(table, store, 1L).contains(schema.writeToken) shouldBe true
          val updated = rowOfSize(schema, keyOf(store, 1L), 1L, sizeWithoutToken)
          Await.ready(store.update(updated).runWith(Sink.head), 30.seconds).value.get.toEither.map(_ => ())
        }

        update(limit + 1 - tokenSize) match {
          case Left(tooLarge: JournalHeadJournalRowTooLargeException) => tooLarge.itemSizeBytes shouldBe limit + 1
          case other => fail(s"expected the journal row over the limit by its write-token, got $other")
        }
        update(limit - tokenSize) shouldBe Right(())
      }
    }
  }
}
