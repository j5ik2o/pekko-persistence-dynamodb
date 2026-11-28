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
import com.github.j5ik2o.pekko.persistence.dynamodb.config.BackoffConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{
  AttributeMap,
  AttributeName,
  CapabilityProfile,
  CompareOp,
  Condition,
  DdbClientAdapter,
  DdbValue,
  Operand,
  Operation,
  OperationResult,
  RowKey
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalColumnsDefConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.{ JournalSchema, JournalTestSupport }
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.typesafe.config.ConfigFactory
import org.scalatest.{ BeforeAndAfterAll, LoneElement }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Await
import scala.concurrent.duration._

/** Issue #1026: a journal whose `columns-def.write-token-column-name` is not the default writes, reads, and undoes by
  * the column it names. The schema comes from the `columns-def` config, as `JournalRowStore.fromPluginContext` builds
  * it, and every request is checked as sent and against the row that the table keeps.
  */
final class ConfiguredWriteTokenColumnSpec extends AnyFreeSpec with Matchers with LoneElement with BeforeAndAfterAll {

  import JournalTestSupport.{ disabledBackoff, row, sortKeyResolver, ShardedPartitionKeyResolver }

  private implicit val system: ActorSystem = ActorSystem("configured-write-token-column-spec")

  private val configuredName = "mark-of-write"
  private val configured     = AttributeName(configuredName)
  private val defaultName    = AttributeName("write-token")

  /** The schema as `JournalSchema.fromPluginConfig` builds it from the `columns-def` of the plugin config. */
  private val schema: JournalSchema = JournalSchema(
    "Journal",
    "GetJournalRowsIndex",
    JournalColumnsDefConfig.fromConfig(
      ConfigFactory
        .parseString(s"""write-token-column-name = "$configuredName"""")
        .withFallback(ConfigFactory.defaultReference().getConfig("j5ik2o.dynamo-db-journal.columns-def"))
    )
  )

  private val partitionKeyResolver = new ShardedPartitionKeyResolver(4)
  private val persistenceId        = PersistenceId("account-1")

  /** Fails the first PutItem of each sequence number in `appliedThenFailed` after applying it, as a response that was
    * lost, fails every PutItem of each sequence number in `notApplied` without applying it, and records the PutItem,
    * GetItem, and DeleteItem requests it received.
    */
  private final class RecordingAdapter(
      delegate: InMemoryDdbAdapter,
      appliedThenFailed: Set[Long] = Set.empty,
      notApplied: Set[Long] = Set.empty
  ) extends DdbClientAdapter {
    private val putRequests    = new ConcurrentLinkedQueue[Operation.Put]()
    private val getRequests    = new ConcurrentLinkedQueue[Operation.Get]()
    private val deleteRequests = new ConcurrentLinkedQueue[Operation.Delete]()

    def puts: Vector[Operation.Put]       = putRequests.toArray(Array.empty[Operation.Put]).toVector
    def gets: Vector[Operation.Get]       = getRequests.toArray(Array.empty[Operation.Get]).toVector
    def deletes: Vector[Operation.Delete] = deleteRequests.toArray(Array.empty[Operation.Delete]).toVector

    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
      case put: Operation.Put =>
        val seq   = put.item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong }
        val first = !puts.exists(_.item.get(schema.sequenceNr) == put.item.get(schema.sequenceNr))
        putRequests.add(put)
        seq match {
          case Some(s) if notApplied(s) =>
            Source.failed(new IllegalStateException(s"injected: the PutItem of $s was not applied"))
          case Some(s) if appliedThenFailed(s) && first =>
            delegate
              .run(put).flatMapConcat(_ =>
                Source.failed(new IllegalStateException(s"injected: the response to the PutItem of $s was lost"))
              )
          case _ => delegate.run(put)
        }
      case get: Operation.Get =>
        getRequests.add(get)
        delegate.run(get)
      case delete: Operation.Delete =>
        deleteRequests.add(delete)
        delegate.run(delete)
      case other => delegate.run(other)
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = delegate.close()
  }

  private def newTable(): InMemoryDdbAdapter =
    new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))

  private def storeOver(adapter: DdbClientAdapter, writeBackoff: BackoffConfig): JournalRowStore =
    new JournalRowStore(
      schema = schema,
      partitionKeyResolver = partitionKeyResolver,
      sortKeyResolver = sortKeyResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = writeBackoff,
      headConfig = None
    )

  /** One restart, so a PutItem whose response was lost is sent again. */
  private val oneRestart: BackoffConfig =
    disabledBackoff.copy(
      enabled = true,
      minBackoff = 1.millis,
      maxBackoff = 2.millis,
      randomFactor = 0.0,
      maxRestarts = 1
    )

  private def keyOf(seq: Long): RowKey =
    storeOver(newTable(), disabledBackoff).keyCodec
      .keyOf(persistenceId, SequenceNumber(seq), partitionKeyResolver, sortKeyResolver)
      .toOption
      .get

  private def stored(table: InMemoryDdbAdapter, seq: Long): Option[AttributeMap] =
    await(table.run(Operation.Get(schema.table, keyOf(seq), consistentRead = true))) match {
      case OperationResult.Item(item) => item
      case other                      => fail(s"unexpected result of a read: $other")
    }

  private def await[T](source: Source[T, NotUsed]): T = Await.result(source.runWith(Sink.head), 10.seconds)

  private def tokenOf(item: AttributeMap): Option[Vector[Byte]] =
    item.get(configured).collect { case DdbValue.Bin(bytes) => bytes }

  /** Whether `term` is `condition` or one of the terms that `condition` joins with `And`. */
  private def hasConjunct(condition: Condition, term: Condition): Boolean =
    condition == term || (condition match {
      case Condition.And(left, right) => hasConjunct(left, term) || hasConjunct(right, term)
      case _                          => false
    })

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds)
    super.afterAll()
  }

  "the schema of the columns config names the configured column" in {
    schema.writeToken shouldBe configured
  }

  "the PutItem of a new event writes the write-token under the configured column, and the row keeps it there" in {
    val table   = newTable()
    val adapter = new RecordingAdapter(table)
    val store   = storeOver(adapter, disabledBackoff)

    Await.result(store.write(Seq(row(persistenceId, 1L, "e1"))).runWith(Sink.ignore), 10.seconds)

    val put = adapter.puts.loneElement
    tokenOf(put.item).map(_.size) shouldBe Some(16)
    put.item.contains(defaultName) shouldBe false
    val row1 = stored(table, 1L)
    row1.flatMap(tokenOf) shouldBe tokenOf(put.item)
    row1.exists(_.contains(defaultName)) shouldBe false
  }

  "a rewrite by a soft delete writes no write-token under either column" in {
    val table   = newTable()
    val adapter = new RecordingAdapter(table)
    val store   = storeOver(adapter, disabledBackoff)

    Await.result(store.write(Seq(row(persistenceId, 1L, "e1"))).runWith(Sink.ignore), 10.seconds)
    Await.result(store.write(Seq(row(persistenceId, 1L, "e1", deleted = true))).runWith(Sink.ignore), 10.seconds)

    val rewrite = adapter.puts.last
    rewrite.item.get(schema.deleted) shouldBe Some(DdbValue.Bool(true))
    rewrite.item.contains(configured) shouldBe false
    rewrite.item.contains(defaultName) shouldBe false
  }

  "a resend refused by its own row is classified by the configured column, read with a strong GetItem" in {
    val table   = newTable()
    val adapter = new RecordingAdapter(table, appliedThenFailed = Set(1L))
    val store   = storeOver(adapter, oneRestart)

    // The first PutItem is applied and its response is lost; the resend is refused by the row it put. The row carries
    // the write-token of this write under the configured column, so the write counts it as written.
    Await.result(store.write(Seq(row(persistenceId, 1L, "e1"))).runWith(Sink.ignore), 10.seconds)

    adapter.puts should have size 2
    adapter.puts.map(put => tokenOf(put.item)).distinct should have size 1
    val get = adapter.gets.loneElement
    get.key shouldBe keyOf(1L)
    get.consistentRead shouldBe true
    adapter.deletes shouldBe empty
    stored(table, 1L).flatMap(tokenOf) shouldBe tokenOf(adapter.puts.head.item)
  }

  "the undo of a failed write deletes each row only while it carries its write-token under the configured column" in {
    val table   = newTable()
    val adapter = new RecordingAdapter(table, notApplied = Set(2L))
    val store   = storeOver(adapter, disabledBackoff)

    Await.result(
      store.write(Seq(row(persistenceId, 1L, "e1"), row(persistenceId, 2L, "e2"))).runWith(Sink.ignore).failed,
      10.seconds
    )

    val tokenBySeq = adapter.puts.map { put =>
      put.item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong } -> tokenOf(put.item)
    }.toMap
    val conditionByKey = adapter.deletes.map(delete => delete.key -> delete.condition).toMap
    conditionByKey.keySet shouldBe Set(keyOf(1L), keyOf(2L))
    Seq(1L, 2L).foreach { seq =>
      withClue(s"the DeleteItem of $seq: ") {
        val token = tokenBySeq(Some(seq))
        token.map(_.size) shouldBe Some(16)
        val tokenTerm: Condition =
          Condition.Compare(Operand.Column(configured), CompareOp.Eq, Operand.Literal(DdbValue.Bin(token.get)))
        withClue(s"${conditionByKey(keyOf(seq))} compares the configured column with the token: ") {
          conditionByKey(keyOf(seq)).exists(hasConjunct(_, tokenTerm)) shouldBe true
        }
      }
    }
    withClue("the row that the failed write put is undone: ") {
      stored(table, 1L) shouldBe None
    }
  }
}
