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
import org.apache.pekko.stream.{ Materializer, SystemMaterializer }
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.BackoffConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{
  AttributeMap,
  AttributeName,
  AttributeUpdate,
  BatchWriteUnprocessedItemsException,
  CapabilityProfile,
  CompareOp,
  Condition,
  ConditionFailure,
  DdbClientAdapter,
  DdbValue,
  Operand,
  Operation,
  OperationResult,
  RowKey,
  TableName,
  TransactItem
}
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.internal.{
  HardDeleteColumns,
  HardDeletePlan,
  HardDeleteSlot,
  HardDeleteTransport
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.{ JournalHeadColumnsDefConfig, JournalHeadConfig }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.{ DeleteStrongRowResult, PersistenceIdWithSeqNr }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.{
  JournalHeadAsyncUpdateEventUnsupportedException,
  JournalHeadConcurrentUpdateException,
  JournalHeadInvalidWriteException,
  JournalHeadItemTooLargeException,
  JournalHeadJournalRowTooLargeException,
  JournalHeadMissingException,
  JournalHeadRowUpdateRejectedException,
  JournalRowUpdateRejection
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.JournalTestSupport
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ PartitionKey, PartitionKeyResolver }
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters._
import scala.concurrent.Await
import scala.concurrent.duration._

final class JournalRowStoreSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {

  import JournalTestSupport._

  private implicit val system: ActorSystem        = ActorSystem("journal-row-store-spec")
  private implicit val materializer: Materializer = SystemMaterializer(system).materializer

  private val persistenceId = PersistenceId("account-1")

  private final case class Fixture(adapter: InMemoryDdbAdapter, store: JournalRowStore)

  /** Fails the first `failures` batch writes with `failure`, then delegates. */
  private final class FlakyBatchAdapter(
      delegate: InMemoryDdbAdapter,
      failures: Int,
      failure: () => Throwable = () => new BatchWriteUnprocessedItemsException(1)
  ) extends DdbClientAdapter {
    private val attempts = new AtomicInteger(0)

    def batchAttempts: Int = attempts.get()

    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
      case _: Operation.BatchWrite =>
        if (attempts.incrementAndGet() <= failures) Source.failed(failure()) else delegate.run(operation)
      case _ =>
        delegate.run(operation)
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = delegate.close()
  }

  /** Answers every transactional write with the next scripted result and records the transactions it received.
    * `onTransaction` runs after a transaction is recorded, so a test can change the data the way a concurrent writer
    * would before the store reads again.
    */
  private final class ScriptedTransactionAdapter(
      delegate: InMemoryDdbAdapter,
      results: Seq[OperationResult],
      onTransaction: Int => Unit
  ) extends DdbClientAdapter
      with HardDeleteTransport {
    private val pending = scala.collection.mutable.Queue(results: _*)
    val transactions: scala.collection.mutable.ArrayBuffer[Operation.TransactWrite] =
      scala.collection.mutable.ArrayBuffer.empty

    val hardDeletes: scala.collection.mutable.ArrayBuffer[HardDeletePlan] = scala.collection.mutable.ArrayBuffer.empty

    override private[dynamodb] def confirm(plan: HardDeletePlan): Source[OperationResult, NotUsed] = {
      hardDeletes += plan
      nextResult()
    }

    private def nextResult(): Source[OperationResult, NotUsed] = {
      onTransaction(transactions.size + hardDeletes.size)
      Source.single(pending.dequeue())
    }

    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
      case transaction: Operation.TransactWrite =>
        transactions += transaction
        nextResult()
      case _ =>
        delegate.run(operation)
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = delegate.close()
  }

  private def newFixture(
      queryBatchSize: Int = 2,
      headConfig: Option[JournalHeadConfig] = None,
      wrap: InMemoryDdbAdapter => DdbClientAdapter = identity
  ): Fixture = {
    val keyColumns = headConfig match {
      case None => Map(schema.table -> Vector(schema.partitionKey, schema.sortKey))
      case Some(head) =>
        Map(
          schema.table              -> Vector(schema.partitionKey, schema.sortKey),
          TableName(head.tableName) -> Vector(AttributeName(head.columnsDefConfig.persistenceIdColumnName))
        )
    }
    val adapter = new InMemoryDdbAdapter(keyColumns)
    val store = new JournalRowStore(
      schema = schema,
      partitionKeyResolver = new ShardedPartitionKeyResolver(4),
      sortKeyResolver = sortKeyResolver,
      adapter = wrap(adapter),
      queryBatchSize = queryBatchSize,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = disabledBackoff,
      headConfig = headConfig
    )
    Fixture(adapter, store)
  }

  private def headModeConfig: JournalHeadConfig = JournalHeadConfig(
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

  private val fastBackoff: BackoffConfig =
    disabledBackoff.copy(minBackoff = 1.millis, maxBackoff = 2.millis)

  private def storeWith(adapter: DdbClientAdapter, writeBackoffConfig: BackoffConfig): JournalRowStore =
    new JournalRowStore(
      schema = schema,
      partitionKeyResolver = new ShardedPartitionKeyResolver(4),
      sortKeyResolver = sortKeyResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = writeBackoffConfig,
      headConfig = None
    )

  private def run[T](source: Source[T, NotUsed]): Vector[T] =
    Await.result(
      source.runWith(Sink.fold[Vector[T], T](Vector.empty[T])((accumulated, element) => accumulated :+ element)),
      30.seconds
    )

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds)
    super.afterAll()
  }

  "write reads back the row it stored" in {
    val fixture = newFixture()
    val row = JournalTestSupport.row(
      persistenceId,
      1L,
      "payload",
      ordering = 5L,
      tags = Some("tag")
    )

    run(fixture.store.write(Seq(row))) shouldBe Vector(1L)

    val decoded = run(fixture.store.read(persistenceId, None, SequenceNumber(3), None, Some(false)))
    decoded.map(_.sequenceNumber.value) shouldBe Vector(1L)
    decoded.head.message.toSeq shouldBe row.message.toSeq
    decoded.head.ordering shouldBe 5L
    decoded.head.tags shouldBe Some("tag")
  }

  "read pages through the rows and honors the maximum" in {
    val fixture = newFixture(queryBatchSize = 2)
    run(
      fixture.store.write(
        (1L to 5L).map(sequenceNr => JournalTestSupport.row(persistenceId, sequenceNr, s"e$sequenceNr"))
      )
    )

    run(fixture.store.read(persistenceId, None, SequenceNumber(5), None, None))
      .map(_.sequenceNumber.value) shouldBe (1L to 5L).toVector

    run(fixture.store.read(persistenceId, Some(SequenceNumber(2)), SequenceNumber(5), Some(2), None))
      .map(_.sequenceNumber.value) shouldBe Vector(2L, 3L)
  }

  "highestSequenceNr returns the last sequence number" in {
    val fixture = newFixture()
    run(
      fixture.store.write(
        (1L to 5L).map(sequenceNr => JournalTestSupport.row(persistenceId, sequenceNr, s"e$sequenceNr"))
      )
    )

    run(fixture.store.highestSequenceNr(persistenceId, None, None)) shouldBe Vector(Some(5L))
    run(fixture.store.highestSequenceNr(persistenceId, Some(SequenceNumber(4)), None)) shouldBe Vector(Some(5L))
    run(fixture.store.highestSequenceNr(persistenceId, Some(SequenceNumber(6)), None)) shouldBe Vector(None)
  }

  "delete removes the row of the given key" in {
    val fixture = newFixture()
    run(
      fixture.store.write(
        (1L to 3L).map(sequenceNr => JournalTestSupport.row(persistenceId, sequenceNr, s"e$sequenceNr"))
      )
    )

    run(fixture.store.delete(Seq(PersistenceIdWithSeqNr(persistenceId, SequenceNumber(2))))) shouldBe Vector(1L)

    run(fixture.store.read(persistenceId, None, SequenceNumber(3), None, None))
      .map(_.sequenceNumber.value) shouldBe Vector(1L, 3L)
  }

  "update changes the message, the ordering, the deleted flag, and the tags" in {
    val fixture = newFixture()
    run(fixture.store.write(Seq(JournalTestSupport.row(persistenceId, 1L, "old", ordering = 1L))))

    run(
      fixture.store.update(
        JournalTestSupport.row(
          persistenceId,
          1L,
          "new",
          deleted = true,
          ordering = 9L,
          tags = Some("tag")
        )
      )
    )

    val decoded = run(fixture.store.read(persistenceId, None, SequenceNumber(1), None, None)).head
    decoded.message.toSeq shouldBe JournalTestSupport.row(persistenceId, 1L, "new").message.toSeq
    decoded.ordering shouldBe 9L
    decoded.deleted shouldBe true
    decoded.tags shouldBe Some("tag")
  }

  "update without head mode refuses a row that does not exist and does not create it" in {
    val fixture = newFixture()

    val failure = updateFailure(fixture.store)

    failure shouldBe a[JournalHeadRowUpdateRejectedException]
    failure
      .asInstanceOf[JournalHeadRowUpdateRejectedException].reason shouldBe JournalRowUpdateRejection.RowDoesNotExist
    run(fixture.store.read(persistenceId, None, SequenceNumber(2), None, None)) shouldBe empty
  }

  "update without head mode refuses a soft deleted row and keeps it deleted and unchanged" in {
    val fixture = newFixture()
    run(fixture.store.write(Seq(JournalTestSupport.row(persistenceId, 2L, "old2", deleted = true, ordering = 1L))))

    val failure = updateFailure(fixture.store)

    failure shouldBe a[JournalHeadRowUpdateRejectedException]
    failure.asInstanceOf[JournalHeadRowUpdateRejectedException].reason shouldBe JournalRowUpdateRejection.RowDeleted
    val stored = run(fixture.store.read(persistenceId, None, SequenceNumber(2), None, None)).head
    stored.deleted shouldBe true
    stored.message.toSeq shouldBe JournalTestSupport.row(persistenceId, 2L, "old2").message.toSeq
  }

  "update without head mode sends the update under the condition that the row exists, is of the persistence id, and is not deleted" in {
    val recorded = scala.collection.mutable.ArrayBuffer.empty[Operation.Update]
    val inMemory = newFixture()
    val recording = new DdbClientAdapter {
      override val capabilities: CapabilityProfile = inMemory.adapter.capabilities
      override def run(operation: Operation): Source[OperationResult, NotUsed] = {
        operation match { case update: Operation.Update => recorded += update; case _ => () }
        inMemory.adapter.run(operation)
      }
      override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = inMemory.adapter.queryAll(query)
      override def close(): Unit                                                   = ()
    }
    val store = storeWith(recording, disabledBackoff)
    run(store.write(Seq(JournalTestSupport.row(persistenceId, 2L, "old2", ordering = 1L))))

    run(store.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))

    recorded.map(_.condition) shouldBe Vector(
      Some(
        Condition.And(
          Condition.And(
            Condition.AttributeExists(schema.partitionKey),
            Condition.Compare(
              Operand.Column(schema.persistenceId),
              CompareOp.Eq,
              Operand.Literal(DdbValue.Str(persistenceId.asString))
            )
          ),
          Condition.Not(
            Condition.Compare(Operand.Column(schema.deleted), CompareOp.Eq, Operand.Literal(DdbValue.Bool(true)))
          )
        )
      )
    )
  }

  "update without head mode tries again when the condition failed but the row is there and not deleted" in {
    val inMemory   = newFixture()
    val rejections = new AtomicInteger(1)
    val racing = new DdbClientAdapter {
      override val capabilities: CapabilityProfile = inMemory.adapter.capabilities
      override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
        case _: Operation.Update if rejections.getAndDecrement() > 0 =>
          Source.single(OperationResult.ConditionRejected(Vector(ConditionFailure(0, "ConditionalCheckFailed"))))
        case _ => inMemory.adapter.run(operation)
      }
      override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = inMemory.adapter.queryAll(query)
      override def close(): Unit                                                   = ()
    }
    val store = storeWith(racing, disabledBackoff)
    run(store.write(Seq(JournalTestSupport.row(persistenceId, 2L, "old2", ordering = 1L))))

    run(store.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))

    val stored = run(store.read(persistenceId, None, SequenceNumber(2), None, None)).head
    stored.message.toSeq shouldBe JournalTestSupport.row(persistenceId, 2L, "new2").message.toSeq
  }

  "update without head mode fails with a typed conflict when the row keeps changing" in {
    val inMemory = newFixture()
    val attempts = new AtomicInteger(0)
    val racing = new DdbClientAdapter {
      override val capabilities: CapabilityProfile = inMemory.adapter.capabilities
      override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
        case _: Operation.Update =>
          attempts.incrementAndGet()
          Source.single(OperationResult.ConditionRejected(Vector(ConditionFailure(0, "ConditionalCheckFailed"))))
        case _ => inMemory.adapter.run(operation)
      }
      override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = inMemory.adapter.queryAll(query)
      override def close(): Unit                                                   = ()
    }
    val store = storeWith(racing, disabledBackoff)
    run(store.write(Seq(JournalTestSupport.row(persistenceId, 2L, "old2", ordering = 1L))))

    updateFailure(store) shouldBe a[JournalHeadConcurrentUpdateException]
    attempts.get() shouldBe 3
    val stored = run(store.read(persistenceId, None, SequenceNumber(2), None, None)).head
    stored.message.toSeq shouldBe JournalTestSupport.row(persistenceId, 2L, "old2").message.toSeq
  }

  /** Whether `term` is `condition` or one of the terms that `condition` joins with `And`. */
  private def hasConjunct(condition: Condition, term: Condition): Boolean =
    condition == term || (condition match {
      case Condition.And(left, right) => hasConjunct(left, term) || hasConjunct(right, term)
      case _                          => false
    })

  private def rows3 = (1L to 3L).map(sequenceNr => JournalTestSupport.row(persistenceId, sequenceNr, s"e$sequenceNr"))

  /** Records every operation and fails the first `failures` PutItem requests with `failure`. */
  private final class RecordingAdapter(
      delegate: InMemoryDdbAdapter,
      failures: Int = 0,
      failure: () => Throwable = () => new IllegalStateException("a service error")
  ) extends DdbClientAdapter {
    private val putAttempts = new AtomicInteger(0)
    val operations: java.util.concurrent.ConcurrentLinkedQueue[Operation] =
      new java.util.concurrent.ConcurrentLinkedQueue[Operation]()

    def puts: Int = putAttempts.get()

    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = {
      operations.add(operation)
      operation match {
        case _: Operation.Put if putAttempts.incrementAndGet() <= failures => Source.failed(failure())
        case _                                                             => delegate.run(operation)
      }
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = delegate.close()
  }

  private def sameRowOrNone(id: PersistenceId): Condition =
    Condition.Or(
      Condition.AttributeNotExists(schema.partitionKey),
      Condition.Compare(Operand.Column(schema.persistenceId), CompareOp.Eq, Operand.Literal(DdbValue.Str(id.asString)))
    )

  /** A store whose partition key is the same for every persistence id, so `account-a` and `account-b` share a key at
    * each sequence number, as two ids do in issue #1009.
    */
  private def sharedKeyStore(adapter: DdbClientAdapter): JournalRowStore =
    new JournalRowStore(
      schema = schema,
      partitionKeyResolver = new PartitionKeyResolver {
        override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
          PartitionKey("shared")
      },
      sortKeyResolver = sortKeyResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = disabledBackoff,
      headConfig = None
    )

  private val idA = PersistenceId("account-a")
  private val idB = PersistenceId("account-b")

  "write sends one conditional PutItem per row and no BatchWriteItem" in {
    val adapter = new RecordingAdapter(newFixture().adapter)
    val store   = storeWith(adapter, disabledBackoff)
    val rows    = (1L to 30L).map(sequenceNr => JournalTestSupport.row(persistenceId, sequenceNr, s"e$sequenceNr"))

    run(store.write(rows)) shouldBe Vector(30L)

    val operations = adapter.operations.toArray.toVector
    operations.collect { case batch: Operation.BatchWrite => batch } shouldBe empty
    val puts = operations.collect { case put: Operation.Put => put }
    puts.size shouldBe 30
    // A new event is written only into an empty key, so a stale view of the highest sequence number cannot replace an
    // event that is already stored (issue #1026).
    puts.map(_.condition).distinct shouldBe Vector(Some(Condition.AttributeNotExists(schema.partitionKey)))
    run(store.read(persistenceId, None, SequenceNumber(30), None, None)).map(_.sequenceNumber.value) shouldBe
    (1L to 30L).toVector

    // A rewrite by a soft delete keeps the condition it has always had, and carries no write-token.
    adapter.operations.clear()
    run(store.write(Seq(JournalTestSupport.row(persistenceId, 1L, "e1", deleted = true)))) shouldBe Vector(1L)
    val rewrites = adapter.operations.toArray.toVector.collect { case put: Operation.Put => put }
    rewrites.map(_.condition) shouldBe Vector(Some(sameRowOrNone(persistenceId)))
    rewrites.map(_.item.get(schema.writeToken)) shouldBe Vector(None)
  }

  "write refuses a row whose key holds an event of another persistence id, and keeps that event" in {
    val fixture = newFixture()
    val store   = sharedKeyStore(fixture.adapter)
    run(store.write(Seq(JournalTestSupport.row(idA, 1L, "a1"))))

    val failure =
      Await.result(store.write(Seq(JournalTestSupport.row(idB, 1L, "b1"))).runWith(Sink.ignore).failed, 30.seconds)

    failure shouldBe a[JournalRowStoreException.KeyConflict]
    val conflict = failure.asInstanceOf[JournalRowStoreException.KeyConflict]
    conflict.persistenceId shouldBe "account-b"
    conflict.sequenceNr shouldBe 1L
    conflict.conflictingPersistenceId shouldBe Some("account-a")
    conflict.getMessage should include("issues/1009")
    run(store.read(idA, None, SequenceNumber(1), None, None)).map(r => new String(r.message, "UTF-8")) shouldBe
    Vector("a1")
    run(store.read(idB, None, SequenceNumber(1), None, None)) shouldBe empty
  }

  "write refuses a multi-row write when one row conflicts, and leaves none of its new rows" in {
    val fixture = newFixture()
    val store   = sharedKeyStore(fixture.adapter)
    run(store.write(Seq(JournalTestSupport.row(idA, 2L, "a2"))))

    val failure = Await.result(
      store.write((1L to 3L).map(n => JournalTestSupport.row(idB, n, s"b$n"))).runWith(Sink.ignore).failed,
      30.seconds
    )

    failure shouldBe a[JournalRowStoreException.KeyConflict]
    failure.asInstanceOf[JournalRowStoreException.KeyConflict].sequenceNr shouldBe 2L
    run(store.read(idA, None, SequenceNumber(3), None, None)).map(_.sequenceNumber.value) shouldBe Vector(2L)
    run(store.read(idB, None, SequenceNumber(3), None, None)) shouldBe empty
    run(store.highestSequenceNr(idB, None, None)) shouldBe Vector(None)
  }

  "write accepts a rewrite of an event of the same persistence id, such as a soft delete" in {
    val fixture = newFixture()
    val store   = sharedKeyStore(fixture.adapter)
    run(store.write(Seq(JournalTestSupport.row(idA, 1L, "a1"))))

    run(store.write(Seq(JournalTestSupport.row(idA, 1L, "a1", deleted = true)))) shouldBe Vector(1L)

    run(store.read(idA, None, SequenceNumber(1), None, None)).map(_.deleted) shouldBe Vector(true)
  }

  "delete leaves a key that holds the row of another persistence id" in {
    val fixture = newFixture()
    val store   = sharedKeyStore(fixture.adapter)
    run(store.write(Seq(JournalTestSupport.row(idA, 1L, "a1"), JournalTestSupport.row(idA, 2L, "a2"))))

    run(store.delete(Seq(PersistenceIdWithSeqNr(idB, SequenceNumber(1)))))
    run(
      store.delete(Seq(PersistenceIdWithSeqNr(idB, SequenceNumber(1)), PersistenceIdWithSeqNr(idB, SequenceNumber(2))))
    )

    run(store.read(idA, None, SequenceNumber(2), None, None)).map(_.sequenceNumber.value) shouldBe Vector(1L, 2L)
  }

  "update without head mode refuses a key that holds the row of another persistence id, and keeps that row" in {
    val fixture = newFixture()
    val store   = sharedKeyStore(fixture.adapter)
    run(store.write(Seq(JournalTestSupport.row(idA, 1L, "a1"))))

    val failure =
      Await.result(store.update(JournalTestSupport.row(idB, 1L, "b1")).runWith(Sink.head).failed, 30.seconds)

    failure shouldBe a[JournalHeadRowUpdateRejectedException]
    failure.getMessage should include("does not exist")
    run(store.read(idA, None, SequenceNumber(1), None, None)).map(r => new String(r.message, "UTF-8")) shouldBe
    Vector("a1")
  }

  "do not retry a row write that failed when the backoff is disabled" in {
    val adapter = new RecordingAdapter(newFixture().adapter, failures = 1)
    val store   = storeWith(adapter, disabledBackoff)

    val failure = Await.result(store.write(Seq(rows3.head)).runWith(Sink.ignore).failed, 30.seconds)

    failure shouldBe an[IllegalStateException]
    adapter.puts shouldBe 1
  }

  "restart a row write that failed for any reason when the backoff is enabled" in {
    val fixture = newFixture()
    val adapter = new RecordingAdapter(fixture.adapter, failures = 2)
    val store   = storeWith(adapter, fastBackoff.copy(enabled = true))

    run(store.write(rows3)) shouldBe Vector(3L)
    adapter.puts shouldBe 5
    run(store.read(persistenceId, None, SequenceNumber(3), None, None)).map(_.sequenceNumber.value) shouldBe
    Vector(1L, 2L, 3L)
  }

  /** Fails every single-row write after `attemptDuration`, which is longer than `min-backoff`, and records the PutItem
    * and DeleteItem requests it received.
    */
  private final class SlowFailingWriteAdapter(delegate: InMemoryDdbAdapter, attemptDuration: FiniteDuration)
      extends DdbClientAdapter {
    private val putRequests    = new java.util.concurrent.ConcurrentLinkedQueue[Operation.Put]()
    private val deleteRequests = new java.util.concurrent.ConcurrentLinkedQueue[Operation.Delete]()

    def puts: Vector[Operation.Put] = putRequests.toArray(Array.empty[Operation.Put]).toVector

    def deletes: Vector[Operation.Delete] = deleteRequests.toArray(Array.empty[Operation.Delete]).toVector

    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
      case put: Operation.Put =>
        putRequests.add(put)
        slowFailure
      case delete: Operation.Delete =>
        deleteRequests.add(delete)
        slowFailure
      case _ => delegate.run(operation)
    }

    private def slowFailure: Source[OperationResult, NotUsed] =
      Source
        .single(()).initialDelay(attemptDuration).flatMapConcat(_ => Source.failed(new IllegalStateException("slow")))

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = delegate.close()
  }

  private def slowBackoffOf(maxRestarts: Int): BackoffConfig =
    fastBackoff.copy(
      enabled = true,
      minBackoff = 20.millis,
      maxBackoff = 30.millis,
      randomFactor = 0.0,
      maxRestarts = maxRestarts
    )

  "stop a single-row write after the configured restarts when each attempt is slower than the minimum backoff" in {
    val adapter = new SlowFailingWriteAdapter(newFixture().adapter, 150.millis)
    val store   = storeWith(adapter, slowBackoffOf(maxRestarts = 2))

    val failure = Await.result(
      store.write(Seq(JournalTestSupport.row(persistenceId, 1L, "e1"))).runWith(Sink.ignore).failed,
      10.seconds
    )

    failure.getCause shouldBe an[IllegalStateException]
    failure.getCause.getSuppressed shouldBe empty
    val puts = adapter.puts
    puts should have size 3
    // Every restart resends the same request, with the write-token made once before the first send.
    val tokens = puts.map(_.item.get(schema.writeToken)).distinct
    tokens should have size 1
    val token = tokens.head.collect { case DdbValue.Bin(bytes) => bytes }
    token.map(_.size) shouldBe Some(16)

    // A failed PutItem may have reached DynamoDB, so the write undoes its row (design (a-3b)), by its write-token only,
    // with the same restarts.
    val deletes = adapter.deletes
    deletes should have size 3
    all(deletes.map(_.key.values.get(schema.partitionKey))) shouldBe puts.head.item.get(schema.partitionKey)
    all(deletes.map(_.key.values.get(schema.sortKey))) shouldBe puts.head.item.get(schema.sortKey)
    val tokenTerm: Condition =
      Condition.Compare(Operand.Column(schema.writeToken), CompareOp.Eq, Operand.Literal(DdbValue.Bin(token.get)))
    all(deletes.map(_.condition.exists(hasConjunct(_, tokenTerm)))) shouldBe true
    // The failure of the undo does not hide the failure of the write.
    failure.getSuppressed.toSeq should not be empty
    all(failure.getSuppressed.toSeq) shouldBe an[IllegalStateException]
  }

  "stop a single-row delete after the configured restarts when each attempt is slower than the minimum backoff" in {
    val adapter = new SlowFailingWriteAdapter(newFixture().adapter, 150.millis)
    val store   = storeWith(adapter, slowBackoffOf(maxRestarts = 2))

    val failure = Await.result(
      store.delete(Seq(PersistenceIdWithSeqNr(persistenceId, SequenceNumber(1)))).runWith(Sink.ignore).failed,
      10.seconds
    )

    failure shouldBe an[IllegalStateException]
    adapter.deletes should have size 3
    adapter.puts shouldBe empty
  }

  "reject two rows that resolve to the same key" in {
    val fixture = newFixture()
    val constantResolver: PartitionKeyResolver = new PartitionKeyResolver {
      override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
        PartitionKey("same")
    }
    val store = new JournalRowStore(
      schema = schema,
      partitionKeyResolver = constantResolver,
      sortKeyResolver = sortKeyResolver,
      adapter = fixture.adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = disabledBackoff,
      headConfig = None
    )
    val rows = Seq(
      JournalTestSupport.row(PersistenceId("account-a"), 1L, "e1"),
      JournalTestSupport.row(PersistenceId("account-b"), 1L, "e2")
    )

    val failure = Await.result(store.write(rows).runWith(Sink.head).failed, 30.seconds)
    failure shouldBe a[JournalHeadInvalidWriteException]
  }

  "headSequenceNr reads the last sequence number from the JournalHead item" in {
    val fixture = newFixture(headConfig = Some(headModeConfig))
    fixture.adapter.seed(
      TableName("JournalHead"),
      AttributeMap.of(
        AttributeName("persistence-id") -> DdbValue.Str(persistenceId.asString),
        AttributeName("sequence-nr")    -> DdbValue.Num(BigDecimal(7))
      )
    )

    run(fixture.store.headSequenceNr(persistenceId)) shouldBe Vector(Some(7L))
    run(fixture.store.headSequenceNr(PersistenceId("other"))) shouldBe Vector(None)
  }

  "headSequenceNr returns none when head mode is disabled" in {
    val fixture = newFixture(headConfig = None)

    run(fixture.store.headSequenceNr(persistenceId)) shouldBe Vector(None)
  }

  private def headEvent(sequenceNr: Long, message: String): DdbValue =
    DdbValue.M(
      Vector(
        "sequence-nr" -> DdbValue.Num(BigDecimal(sequenceNr)),
        "message"     -> DdbValue.Bin(message.getBytes("UTF-8").toVector)
      )
    )

  private def headItem(
      sequenceNr: Long = 2,
      revision: Option[Long] = None,
      events: Vector[DdbValue] = Vector(headEvent(1, "old1"), headEvent(2, "old2"))
  ): AttributeMap =
    AttributeMap(
      Vector[(AttributeName, DdbValue)](
        AttributeName("persistence-id") -> DdbValue.Str(persistenceId.asString),
        AttributeName("sequence-nr")    -> DdbValue.Num(BigDecimal(sequenceNr)),
        AttributeName("events")         -> DdbValue.L(events)
      ) ++ revision.map(value => AttributeName("revision") -> (DdbValue.Num(BigDecimal(value)): DdbValue))
    )

  private val headTableName = TableName("JournalHead")

  private def conditionFailedAt(index: Int, code: String = "ConditionalCheckFailed"): OperationResult =
    OperationResult.TransactionRejected(
      (0 to 1).toVector.map(i => if (i == index) ConditionFailure(i, code) else ConditionFailure(i, "None"))
    )

  private val headChanged: OperationResult         = conditionFailedAt(1)
  private val rowConditionFailed: OperationResult  = conditionFailedAt(0)
  private val validationError: OperationResult     = conditionFailedAt(0, "ValidationError")
  private val transactionConflict: OperationResult = conditionFailedAt(1, "TransactionConflict")
  private val throttled: OperationResult           = conditionFailedAt(0, "ThrottlingError")
  private val committed: OperationResult           = OperationResult.TransactionCommitted(2)

  private val testBackoff = disabledBackoff.copy(minBackoff = 10.millis, maxBackoff = 20.millis)

  private val slowBackoff =
    disabledBackoff.copy(enabled = true, minBackoff = 300.millis, maxBackoff = 300.millis, randomFactor = 0.0)

  /** What the store finds in the tables before the scripted transactions run. `row` is the `deleted` flag of the
    * journal row at sequence number 2, if the row exists.
    */
  private final case class Script(
      head: Option[AttributeMap] = Some(headItem()),
      row: Option[Boolean] = Some(false),
      backoff: BackoffConfig = testBackoff,
      onTransaction: (Int, InMemoryDdbAdapter) => Unit = (_, _) => ()
  )

  private def scriptedStore(
      script: Script,
      results: OperationResult*
  ): (ScriptedTransactionAdapter, JournalRowStore) = {
    val inMemory = newFixture(headConfig = Some(headModeConfig))
    script.head.foreach(item => inMemory.adapter.seed(headTableName, item))
    script.row.foreach { deleted =>
      run(inMemory.store.write(Seq(JournalTestSupport.row(persistenceId, 2L, "old2", deleted = deleted))))
    }
    val adapter =
      new ScriptedTransactionAdapter(inMemory.adapter, results, i => script.onTransaction(i, inMemory.adapter))
    val store = new JournalRowStore(
      schema = schema,
      partitionKeyResolver = new ShardedPartitionKeyResolver(4),
      sortKeyResolver = sortKeyResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = script.backoff,
      headConfig = Some(headModeConfig)
    )
    (adapter, store)
  }

  private def updateFailure(store: JournalRowStore, sequenceNr: Long = 2L, message: String = "new2"): Throwable =
    Await.result(
      store.update(JournalTestSupport.row(persistenceId, sequenceNr, message, ordering = 2L)).runWith(Sink.head).failed,
      30.seconds
    )

  "update with head mode sends the row update and the head replacement in one transaction" in {
    val (adapter, store) = scriptedStore(Script(), committed)

    run(store.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))

    adapter.transactions.size shouldBe 1
    val Vector(rowUpdate: TransactItem.Update, headPut: TransactItem.Put) = adapter.transactions.head.items
    rowUpdate.updates.collect { case AttributeUpdate.Set(name, _) => name } should not contain schema.deleted
    rowUpdate.condition shouldBe Some(
      Condition.And(
        Condition.And(
          Condition.AttributeExists(schema.partitionKey),
          Condition.Compare(
            Operand.Column(schema.persistenceId),
            CompareOp.Eq,
            Operand.Literal(DdbValue.Str(persistenceId.asString))
          )
        ),
        Condition.Not(
          Condition.Compare(Operand.Column(schema.deleted), CompareOp.Eq, Operand.Literal(DdbValue.Bool(true)))
        )
      )
    )
    headPut.table shouldBe headTableName
    headPut.item.get(AttributeName("events")) shouldBe Some(
      DdbValue.L(Vector(headEvent(1, "old1"), headEvent(2, "new2")))
    )
    headPut.item.get(AttributeName("revision")) shouldBe Some(DdbValue.Num(BigDecimal(1)))
    headPut.condition shouldBe Some(
      Condition.And(
        Condition.Compare(
          Operand.Column(AttributeName("sequence-nr")),
          CompareOp.Eq,
          Operand.Literal(DdbValue.Num(BigDecimal(2)))
        ),
        Condition.AttributeNotExists(AttributeName("revision"))
      )
    )
  }

  "update with head mode raises the revision that it read and conditions the head on it" in {
    val (adapter, store) = scriptedStore(Script(head = Some(headItem(revision = Some(3)))), committed)

    run(store.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))

    val Vector(_, headPut: TransactItem.Put) = adapter.transactions.head.items
    headPut.item.get(AttributeName("revision")) shouldBe Some(DdbValue.Num(BigDecimal(4)))
    headPut.condition shouldBe Some(
      Condition.And(
        Condition.Compare(
          Operand.Column(AttributeName("sequence-nr")),
          CompareOp.Eq,
          Operand.Literal(DdbValue.Num(BigDecimal(2)))
        ),
        Condition.Compare(
          Operand.Column(AttributeName("revision")),
          CompareOp.Eq,
          Operand.Literal(DdbValue.Num(BigDecimal(3)))
        )
      )
    )
  }

  "update with head mode reads the head again and retries when the head changed before the transaction" in {
    val (adapter, store) = scriptedStore(Script(), headChanged, committed)

    run(store.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))

    adapter.transactions.size shouldBe 2
  }

  "update with head mode returns a recoverable failure after three attempts while the head keeps changing" in {
    val (adapter, store) = scriptedStore(Script(), headChanged, headChanged, headChanged)

    val failure = updateFailure(store)

    failure shouldBe a[JournalHeadConcurrentUpdateException]
    val concurrent = failure.asInstanceOf[JournalHeadConcurrentUpdateException]
    concurrent.persistenceId shouldBe persistenceId.asString
    concurrent.sequenceNr shouldBe 2L
    concurrent.attempts shouldBe 3
    adapter.transactions.size shouldBe 3
  }

  "update with head mode retries a transaction conflict and returns a recoverable failure when it persists" in {
    val (retried, retryingStore) = scriptedStore(Script(), transactionConflict, committed)
    run(retryingStore.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))
    retried.transactions.size shouldBe 2

    val (adapter, store) = scriptedStore(Script(), transactionConflict, transactionConflict, transactionConflict)
    updateFailure(store) shouldBe a[JournalHeadConcurrentUpdateException]
    adapter.transactions.size shouldBe 3
  }

  "update with head mode retries throttling and returns a recoverable failure when it persists" in {
    val (retried, retryingStore) = scriptedStore(Script(), throttled, committed)
    run(retryingStore.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))
    retried.transactions.size shouldBe 2

    val (adapter, store) = scriptedStore(Script(), throttled, throttled, throttled)
    updateFailure(store) shouldBe a[JournalHeadConcurrentUpdateException]
    adapter.transactions.size shouldBe 3
  }

  "update with head mode refuses an update whose journal row does not exist and does not retry" in {
    val (adapter, store) = scriptedStore(Script(row = None), rowConditionFailed)

    val failure = updateFailure(store)

    failure shouldBe a[JournalHeadRowUpdateRejectedException]
    failure
      .asInstanceOf[JournalHeadRowUpdateRejectedException].reason shouldBe JournalRowUpdateRejection.RowDoesNotExist
    adapter.transactions.size shouldBe 1
  }

  "update with head mode refuses an update whose journal row is soft deleted and does not retry" in {
    val (adapter, store) = scriptedStore(Script(row = Some(true)), rowConditionFailed)

    val failure = updateFailure(store)

    failure shouldBe a[JournalHeadRowUpdateRejectedException]
    failure.asInstanceOf[JournalHeadRowUpdateRejectedException].reason shouldBe JournalRowUpdateRejection.RowDeleted
    adapter.transactions.size shouldBe 1
  }

  "update with head mode retries when the row condition failed but the row is there and not deleted" in {
    val (adapter, store) = scriptedStore(Script(), rowConditionFailed, committed)

    run(store.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))

    adapter.transactions.size shouldBe 2
  }

  "update with head mode fails with an illegal state when the head sequence number goes backwards between attempts" in {
    val lower = headItem(sequenceNr = 1, events = Vector(headEvent(1, "old1"), headEvent(2, "old2")))
    val (adapter, store) = scriptedStore(
      Script(onTransaction = (_, memory) => memory.seed(headTableName, lower)),
      headChanged,
      committed
    )

    updateFailure(store) shouldBe an[IllegalStateException]
    adapter.transactions.size shouldBe 1
  }

  "update with head mode fails with an illegal state when the head revision goes backwards between attempts" in {
    val lower = headItem(revision = Some(1))
    val (adapter, store) = scriptedStore(
      Script(
        head = Some(headItem(revision = Some(2))),
        onTransaction = (_, memory) => memory.seed(headTableName, lower)
      ),
      headChanged,
      committed
    )

    updateFailure(store) shouldBe an[IllegalStateException]
    adapter.transactions.size shouldBe 1
  }

  "update with head mode fails with an illegal state for a malformed JournalHead item and sends no transaction" in {
    val noSequenceNr = AttributeMap.of(
      AttributeName("persistence-id") -> DdbValue.Str(persistenceId.asString),
      AttributeName("events")         -> DdbValue.L(Vector(headEvent(2, "old2")))
    )
    val eventsNotAList = AttributeMap.of(
      AttributeName("persistence-id") -> DdbValue.Str(persistenceId.asString),
      AttributeName("sequence-nr")    -> DdbValue.Num(BigDecimal(2)),
      AttributeName("events")         -> DdbValue.Str("broken")
    )
    val eventWithoutSequenceNr = headItem(events = Vector(DdbValue.M(Vector("message" -> DdbValue.Bin(Vector.empty)))))
    Seq(noSequenceNr, eventsNotAList, eventWithoutSequenceNr).foreach { malformed =>
      val (adapter, store) = scriptedStore(Script(head = Some(malformed)), committed)

      updateFailure(store) shouldBe an[IllegalStateException]
      adapter.transactions shouldBe empty
    }
  }

  "replay the head update ITF traces against the transaction store" in {
    val revision                         = AttributeName("revision")
    def numeric(value: Long): BigDecimal = if (value == -2L) BigDecimal("1.5") else BigDecimal(value)

    val scenarios = Seq(
      "missing",
      "zero",
      "lastAllowed",
      "atLimit",
      "malformed",
      "retried",
      "backwards",
      "outside",
      "headMovesBack",
      "newHead",
      "badReread"
    )
    scenarios.foreach { name =>
      withClue(s"$name: ") {
        val trace  = com.typesafe.config.ConfigFactory.parseResources(s"head-update/$name.itf.json")
        val states = trace.getConfigList("states").asScala.map(_.getConfig("state"))
        val first  = states.head
        val last   = states.last
        def number(state: com.typesafe.config.Config, field: String): Long =
          state.getConfig(field).getString("\"#bigint\"").toLong
        def storedHead(value: Long, headNr: Long, eventBody: String): AttributeMap = {
          val events =
            Vector(headEvent(1, "old1")) ++ Option.when(first.getBoolean("hasEvent"))(headEvent(2, eventBody))
          val item = headItem(sequenceNr = headNr, events = events)
          if (value == -1L) item else item.updated(revision, DdbValue.Num(numeric(value)))
        }
        val initial            = number(first, "initial")
        val sequenceConditions = last.getConfigList("sentHeads").asScala.map(_.getString("\"#bigint\"").toLong)
        val conditions         = last.getConfigList("sent").asScala.map(_.getString("\"#bigint\"").toLong)
        val transactions       = scala.collection.mutable.ArrayBuffer.empty[Operation.TransactWrite]
        val fixture = newFixture(
          headConfig = Some(headModeConfig),
          wrap = memory =>
            new DdbClientAdapter {
              override val capabilities: CapabilityProfile                                 = memory.capabilities
              override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = memory.queryAll(query)
              override def close(): Unit                                                   = ()
              override def run(operation: Operation): Source[OperationResult, NotUsed] = {
                operation match {
                  case tx: Operation.TransactWrite =>
                    if (transactions.isEmpty && first.getBoolean("conflict"))
                      memory.seed(headTableName, storedHead(number(first, "next"), number(first, "nextHead"), "old2"))
                    transactions += tx
                  case _ => ()
                }
                memory.run(operation)
              }
            }
        )
        fixture.adapter.seed(headTableName, storedHead(initial, number(first, "initialHead"), "old2"))
        run(fixture.store.write(Seq(JournalTestSupport.row(persistenceId, 2L, "old2"))))
        val result = Await
          .ready(
            fixture.store.update(JournalTestSupport.row(persistenceId, 2L, "new2")).runWith(Sink.head),
            30.seconds
          ).value.get
        last.getString("phase") match {
          case "done"    => result.isSuccess shouldBe true
          case "outside" => result.failed.get shouldBe a[JournalHeadAsyncUpdateEventUnsupportedException]
          case "refused" => result.failed.get shouldBe an[IllegalStateException]
          case phase     => fail(s"non-terminal ITF phase $phase")
        }

        transactions.size shouldBe conditions.size
        sequenceConditions.size shouldBe conditions.size
        transactions.zip(conditions.zip(sequenceConditions)).foreach { case (tx, (expected, expectedHeadNr)) =>
          val Vector(_: TransactItem.Update, put: TransactItem.Put) = tx.items
          val revisionCondition =
            if (expected == -1L) Condition.AttributeNotExists(revision)
            else
              Condition.Compare(
                Operand.Column(revision),
                CompareOp.Eq,
                Operand.Literal(DdbValue.Num(numeric(expected)))
              )
          put.condition shouldBe Some(
            Condition.And(
              Condition
                .Compare(
                  Operand.Column(schema.sequenceNr),
                  CompareOp.Eq,
                  Operand.Literal(DdbValue.Num(BigDecimal(expectedHeadNr)))
                ),
              revisionCondition
            )
          )
        }
        val key = RowKey(headTableName, AttributeMap.of(schema.persistenceId -> DdbValue.Str(persistenceId.asString)))
        val expectedHead = storedHead(number(last, "stored"), number(last, "head"), last.getString("event"))
        val Vector(OperationResult.Item(Some(actualHead))) =
          run(fixture.adapter.run(Operation.Get(headTableName, key, consistentRead = true)))
        actualHead.sorted shouldBe expectedHead.sorted
        storedAt(fixture.adapter, "account-1-2", 2L).flatMap(_.get(schema.message)) shouldBe
        Some(DdbValue.Bin(last.getString("journal").getBytes("UTF-8").toVector))
      }
    }
  }

  "reject a non-integral or out-of-range head number before sending a transaction" in {
    val invalid = Seq(BigDecimal(-1), BigDecimal("1.5"), BigDecimal(Long.MaxValue) + 1, BigDecimal("1e1000000"))
    for {
      value <- invalid
      (name, malformed) <- Seq(
        "sequence-nr" -> headItem().updated(AttributeName("sequence-nr"), DdbValue.Num(value)),
        "revision"    -> headItem().updated(AttributeName("revision"), DdbValue.Num(value)),
        "sequence-nr" -> headItem(events =
          Vector(
            headEvent(2, "old2"),
            DdbValue.M(Vector("sequence-nr" -> DdbValue.Num(value), "message" -> DdbValue.Bin(Vector.empty)))
          )
        )
      )
    } withClue(s"$name=$value: ") {
      val (adapter, store) = scriptedStore(Script(head = Some(malformed)), committed)
      val failure          = updateFailure(store)
      failure shouldBe an[IllegalStateException]
      failure.getMessage should include(name)
      adapter.transactions shouldBe empty
    }
  }

  "parse exact non-negative head and event numbers independently of whether revision can be advanced" in {
    val names = ObservedHead.Names(
      schema.sequenceNr,
      AttributeName("events"),
      AttributeName("revision"),
      "sequence-nr",
      "message"
    )
    Seq("0", "1", "2.0", Long.MaxValue.toString).foreach { input =>
      val value = DdbValue.Num(BigDecimal(input))
      val item =
        headItem(events = Vector(DdbValue.M(Vector("sequence-nr" -> value, "message" -> DdbValue.Bin(Vector.empty)))))
          .updated(schema.sequenceNr, value).updated(names.revision, value)
      val parsed   = ObservedHead.parse(item, names).toOption.get
      val expected = BigDecimal(input).toLongExact
      parsed.sequenceNr.value shouldBe expected
      parsed.events.head.sequenceNr.value shouldBe expected
      parsed.revision.map(_.value) shouldBe Some(expected)
    }
  }

  "reject an update at maximum head revision before sending a transaction" in {
    val (adapter, store) = scriptedStore(Script(head = Some(headItem(revision = Some(Long.MaxValue)))), committed)
    val failure          = updateFailure(store)
    failure shouldBe an[IllegalStateException]
    failure.getMessage should include("revision")
    adapter.transactions shouldBe empty
  }

  "update with head mode fails with an illegal state for a cancellation reason it does not know and does not retry" in {
    val (adapter, store) = scriptedStore(Script(), validationError)

    val failure = updateFailure(store)

    failure shouldBe an[IllegalStateException]
    failure.getMessage should include("ValidationError")
    adapter.transactions.size shouldBe 1
  }

  "update with head mode fails with an illegal state for a result it does not expect" in {
    val (_, store) = scriptedStore(Script(), OperationResult.Written(1))

    updateFailure(store) shouldBe an[IllegalStateException]
  }

  "update with head mode refuses a journal row over 400 KB before it reads or writes anything" in {
    val (adapter, store) = scriptedStore(Script(), committed)

    val failure = updateFailure(store, message = "x" * 410000)

    failure shouldBe a[JournalHeadJournalRowTooLargeException]
    adapter.transactions shouldBe empty
  }

  "update with head mode sends no transaction for an event outside the latest head write" in {
    val (adapter, store) = scriptedStore(Script())

    updateFailure(store, sequenceNr = 9L, message = "new9") shouldBe a[JournalHeadAsyncUpdateEventUnsupportedException]
    adapter.transactions shouldBe empty
  }

  "update with head mode sends no transaction when the JournalHead item does not exist" in {
    val (adapter, store) = scriptedStore(Script(head = None))

    updateFailure(store, sequenceNr = 1L, message = "new1") shouldBe a[JournalHeadMissingException]
    adapter.transactions shouldBe empty
  }

  "update with head mode refuses a head item over 400 KB with the head too large rejection" in {
    val big              = "x" * 130000
    val bigEvents        = Vector(headEvent(1, big), headEvent(2, big), headEvent(3, big))
    val (adapter, store) = scriptedStore(Script(head = Some(headItem(sequenceNr = 3, events = bigEvents))), committed)

    updateFailure(store, sequenceNr = 3L, message = "y" * 160000) shouldBe a[JournalHeadItemTooLargeException]
    adapter.transactions shouldBe empty
  }

  private def elapsedMillis(action: => Unit): Long = {
    val started = System.nanoTime()
    action
    (System.nanoTime() - started) / 1000000
  }

  "update with head mode waits for the backoff before it tries a throttled update again" in {
    val (_, store) = scriptedStore(Script(backoff = slowBackoff), throttled, committed)

    elapsedMillis(run(store.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))) should be >= 250L
  }

  "update with head mode does not wait when the backoff is disabled" in {
    val (_, store) = scriptedStore(Script(backoff = slowBackoff.copy(enabled = false)), throttled, committed)

    elapsedMillis(run(store.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))) should be < 200L
  }

  "update with head mode reads the head again without waiting when the head changed" in {
    val (_, store) = scriptedStore(Script(backoff = slowBackoff), headChanged, committed)

    elapsedMillis(run(store.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))) should be < 200L
  }

  "update with head mode retries ProvisionedThroughputExceeded like throttling" in {
    val (adapter, store) = scriptedStore(Script(), conditionFailedAt(0, "ProvisionedThroughputExceeded"), committed)

    run(store.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))

    adapter.transactions.size shouldBe 2
  }

  "update with head mode checks the journal row first when the row and the head conditions both failed" in {
    val bothFailed =
      OperationResult.TransactionRejected(
        Vector(ConditionFailure(0, "ConditionalCheckFailed"), ConditionFailure(1, "ConditionalCheckFailed"))
      )
    val (adapter, store) = scriptedStore(Script(row = Some(true)), bothFailed)

    val failure = updateFailure(store)

    failure shouldBe a[JournalHeadRowUpdateRejectedException]
    failure.asInstanceOf[JournalHeadRowUpdateRejectedException].reason shouldBe JournalRowUpdateRejection.RowDeleted
    adapter.transactions.size shouldBe 1
  }

  "update with head mode returns a recoverable failure when the row keeps changing during the check" in {
    val (adapter, store) = scriptedStore(Script(), rowConditionFailed, rowConditionFailed, rowConditionFailed)

    updateFailure(store) shouldBe a[JournalHeadConcurrentUpdateException]
    adapter.transactions.size shouldBe 3
  }

  "update with head mode builds the retry from the head it read again" in {
    val newer = headItem(revision = Some(5))
    val (adapter, store) = scriptedStore(
      Script(onTransaction = (_, memory) => memory.seed(headTableName, newer)),
      headChanged,
      committed
    )

    run(store.update(JournalTestSupport.row(persistenceId, 2L, "new2", ordering = 2L)))

    val Vector(_, retried: TransactItem.Put) = adapter.transactions(1).items
    retried.item.get(AttributeName("revision")) shouldBe Some(DdbValue.Num(BigDecimal(6)))
    retried.condition shouldBe Some(
      Condition.And(
        Condition.Compare(
          Operand.Column(AttributeName("sequence-nr")),
          CompareOp.Eq,
          Operand.Literal(DdbValue.Num(BigDecimal(2)))
        ),
        Condition.Compare(
          Operand.Column(AttributeName("revision")),
          CompareOp.Eq,
          Operand.Literal(DdbValue.Num(BigDecimal(5)))
        )
      )
    )
  }

  "update with head mode fails with an illegal state for every other shape of a malformed JournalHead item" in {
    def item(entries: (String, DdbValue)*): AttributeMap =
      AttributeMap(entries.toVector.map { case (name, value) => AttributeName(name) -> value })
    val id     = "persistence-id" -> DdbValue.Str(persistenceId.asString)
    val events = "events"         -> DdbValue.L(Vector(headEvent(2, "old2")))
    val malformed = Seq(
      item(id, "sequence-nr" -> DdbValue.Str("2"), events),
      item(id, "sequence-nr" -> DdbValue.Num(BigDecimal(2)), "revision" -> DdbValue.Str("1"), events),
      item(id, "sequence-nr" -> DdbValue.Num(BigDecimal(2)), "events"   -> DdbValue.L(Vector(DdbValue.Str("event")))),
      item(
        id,
        "sequence-nr" -> DdbValue.Num(BigDecimal(2)),
        "events"      -> DdbValue.L(Vector(DdbValue.M(Vector("sequence-nr" -> DdbValue.Num(BigDecimal(2))))))
      ),
      item(id, "sequence-nr" -> DdbValue.Num(BigDecimal(2)))
    )
    malformed.foreach { head =>
      val (adapter, store) = scriptedStore(Script(head = Some(head)), committed)

      updateFailure(store) shouldBe an[IllegalStateException]
      adapter.transactions shouldBe empty
    }
  }

  "update with head mode fails with an illegal state when DynamoDB cancels the transaction without a reason" in {
    val (adapter, store) = scriptedStore(Script(), OperationResult.TransactionRejected(Vector.empty))

    updateFailure(store) shouldBe an[IllegalStateException]
    adapter.transactions.size shouldBe 1
  }

  // --- keys of releases up to 1.3.0 (issue #1014) -------------------------------------------------------------------

  /** A partition key resolver whose ids that start with `account` had another key in 1.3.0: the id without its last
    * character. So `account-1` and `account-2` shared their 1.3.0 key `k-account-`, and the 1.3.0 key of `account-1z`
    * is the current key of `account-1`. `currentPad` and `legacyPad` lengthen the two keys.
    */
  private final class LegacyAwarePartitionKeyResolver(currentPad: String = "", legacyPad: String = "")
      extends PartitionKeyResolver
      with PartitionKeyResolver.LegacyKeys {
    override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
      PartitionKey(s"k-${persistenceId.asString}$currentPad")
    override def resolveLegacy(persistenceId: PersistenceId): Option[PartitionKey] =
      if (persistenceId.asString.startsWith("account"))
        Some(PartitionKey(s"k-${persistenceId.asString.dropRight(1)}$legacyPad"))
      else None
  }

  /** Writes rows under the 1.3.0 keys of `LegacyAwarePartitionKeyResolver`, as 1.3.0 did. */
  private final class AsIn130PartitionKeyResolver(legacyPad: String = "") extends PartitionKeyResolver {
    private val aware = new LegacyAwarePartitionKeyResolver(legacyPad = legacyPad)
    override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
      aware.resolveLegacy(persistenceId).getOrElse(aware.resolve(persistenceId, sequenceNumber))
  }

  private def legacyStores(
      adapter: DdbClientAdapter,
      currentPad: String = "",
      legacyPad: String = "",
      headConfig: Option[JournalHeadConfig] = None,
      writeBackoff: BackoffConfig = disabledBackoff
  ): (JournalRowStore, JournalRowStore) = {
    def store(resolver: PartitionKeyResolver) = new JournalRowStore(
      schema = schema,
      partitionKeyResolver = resolver,
      sortKeyResolver = sortKeyResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = writeBackoff,
      headConfig = headConfig
    )
    (
      store(new AsIn130PartitionKeyResolver(legacyPad)),
      store(new LegacyAwarePartitionKeyResolver(currentPad, legacyPad))
    )
  }

  private def storedAt(adapter: InMemoryDdbAdapter, partitionKey: String, sequenceNr: Long): Option[AttributeMap] =
    run(
      adapter.run(
        Operation.Get(
          schema.table,
          com.github.j5ik2o.pekko.persistence.dynamodb.ddb.RowKey(
            schema.table,
            AttributeMap.of(
              schema.partitionKey -> DdbValue.Str(partitionKey),
              schema.sortKey      -> DdbValue.Str("%019d".format(sequenceNr))
            )
          ),
          consistentRead = true
        )
      )
    ).head match {
      case OperationResult.Item(item) => item
      case other                      => fail(s"unexpected result: $other")
    }

  private val accountX = PersistenceId("account-1")
  private val accountY = PersistenceId("account-1z") // its 1.3.0 key is the current key of account-1
  private val accountZ = PersistenceId("account-2")  // shares the 1.3.0 key of account-1

  "a soft delete marks an event under its 1.3.0 key deleted there, even when the current key holds another id's event" in {
    val adapter        = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    val (in130, store) = legacyStores(adapter)
    run(in130.write(Seq(JournalTestSupport.row(accountX, 1L, "x1"))))
    run(in130.write(Seq(JournalTestSupport.row(accountY, 1L, "y1"))))

    run(store.write(Seq(JournalTestSupport.row(accountX, 1L, "x1", deleted = true)))) shouldBe Vector(1L)

    storedAt(adapter, "k-account-", 1L).flatMap(_.get(schema.deleted)) shouldBe Some(DdbValue.Bool(true))
    val other = storedAt(adapter, "k-account-1", 1L).get
    other.get(schema.persistenceId) shouldBe Some(DdbValue.Str(accountY.asString))
    other.get(schema.deleted) shouldBe Some(DdbValue.Bool(false))
    run(store.read(accountX, None, SequenceNumber(10), None, Some(false))) shouldBe empty
    run(store.read(accountY, None, SequenceNumber(10), None, Some(false))).map(_.sequenceNumber.value) shouldBe Vector(
      1L
    )
  }

  "a soft delete of an event under its current key writes it there" in {
    val adapter    = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    val (_, store) = legacyStores(adapter)
    run(store.write(Seq(JournalTestSupport.row(accountX, 2L, "x2"))))
    run(store.write(Seq(JournalTestSupport.row(accountX, 2L, "x2", deleted = true)))) shouldBe Vector(1L)
    storedAt(adapter, "k-account-1", 2L).flatMap(_.get(schema.deleted)) shouldBe Some(DdbValue.Bool(true))
    storedAt(adapter, "k-account-", 2L) shouldBe None
  }

  "a hard delete removes the event under its 1.3.0 key only while that key holds the same id and sequence number" in {
    val adapter        = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    val (in130, store) = legacyStores(adapter)
    run(in130.write(Seq(JournalTestSupport.row(accountZ, 1L, "z1")))) // the shared 1.3.0 key holds account-2
    run(in130.write(Seq(JournalTestSupport.row(accountX, 2L, "x2"))))

    run(
      store.delete(
        Seq(PersistenceIdWithSeqNr(accountX, SequenceNumber(1)), PersistenceIdWithSeqNr(accountX, SequenceNumber(2)))
      )
    )

    storedAt(adapter, "k-account-", 1L).flatMap(_.get(schema.persistenceId)) shouldBe Some(
      DdbValue.Str(accountZ.asString)
    )
    storedAt(adapter, "k-account-", 2L) shouldBe None
  }

  "an update falls back to the 1.3.0 key, and refuses a 1.3.0 key that holds another id's event" in {
    val adapter        = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    val (in130, store) = legacyStores(adapter)
    run(in130.write(Seq(JournalTestSupport.row(accountZ, 1L, "z1"))))
    run(in130.write(Seq(JournalTestSupport.row(accountX, 3L, "x3"))))

    run(store.update(JournalTestSupport.row(accountX, 3L, "x3-new", ordering = 3L)))
    storedAt(adapter, "k-account-", 3L).flatMap(_.get(schema.message)) shouldBe Some(
      DdbValue.Bin("x3-new".getBytes("UTF-8").toVector)
    )
    storedAt(adapter, "k-account-1", 3L) shouldBe None

    val refused = Await.result(
      store.update(JournalTestSupport.row(accountX, 1L, "must-not-be-written")).runWith(Sink.head).failed,
      30.seconds
    )
    refused shouldBe a[JournalHeadRowUpdateRejectedException]
    storedAt(adapter, "k-account-", 1L).flatMap(_.get(schema.message)) shouldBe Some(
      DdbValue.Bin("z1".getBytes("UTF-8").toVector)
    )
  }

  private def tombstoneKey(partition: String, seq: Long): RowKey =
    RowKey(
      schema.table,
      AttributeMap.of(
        schema.partitionKey -> DdbValue.Str(partition),
        schema.sortKey      -> DdbValue.Str("%019d".format(seq))
      )
    )

  private def assertTombstone(item: AttributeMap, id: PersistenceId, seq: Long): Unit = {
    item.get(schema.persistenceId) shouldBe Some(DdbValue.Str(id.asString))
    item.get(schema.sequenceNr) shouldBe Some(DdbValue.Num(seq))
    item.get(schema.deleted) shouldBe Some(DdbValue.Bool(true))
    item.get(schema.message) shouldBe Some(DdbValue.Bin(Vector.empty))
    item.get(schema.tags) shouldBe None
    item.get(schema.writeToken) shouldBe None
  }

  "a highest-row tombstone deduplicates reversed key-column names by physical identity" in {
    val reversedSchema = schema.copy(partitionKey = AttributeName("z-key"), sortKey = AttributeName("a-key"))
    val id             = PersistenceId("reversed-columns")
    val partition      = PartitionKey(s"k-${id.asString}")
    def key(seq: Long): RowKey =
      RowKey(
        reversedSchema.table,
        AttributeMap.of(
          reversedSchema.partitionKey -> DdbValue.Str(partition.asString),
          reversedSchema.sortKey      -> DdbValue.Str("%019d".format(seq))
        )
      )
    val baseAdapter = new InMemoryDdbAdapter(
      Map(reversedSchema.table -> Vector(reversedSchema.partitionKey, reversedSchema.sortKey))
    )
    def image(key: RowKey): Option[AttributeMap] =
      run(baseAdapter.run(Operation.Get(reversedSchema.table, key, consistentRead = true))).head match {
        case OperationResult.Item(item) => item
        case other                      => fail(s"unexpected Get result $other")
      }

    val updates = new java.util.concurrent.ConcurrentLinkedQueue[Operation.Update]()
    val plans   = new java.util.concurrent.ConcurrentLinkedQueue[HardDeletePlan]()
    val adapter = new DdbClientAdapter with HardDeleteTransport {
      override def capabilities: CapabilityProfile                                 = baseAdapter.capabilities
      override def close(): Unit                                                   = baseAdapter.close()
      override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = baseAdapter.queryAll(query)
      override def run(operation: Operation): Source[OperationResult, NotUsed] = {
        operation match {
          case update: Operation.Update => updates.add(update)
          case _                        => ()
        }
        baseAdapter.run(operation)
      }
      override private[dynamodb] def confirm(plan: HardDeletePlan): Source[OperationResult, NotUsed] = {
        plans.add(plan)
        baseAdapter.confirm(plan)
      }
    }
    val store = new JournalRowStore(
      schema = reversedSchema,
      partitionKeyResolver = new PartitionKeyResolver {
        override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey = partition
      },
      sortKeyResolver = sortKeyResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = disabledBackoff,
      headConfig = None
    )
    run(store.write(Seq(JournalTestSupport.row(id, 1L, "lower"))))
    run(store.write(Seq(JournalTestSupport.row(id, 2L, "soft", deleted = true))))
    run(store.write(Seq(JournalTestSupport.row(id, 3L, "highest"))))
    val lowerBefore = image(key(1L))
    val softBefore  = image(key(2L))

    val batch = run(store.readRowsForDeleteStrongly(id, Vector(SequenceNumber(3L)))).head
    val discovered = batch.results match {
      case Vector((3L, DeleteStrongRowResult.Present(rows))) =>
        rows.map(_._2) shouldBe Vector(RowKey(reversedSchema.table, key(3L).values.sorted))
        rows.map(_._2)
      case other => fail(s"unexpected strong-read result $other")
    }
    discovered.head should not be key(3L)
    RowKey(discovered.head.table, discovered.head.values.sorted) shouldBe
    RowKey(key(3L).table, key(3L).values.sorted)

    run(store.writeTombstone(id, SequenceNumber(3L), discovered)) shouldBe Vector(())

    plans.size() shouldBe 0
    updates.size() shouldBe 1
    updates.peek().key shouldBe key(3L)
    val retained = image(key(3L)).get
    retained.get(reversedSchema.persistenceId) shouldBe Some(DdbValue.Str(id.asString))
    retained.get(reversedSchema.sequenceNr) shouldBe Some(DdbValue.Num(3L))
    retained.get(reversedSchema.deleted) shouldBe Some(DdbValue.Bool(true))
    retained.get(reversedSchema.message) shouldBe Some(DdbValue.Bin(Vector.empty))
    image(key(1L)) shouldBe lowerBefore
    image(key(2L)) shouldBe softBefore
  }

  "a hard delete tombstone" - {
    val seq     = SequenceNumber(1L)
    val current = tombstoneKey("k-account-1", 1)
    val old     = tombstoneKey("k-account-", 1)
    val indexed = tombstoneKey("unresolvable", 1)

    "survives the undo of a persistAll that fails after the index read, in either order" - {
      for (undoFirst <- Seq(false, true)) {
        s"undo first = $undoFirst" in {
          val table      = newFixture().adapter
          val (_, store) = legacyStores(table)
          var keys       = Vector.empty[RowKey]
          val call = interleaved(
            table,
            accountX,
            "k-account-1",
            () =>
              store.readRowsWithKeys(accountX, SequenceNumber(Long.MaxValue), deleted = false).flatMapConcat { batch =>
                keys = batch.map(_._2).toVector
                if (undoFirst) Source.single(()) else store.writeTombstone(accountX, seq, keys)
              }
          )
          keys shouldBe Vector(current)
          call.failure.getMessage should include("the PutItem of 2")
          call.undidKey("k-account-1", 1L) shouldBe true
          if (undoFirst) {
            storedAt(table, "k-account-1", 1) shouldBe None
            run(store.writeTombstone(accountX, seq, keys))
          }
          assertTombstone(storedAt(table, "k-account-1", 1).get, accountX, 1)
          run(store.highestSequenceNr(accountX, None, None)) shouldBe Vector(Some(1L))
          run(store.read(accountX, None, seq, None, Some(false))) shouldBe empty
        }
      }
    }

    "commits or rejects all conditional mutations in the row fixture together" in {
      val table           = newFixture().adapter
      val (before, store) = legacyStores(table)
      val event           = JournalTestSupport.row(accountX, 1, "payload", tags = Some("blue"))
      run(before.write(Seq(event)))
      run(store.write(Seq(event)))
      val live   = storedAt(table, "k-account-1", 1).get
      val copy   = storedAt(table, "k-account-", 1).get
      val exists = Condition.AttributeExists(schema.partitionKey)
      val update = TransactItem.Update(
        schema.table,
        current,
        Vector(AttributeUpdate.Set(schema.deleted, DdbValue.Bool(true))),
        Some(exists)
      )
      def transaction(guard: Condition) =
        run(table.run(Operation.TransactWrite(Vector(update, TransactItem.Delete(schema.table, old, Some(guard))))))
      transaction(Condition.AttributeNotExists(schema.partitionKey)) shouldBe Vector(
        OperationResult.TransactionRejected(
          Vector(ConditionFailure(0, "None"), ConditionFailure(1, "ConditionalCheckFailed"))
        )
      )
      storedAt(table, "k-account-1", 1) shouldBe Some(live)
      storedAt(table, "k-account-", 1) shouldBe Some(copy)
      transaction(exists) shouldBe Vector(OperationResult.TransactionCommitted(2))
      storedAt(table, "k-account-1", 1) shouldBe Some(live.updated(schema.deleted, DdbValue.Bool(true)))
      storedAt(table, "k-account-", 1) shouldBe None
    }

    "roll back the highest update when the checked key appears at either slot" in {
      val columns = HardDeleteColumns(
        schema.partitionKey,
        schema.sortKey,
        schema.persistenceId,
        schema.sequenceNr,
        schema.deleted,
        schema.message,
        schema.ordering,
        schema.tags,
        schema.writeToken
      )
      for (occupied <- Vector(current, old)) {
        val table            = newFixture().adapter
        val (before, store)  = legacyStores(table)
        val alternate        = if (occupied == current) old else current
        val (writer, copier) = if (occupied == current) (store, before) else (before, store)
        val event            = JournalTestSupport.row(accountX, 1, "payload", tags = Some("blue"))
        run(writer.write(Seq(event)))

        def image(key: RowKey): Option[AttributeMap] =
          run(table.run(Operation.Get(schema.table, key, consistentRead = true))).head match {
            case OperationResult.Item(row) => row
            case result                    => fail(s"unexpected Get result $result")
          }

        val keys = Vector(current, old)
        val live = image(occupied).get
        image(alternate) shouldBe empty
        val plan = HardDeletePlan
          .prepare(schema.table, columns, accountX.asString, seq.value, keys, keys.map(key => key -> image(key))).fold(
            e => throw e,
            identity
          )
        run(copier.write(Seq(event)))
        val late = image(alternate).get
        val reasons = keys.zipWithIndex.map { case (key, i) =>
          ConditionFailure(i, if (key == alternate) "ConditionalCheckFailed" else "None")
        }
        run(table.confirm(plan)) shouldBe Vector(OperationResult.TransactionRejected(reasons))
        image(occupied) shouldBe Some(live)
        image(alternate) shouldBe Some(late)

        run(table.run(Operation.Delete(schema.table, alternate)))
        run(table.confirm(plan)) shouldBe Vector(OperationResult.TransactionCommitted(2))
        image(occupied) shouldBe Some(
          live
            .updated(schema.deleted, DdbValue.Bool(true))
            .updated(schema.message, DdbValue.Bin(Vector.empty)).removed(schema.tags).removed(schema.writeToken)
        )
        image(alternate) shouldBe empty
      }
    }

    // Read candidates once. The base table can change before the highest-row Update or the copy Delete arrives.
    for (softCopy <- Seq(false, true)) {
      s"preserves the bytes of a candidate soft deleted after the index read (duplicate copy = $softCopy)" in {
        val table           = newFixture().adapter
        val (before, store) = legacyStores(table)
        val event           = JournalTestSupport.row(accountX, 1, "payload", tags = Some("blue"))
        run(store.write(Seq(event)))
        if (softCopy) run(before.write(Seq(event)))
        val candidates = run(store.readRowsWithKeys(accountX, seq, deleted = false)).flatten.map(_._2)
        candidates.toSet shouldBe (if (softCopy) Set(current, old) else Set(current))
        val partition = if (softCopy) "k-account-" else "k-account-1"
        val initial   = storedAt(table, partition, 1).get
        table.seed(schema.table, initial.updated(schema.deleted, DdbValue.Bool(true)))
        val expected = initial.updated(schema.deleted, DdbValue.Bool(true))
        // Success requires a retained watermark, no new tombstone, and no remaining live copy.
        Await.result(
          store.writeTombstone(accountX, seq, candidates.sortBy(k => if (k == current) 0 else 1)).runWith(Sink.ignore),
          5.seconds
        )
        val preserved = storedAt(table, partition, 1)
        preserved.flatMap(_.get(schema.message)) shouldBe initial.get(schema.message)
        preserved shouldBe Some(expected)
        run(store.highestSequenceNr(accountX, None, None)) shouldBe Vector(Some(1L))
        run(store.read(accountX, None, seq, None, None)).size shouldBe 1
        run(store.read(accountX, None, seq, None, Some(false))) shouldBe empty
      }
    }

    "empties a tagged live row with a write token and removes the duplicate" in {
      val table           = newFixture().adapter
      val (before, store) = legacyStores(table)
      val event           = JournalTestSupport.row(accountX, 1, "tagged", tags = Some("blue"))
      run(store.write(Seq(event)))
      run(before.write(Seq(event)))
      val live = storedAt(table, "k-account-1", 1).get
      live.get(schema.writeToken) should not be empty
      live.get(schema.tags) should not be empty
      run(store.writeTombstone(accountX, seq, Seq(current, old)))
      val expected = live
        .updated(schema.deleted, DdbValue.Bool(true))
        .updated(schema.message, DdbValue.Bin(Vector.empty)).removed(schema.tags).removed(schema.writeToken)
      storedAt(table, "k-account-1", 1) shouldBe Some(expected)
      storedAt(table, "k-account-", 1) shouldBe None
    }

    for (
      variant <- com.github.j5ik2o.pekko.persistence.dynamodb.ddb.ClientVariant.all
        .filterNot(_.capabilities.transactWrite)
    ) {
      s"refuses the two-key operation on ${variant.clientVersion} without the private hard-delete capability before mutation" in {
        val table       = newFixture().adapter
        val (_, writer) = legacyStores(table)
        run(writer.write(Seq(JournalTestSupport.row(accountX, 1, "retain"))))
        val initial   = storedAt(table, "k-account-1", 1)
        val alternate = storedAt(table, "k-account-", 1)
        val mutations = new AtomicInteger()
        val adapter = new DdbClientAdapter {
          override def capabilities: CapabilityProfile                             = variant.capabilities
          override def queryAll(q: Operation.Query): Source[AttributeMap, NotUsed] = table.queryAll(q)
          override def close(): Unit                                               = ()
          override def run(op: Operation): Source[OperationResult, NotUsed] =
            com.github.j5ik2o.pekko.persistence.dynamodb.ddb.internal.OperationCapabilities
              .validate(capabilities, op) match {
              case Left(error) => Source.failed(new IllegalArgumentException(error.detail))
              case Right(_) =>
                if (!op.isInstanceOf[Operation.Get]) mutations.incrementAndGet()
                table.run(op)
            }
        }
        val (_, store) = legacyStores(adapter)
        val cause      = intercept[Exception](run(store.writeTombstone(accountX, seq, Seq(current))))
        cause.getMessage.toLowerCase(java.util.Locale.ROOT) should include("support")
        storedAt(table, "k-account-", 1) shouldBe alternate
        mutations.get() shouldBe 0
        storedAt(table, "k-account-1", 1) shouldBe initial
      }
    }

    for (
      (name, codes) <- Seq(
        "no reasons"       -> Vector.empty[String],
        "missing slot"     -> Vector("ConditionalCheckFailed"),
        "unknown slot"     -> Vector("ConditionalCheckFailed", "Unrecognized"),
        "no rejected slot" -> Vector("None", "None")
      )
    ) {
      s"stops after a cancelled highest transaction with $name" in {
        val table            = newFixture().adapter
        val (before, writer) = legacyStores(table)
        val event            = JournalTestSupport.row(accountX, 1, "preserve")
        run(before.write(Seq(event)))
        run(writer.write(Seq(event)))
        val live = storedAt(table, "k-account-1", 1).get
        val soft = storedAt(table, "k-account-", 1).get.updated(schema.deleted, DdbValue.Bool(true))
        table.seed(schema.table, soft)
        val reasons = codes.zipWithIndex.map { case (code, i) => ConditionFailure(i, code) }
        val adapter = new ScriptedTransactionAdapter(table, Seq(OperationResult.TransactionRejected(reasons)), _ => ())
        val (_, store) = legacyStores(adapter)
        intercept[Exception](run(store.writeTombstone(accountX, seq, Seq(current))))
        adapter.hardDeletes.size shouldBe 1
        val slots = adapter.hardDeletes.head.slots
        slots.size shouldBe 2
        slots.headOption.collect { case HardDeleteSlot.DeleteCopy(delete) => delete.key } shouldBe Some(current)
        slots.lastOption.collect { case HardDeleteSlot.ConditionCheck(key, _) => key } shouldBe Some(old)
        adapter.transactions shouldBe empty
        storedAt(table, "k-account-1", 1) shouldBe Some(live)
        storedAt(table, "k-account-", 1) shouldBe Some(soft)
      }
    }

    "does not remove a foreign copy when its key was reassigned after the read" in {
      val table           = newFixture().adapter
      val (before, store) = legacyStores(table)
      run(store.write(Seq(JournalTestSupport.row(accountX, 1, "ours", tags = Some("blue")))))
      run(before.write(Seq(JournalTestSupport.row(accountZ, 1, "foreign"))))
      val foreign = storedAt(table, "k-account-", 1)
      intercept[Exception](run(store.writeTombstone(accountX, seq, Seq(current, old))))
      run(store.highestSequenceNr(accountX, None, None)) shouldBe Vector(Some(1L))
      storedAt(table, "k-account-", 1) shouldBe foreign
    }

    "marks the legacy event found by a strong read after every indexed key refused the update" in {
      val table           = newFixture().adapter
      val (before, store) = legacyStores(table)
      run(before.write(Seq(JournalTestSupport.row(accountX, 1, "old"))))
      run(store.writeTombstone(accountX, seq, Seq(indexed)))
      assertTombstone(storedAt(table, "k-account-", 1).get, accountX, 1)
      storedAt(table, "k-account-1", 1) shouldBe None
    }

    def classifyWithoutMutation(table: InMemoryDdbAdapter, key: RowKey): IllegalStateException = {
      val readsOnly = new DdbClientAdapter with HardDeleteTransport {
        override val capabilities: CapabilityProfile = table.capabilities
        override def run(op: Operation): Source[OperationResult, NotUsed] = op match {
          case g: Operation.Get if g.consistentRead => table.run(g)
          case other                                => fail(s"unexpected request during classification: $other")
        }
        override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] =
          fail(s"unexpected index query during classification: $query")
        override private[dynamodb] def confirm(plan: HardDeletePlan): Source[OperationResult, NotUsed] =
          fail(s"unexpected highest transaction during classification: $plan")
        override def close(): Unit = ()
      }
      val (_, store) = legacyStores(readsOnly)
      intercept[IllegalStateException](run(store.writeTombstone(accountX, seq, Seq(key))))
    }

    "fails without changing an indexed row whose payload is missing or has the wrong type" in {
      for (payload <- Seq(None, Some(DdbValue.Str("unclassified")))) {
        val table      = newFixture().adapter
        val (_, store) = legacyStores(table)
        run(store.write(Seq(JournalTestSupport.row(accountX, 1, "one"))))
        val initial   = storedAt(table, "k-account-1", 1).get.removed(schema.message)
        val malformed = payload.fold(initial)(value => initial.updated(schema.message, value))
        table.seed(schema.table, malformed)
        val failure = classifyWithoutMutation(table, current)
        failure.getMessage should include("cannot be classified")
        storedAt(table, "k-account-1", 1) shouldBe Some(malformed)
        storedAt(table, "k-account-", 1) shouldBe None
      }
    }

    "identifies a different stored sequence number and leaves the entire row intact" in {
      val table      = newFixture().adapter
      val (_, store) = legacyStores(table)
      run(store.write(Seq(JournalTestSupport.row(accountX, 1, "one"))))
      val different = storedAt(table, "k-account-1", 1).get.updated(schema.sequenceNr, DdbValue.Num(99))
      table.seed(schema.table, different)
      val failure = classifyWithoutMutation(table, current)
      failure.getMessage should include("sequence number 99")
      storedAt(table, "k-account-1", 1) shouldBe Some(different)
      storedAt(table, "k-account-", 1) shouldBe None
    }

    "reports a key conflict without overwriting a foreign current row" in {
      val table           = newFixture().adapter
      val (before, store) = legacyStores(table)
      run(before.write(Seq(JournalTestSupport.row(accountY, 1, "foreign"))))
      val initial = storedAt(table, "k-account-1", 1)
      intercept[JournalRowStoreException.KeyConflict](run(store.writeTombstone(accountX, seq, Seq(indexed))))
      storedAt(table, "k-account-1", 1) shouldBe initial
    }

    for (reuse <- Seq(false, true)) {
      s"close every resource after repeated close failures (same exception instance=$reuse)" in {
        val first     = new IllegalStateException("first close")
        val second    = if (reuse) first else new IllegalStateException("second close")
        val different = new IllegalArgumentException("another close")
        val steps     = scala.collection.mutable.ArrayBuffer.empty[Int]
        def close(n: Int, error: Option[Throwable]): () => Unit = () => {
          steps += n
          error.foreach(e => throw e)
        }
        val failure = intercept[RuntimeException] {
          com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.OneAttemptLowerDelete.closeAll(
            close(1, Some(first)),
            close(2, Some(second)),
            close(3, Some(different)),
            close(4, None)
          )
        }
        info(s"close order=$steps first=$failure suppressed=${failure.getSuppressed.toVector}")
        steps.toVector shouldBe Vector(1, 2, 3, 4)
        (failure eq first) shouldBe true
        failure.getSuppressed.toVector shouldBe (if (reuse) Vector(different) else Vector(second, different))
      }
    }

    "stores distinct composite keys even when their printed values collide" in {
      val table = newFixture().adapter
      val p     = schema.partitionKey
      val s     = schema.sortKey
      val a     = AttributeMap.of(p -> DdbValue.Str("a)&" + s.value + "=Str(b"), s -> DdbValue.Str("c"))
      val b     = AttributeMap.of(p -> DdbValue.Str("a"), s -> DdbValue.Str("b)&" + s.value + "=Str(c"))
      val request =
        Operation.TransactWrite(Vector(TransactItem.Put(schema.table, a), TransactItem.Put(schema.table, b)))
      run(table.run(request))
      for (row <- Seq(a, b)) {
        run(table.run(Operation.Get(schema.table, RowKey(schema.table, row), consistentRead = true))) shouldBe
        Vector(OperationResult.Item(Some(row)))
      }
      val pid   = DdbValue.Str("pages")
      val first = a.updated(schema.persistenceId, pid)
      val last  = b.updated(schema.persistenceId, pid)
      table.seed(schema.table, first)
      table.seed(schema.table, last)
      val page = Operation.Query(schema.table, None, schema.persistenceId -> pid, limit = Some(1))
      run(table.run(page)) shouldBe Vector(OperationResult.Items(Vector(first), Some(a)))
      run(table.run(page.copy(exclusiveStartKey = Some(AttributeMap(a.entries.reverse))))) shouldBe
      Vector(OperationResult.Items(Vector(last), None))
      run(table.run(page.copy(exclusiveStartKey = Some(b)))) shouldBe Vector(OperationResult.Items(Vector.empty, None))
      run(table.run(Operation.Delete(schema.table, RowKey(schema.table, a))))
      run(table.run(Operation.Get(schema.table, RowKey(schema.table, b), consistentRead = true))) shouldBe
      Vector(OperationResult.Item(Some(last)))
    }

    "rejects a repeated physical key in a transaction even when its attributes are reversed" in {
      val table    = newFixture().adapter
      val key      = current.values
      val original = key.updated(schema.message, DdbValue.Str("original"))
      val reversed = RowKey(schema.table, AttributeMap(key.entries.reverse))
      table.seed(schema.table, original)
      val request = Operation.TransactWrite(
        Vector(
          TransactItem.Put(schema.table, key.updated(schema.message, DdbValue.Str("replacement"))),
          TransactItem.Delete(schema.table, reversed)
        )
      )
      val failure = intercept[IllegalArgumentException](run(table.run(request)))
      failure.getMessage should include("two transaction actions address the same item")
      run(table.run(Operation.Get(schema.table, reversed, consistentRead = true))) shouldBe
      Vector(OperationResult.Item(Some(original)))
    }

    for (scenario <- Seq("read fails", "put races", "put always refused", "update fails", "put fails")) {
      scenario in {
        val table = newFixture().adapter
        val reads = new java.util.concurrent.ConcurrentLinkedQueue[Operation.Get]()
        val puts  = new AtomicInteger()

        var verifiedReads = 0
        val injected      = new IllegalStateException(scenario)
        val adapter = new DdbClientAdapter with HardDeleteTransport {
          override val capabilities: CapabilityProfile                                 = table.capabilities
          override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = table.queryAll(query)
          override def close(): Unit                                                   = ()
          override def run(op: Operation): Source[OperationResult, NotUsed] = op match {
            case g: Operation.Get =>
              reads.add(g)
              if (scenario == "read fails") Source.failed(injected) else table.run(g)
            case other => table.run(other)
          }

          override private[dynamodb] def confirm(plan: HardDeletePlan): Source[OperationResult, NotUsed] = {
            val allReads     = reads.toArray(Array.empty[Operation.Get]).toVector
            val attemptReads = allReads.drop(verifiedReads)
            attemptReads.map(_.key) should contain theSameElementsAs Seq(current, old, indexed)
            all(attemptReads.map(_.consistentRead)) shouldBe true
            verifiedReads = allReads.size
            val put = plan.slots.zipWithIndex.collectFirst { case (HardDeleteSlot.PutTombstone(item), slot) =>
              item -> slot
            }
            put match {
              case Some((item, slot)) =>
                val attempt = puts.incrementAndGet()
                plan.slots.size shouldBe 3
                item.condition shouldBe Some(Condition.AttributeNotExists(schema.partitionKey))
                if (scenario == "put fails") Source.failed(injected)
                else if (scenario == "put always refused" || (scenario == "put races" && attempt == 1))
                  Source.single(OperationResult.TransactionRejected(plan.slots.indices.map { i =>
                    ConditionFailure(i, if (i == slot) "ConditionalCheckFailed" else "None")
                  }.toVector))
                else table.confirm(plan)
              case None if scenario == "update fails" && plan.slots.exists(_.isInstanceOf[HardDeleteSlot.EmptyLive]) =>
                Source.failed(injected)
              case None => table.confirm(plan)
            }
          }
        }
        val (_, store) = legacyStores(adapter)
        if (scenario == "update fails") run(store.write(Seq(JournalTestSupport.row(accountX, 1, "live"))))
        def write(): Unit = { run(store.writeTombstone(accountX, seq, Seq(indexed))); () }
        scenario match {
          case "put races" =>
            write()
            puts.get() shouldBe 2
            reads.size() should be >= 6
            assertTombstone(storedAt(table, "k-account-1", 1).get, accountX, 1)
          case "put always refused" =>
            intercept[Exception](write())
            puts.get() should be >= 2
            puts.get() should be <= 3
          case _ =>
            val failure = intercept[Exception](write())
            Iterator.iterate[Throwable](failure)(_.getCause).takeWhile(_ != null).toList should contain(injected)
            puts.get() shouldBe (if (scenario == "put fails") 1 else 0)
        }
        val gets = reads.toArray(Array.empty[Operation.Get]).toVector
        all(gets.map(_.consistentRead)) shouldBe true
        if (puts.get() > 0) gets.map(_.key).toSet shouldBe Set(current, old, indexed)
      }
    }
  }

  /** Review of #1055: call A puts the new event of `account-1` at 1, and before A fails at 2, another call soft deletes
    * that event. Its key has a 1.3.0 key, so the soft delete updates the row in place: the row keeps the write-token of
    * A and becomes `deleted = true`. The undo of A must not delete that row, because it is the soft deleted event and
    * no longer the new event that A put.
    */
  "the undo of a failed write keeps its new event that a soft delete through the 1.3.0 key path rewrote in place" in {
    val table           = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    val (_, softDelete) = legacyStores(table)
    val afterSoftDelete = new java.util.concurrent.atomic.AtomicReference[Option[AttributeMap]](None)
    val putItems        = new java.util.concurrent.ConcurrentLinkedQueue[AttributeMap]()
    val deleteKeys      = new java.util.concurrent.ConcurrentLinkedQueue[AttributeMap]()
    def sequenceNrOf(item: AttributeMap): Option[Long] =
      item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong }
    val adapter = new DdbClientAdapter {
      override val capabilities: CapabilityProfile = table.capabilities
      override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
        case put: Operation.Put if sequenceNrOf(put.item).contains(2L) =>
          putItems.add(put.item)
          // The PutItem of 1 was applied when its request was made; the other call soft deletes it now, then the
          // PutItem of 2 fails without reaching the table.
          softDelete
            .write(Seq(JournalTestSupport.row(accountX, 1L, "x1", deleted = true)))
            .flatMapConcat { _ =>
              afterSoftDelete.set(storedAt(table, "k-account-1", 1L))
              Source.failed(new IllegalStateException("injected: the PutItem of 2 was not applied"))
            }
        case put: Operation.Put =>
          putItems.add(put.item)
          table.run(put)
        case delete: Operation.Delete =>
          deleteKeys.add(delete.key.values)
          table.run(delete)
        case other => table.run(other)
      }
      override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = table.queryAll(query)
      override def close(): Unit                                                   = ()
    }
    val (_, store) = legacyStores(adapter)

    val failure = Await.result(
      store
        .write(Seq(JournalTestSupport.row(accountX, 1L, "x1"), JournalTestSupport.row(accountX, 2L, "x2")))
        .runWith(Sink.ignore)
        .failed,
      30.seconds
    )
    failure.getMessage should include("the PutItem of 2")

    val tokenOfA = putItems
      .toArray(Array.empty[AttributeMap]).toVector.find(item => sequenceNrOf(item).contains(1L))
      .flatMap(_.get(schema.writeToken))
    withClue("the premise: call A put 1 with its write-token: ")(tokenOfA.isDefined shouldBe true)
    withClue("the premise: the soft delete rewrote the row in place, keeping the write-token of A: ") {
      afterSoftDelete.get.flatMap(_.get(schema.deleted)) shouldBe Some(DdbValue.Bool(true))
      afterSoftDelete.get.flatMap(_.get(schema.writeToken)) shouldBe tokenOfA
    }
    withClue("the premise: the undo of A sent a DeleteItem for the key of 1: ") {
      deleteKeys
        .toArray(Array.empty[AttributeMap]).toVector.exists(key =>
          key.get(schema.partitionKey).contains(DdbValue.Str("k-account-1")) &&
          key.get(schema.sortKey).contains(DdbValue.Str("%019d".format(1L)))
        ) shouldBe true
    }
    withClue("the soft deleted event is kept: ") {
      storedAt(table, "k-account-1", 1L).flatMap(_.get(schema.deleted)) shouldBe Some(DdbValue.Bool(true))
    }
    withClue("the replay does not return the soft deleted event: ") {
      run(store.read(accountX, None, SequenceNumber(10), None, Some(false))) shouldBe empty
    }
    withClue("the highest sequence number counts it, so the next write starts above it: ") {
      run(store.highestSequenceNr(accountX, None, None)) shouldBe Vector(Some(1L))
    }
  }

  /** What happened in a call A that put rows 1 and 2 of `id` while another call acted on row 1 between the PutItem of 1
    * and the failure of the PutItem of 2: the failure of A, the item of every PutItem that A sent, the row under the
    * key of 1 just after the other call, and the keys of the DeleteItems of the undo of A.
    */
  private final case class Interleaved(
      failure: Throwable,
      puts: Vector[AttributeMap],
      afterOther: Option[AttributeMap],
      deleteKeys: Vector[AttributeMap]
  ) {
    def tokenOf(sequenceNr: Long): Option[DdbValue] =
      puts
        .find(_.get(schema.sequenceNr).contains(DdbValue.Num(BigDecimal(sequenceNr)))).flatMap(_.get(schema.writeToken))

    def undidKey(partitionKey: String, sequenceNr: Long): Boolean =
      deleteKeys.exists(key =>
        key.get(schema.partitionKey).contains(DdbValue.Str(partitionKey)) &&
        key.get(schema.sortKey).contains(DdbValue.Str("%019d".format(sequenceNr)))
      )
  }

  /** Runs call A over `table` for rows 1 and 2 of `id` under the current key `partitionKey`. The PutItem of 1 is
    * applied at once; when the PutItem of 2 is sent, `other` runs to its end on `table`, and then the PutItem of 2
    * fails without reaching the table, so A undoes what it put.
    */
  private def interleaved(
      table: InMemoryDdbAdapter,
      id: PersistenceId,
      partitionKey: String,
      other: () => Source[Any, NotUsed]
  ): Interleaved = {
    val afterOther = new java.util.concurrent.atomic.AtomicReference[Option[AttributeMap]](None)
    val putItems   = new java.util.concurrent.ConcurrentLinkedQueue[AttributeMap]()
    val deleteKeys = new java.util.concurrent.ConcurrentLinkedQueue[AttributeMap]()
    val adapter = new DdbClientAdapter {
      override val capabilities: CapabilityProfile = table.capabilities
      override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
        case put: Operation.Put if put.item.get(schema.sequenceNr).contains(DdbValue.Num(BigDecimal(2L))) =>
          putItems.add(put.item)
          other()
            .fold(())((_, _) => ())
            .flatMapConcat { _ =>
              afterOther.set(storedAt(table, partitionKey, 1L))
              Source.failed[OperationResult](new IllegalStateException("injected: the PutItem of 2 was not applied"))
            }
        case put: Operation.Put =>
          putItems.add(put.item)
          table.run(put)
        case delete: Operation.Delete =>
          deleteKeys.add(delete.key.values)
          table.run(delete)
        case op => table.run(op)
      }
      override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = table.queryAll(query)
      override def close(): Unit                                                   = ()
    }
    val (_, store) = legacyStores(adapter)
    val failure = Await.result(
      store
        .write(
          Seq(JournalTestSupport.row(id, 1L, s"${id.asString}-1"), JournalTestSupport.row(id, 2L, s"${id.asString}-2"))
        )
        .runWith(Sink.ignore)
        .failed,
      30.seconds
    )
    Interleaved(
      failure,
      putItems.toArray(Array.empty[AttributeMap]).toVector,
      afterOther.get,
      deleteKeys.toArray(Array.empty[AttributeMap]).toVector
    )
  }

  /** P9s of the #1026 design (review of #1055), the PutItem path: `member-1` has no 1.3.0 key, so a soft delete of its
    * event at 1 between the PutItem of 1 and the failure of call A rewrites the row with a PutItem, which carries no
    * write-token. The undo of A must not delete the soft deleted event: it is kept, the replay does not return it, and
    * the highest sequence number counts it.
    */
  "the undo of a failed write keeps its new event that a soft delete through the PutItem path rewrote" in {
    val table           = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    val (_, softDelete) = legacyStores(table)
    val member          = PersistenceId("member-1")
    val call = interleaved(
      table,
      member,
      "k-member-1",
      () => softDelete.write(Seq(JournalTestSupport.row(member, 1L, "member-1-1", deleted = true)))
    )

    call.failure.getMessage should include("the PutItem of 2")
    withClue("the premise: call A put 1 with its write-token: ")(call.tokenOf(1L) should not be empty)
    withClue("the premise: the soft delete rewrote the row with a PutItem, without the write-token of A: ") {
      call.afterOther.flatMap(_.get(schema.deleted)) shouldBe Some(DdbValue.Bool(true))
      call.afterOther.flatMap(_.get(schema.writeToken)) shouldBe None
    }
    withClue("the premise: the undo of A sent a DeleteItem for the key of 1: ")(
      call.undidKey("k-member-1", 1L) shouldBe true
    )
    withClue("the soft deleted event is kept: ") {
      storedAt(table, "k-member-1", 1L).flatMap(_.get(schema.deleted)) shouldBe Some(DdbValue.Bool(true))
    }
    withClue("the replay does not return the soft deleted event: ") {
      run(softDelete.read(member, None, SequenceNumber(10), None, Some(false))) shouldBe empty
    }
    withClue("the highest sequence number counts it, so the next write starts above it: ") {
      run(softDelete.highestSequenceNr(member, None, None)) shouldBe Vector(Some(1L))
    }
  }

  /** P9u of the #1026 design (review of #1055), a record and not a guard: an `update` of the event at 1 between the
    * PutItem of 1 and the failure of call A rewrites the row in place, keeping the write-token of A and `deleted =
    * false`. The undo of A therefore deletes the updated row. The design accepts this as the same case as F_window: A
    * reports a failure, so its event was never stored, and the update was an update of an event that is not kept.
    */
  "the undo of a failed write deletes its new event that an update rewrote before the undo (recorded, accepted)" in {
    val table      = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    val (_, other) = legacyStores(table)
    val member     = PersistenceId("member-2")
    val call = interleaved(
      table,
      member,
      "k-member-2",
      () => other.update(JournalTestSupport.row(member, 1L, "member-2-1-updated"))
    )

    call.failure.getMessage should include("the PutItem of 2")
    withClue("the premise: call A put 1 with its write-token: ")(call.tokenOf(1L) should not be empty)
    withClue("the premise: the update rewrote the row in place, keeping the write-token of A and deleted = false: ") {
      call.afterOther.flatMap(_.get(schema.message)) shouldBe Some(
        DdbValue.Bin(JournalTestSupport.row(member, 1L, "member-2-1-updated").message.toVector)
      )
      call.afterOther.flatMap(_.get(schema.writeToken)) shouldBe call.tokenOf(1L)
      call.afterOther.flatMap(_.get(schema.deleted)) shouldBe Some(DdbValue.Bool(false))
    }
    withClue("the premise: the undo of A sent a DeleteItem for the key of 1: ")(
      call.undidKey("k-member-2", 1L) shouldBe true
    )
    withClue("the undo of A deleted the updated row: ")(storedAt(table, "k-member-2", 1L) shouldBe None)
  }

  "an update with head mode checks the size of the row with the key that the row is stored under" in {
    val columns = com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalColumnsDefConfig(
      sourceConfig = com.typesafe.config.ConfigFactory.empty(),
      partitionKeyColumnName = "pkey",
      sortKeyColumnName = "skey",
      persistenceIdColumnName = "persistence-id",
      sequenceNrColumnName = "sequence-nr",
      deletedColumnName = "deleted",
      messageColumnName = "message",
      orderingColumnName = "ordering",
      tagsColumnName = "tags"
    )
    val pad = "p" * 1000
    def sizeOf(message: String, partitionKey: String) =
      com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.DynamoDBItemSizeCalculator.journalItemSize(
        JournalTestSupport.row(accountX, 2L, message, ordering = 2L),
        columns,
        PartitionKey(partitionKey),
        com.github.j5ik2o.pekko.persistence.dynamodb.journal.SortKey("%019d".format(2L))
      )
    val limit = com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.JournalHeadLimits.MaxItemSizeBytes
    // fits under the shorter key and not under the key that is 1,000 bytes longer
    val message = "x" * (limit - 100 - sizeOf("", "k-account-"))
    sizeOf(message, "k-account-") should be <= limit
    sizeOf(message, s"k-account-1$pad") should be > limit

    def scenario(currentPad: String, legacyPad: String): (ScriptedTransactionAdapter, Either[Throwable, Unit]) = {
      val inMemory = new InMemoryDdbAdapter(
        Map(
          schema.table  -> Vector(schema.partitionKey, schema.sortKey),
          headTableName -> Vector(AttributeName("persistence-id"))
        )
      )
      inMemory.seed(headTableName, headItem())
      val (in130, _) = legacyStores(inMemory, currentPad, legacyPad)
      run(in130.write(Seq(JournalTestSupport.row(accountX, 2L, "old2"))))
      val adapter    = new ScriptedTransactionAdapter(inMemory, Seq(committed), _ => ())
      val (_, store) = legacyStores(adapter, currentPad, legacyPad, Some(headModeConfig))
      val result = Await
        .ready(
          store.update(JournalTestSupport.row(accountX, 2L, message, ordering = 2L)).runWith(Sink.head),
          30.seconds
        ).value.get.toEither.map(_ => ())
      (adapter, result)
    }

    // The row is under the short 1.3.0 key: the update fits and goes to that key.
    val (fits, fitsResult) = scenario(currentPad = pad, legacyPad = "")
    fitsResult shouldBe Right(())
    fits.transactions.flatMap(_.items).collect { case TransactItem.Update(_, key, _, _) =>
      key.values.get(schema.partitionKey)
    } shouldBe Vector(Some(DdbValue.Str("k-account-")))

    // The row is under the long 1.3.0 key: the update is refused before any transaction.
    val (tooLarge, tooLargeResult) = scenario(currentPad = "", legacyPad = pad)
    tooLargeResult.left.toOption.get shouldBe a[JournalHeadJournalRowTooLargeException]
    tooLarge.transactions shouldBe empty
  }

  /** Applies the first `times` operations that `lose` selects and then fails them, as when DynamoDB applied a request
    * but its response was lost, so the store sends the request again.
    */
  private final class LostResponseAdapter(delegate: InMemoryDdbAdapter, lose: Operation => Boolean, times: Int)
      extends DdbClientAdapter {
    private val lost = new AtomicInteger(0)

    def lostResponses: Int = lost.get()

    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] =
      if (lose(operation) && lost.get() < times) {
        JournalRowStoreSpec.this.run(delegate.run(operation)) // applied
        lost.incrementAndGet()
        Source.failed(new RuntimeException("the response was lost"))
      } else delegate.run(operation)

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = delegate.close()
  }

  private val retryingBackoff = fastBackoff.copy(enabled = true, maxRestarts = 3)

  private def underKey(partitionKey: String)(operation: Operation): Boolean = operation match {
    case Operation.Update(_, key, _, _) => key.values.get(schema.partitionKey).contains(DdbValue.Str(partitionKey))
    case Operation.Delete(_, key, _)    => key.values.get(schema.partitionKey).contains(DdbValue.Str(partitionKey))
    case _                              => false
  }

  "an operation on a 1.3.0 key is applied once when its response is lost and it is sent again" - {

    "a soft delete, also when the current key holds another id's event" in {
      val inMemory   = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
      val (in130, _) = legacyStores(inMemory)
      run(in130.write(Seq(JournalTestSupport.row(accountX, 1L, "x1"))))
      run(in130.write(Seq(JournalTestSupport.row(accountY, 1L, "y1"))))
      val adapter    = new LostResponseAdapter(inMemory, underKey("k-account-"), times = 1)
      val (_, store) = legacyStores(adapter, writeBackoff = retryingBackoff)

      run(store.write(Seq(JournalTestSupport.row(accountX, 1L, "x1", deleted = true)))) shouldBe Vector(1L)

      adapter.lostResponses shouldBe 1
      storedAt(inMemory, "k-account-", 1L).flatMap(_.get(schema.deleted)) shouldBe Some(DdbValue.Bool(true))
      val other = storedAt(inMemory, "k-account-1", 1L).get
      other.get(schema.persistenceId) shouldBe Some(DdbValue.Str(accountY.asString))
      other.get(schema.deleted) shouldBe Some(DdbValue.Bool(false))
    }

    "a soft delete of an event under the current key, which writes no copy of it" in {
      val inMemory   = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
      val adapter    = new LostResponseAdapter(inMemory, underKey("k-account-1"), times = 1)
      val (_, store) = legacyStores(adapter, writeBackoff = retryingBackoff)
      run(store.write(Seq(JournalTestSupport.row(accountX, 2L, "x2"))))

      run(store.write(Seq(JournalTestSupport.row(accountX, 2L, "x2", deleted = true)))) shouldBe Vector(1L)

      adapter.lostResponses shouldBe 1
      storedAt(inMemory, "k-account-1", 2L).flatMap(_.get(schema.deleted)) shouldBe Some(DdbValue.Bool(true))
      storedAt(inMemory, "k-account-", 2L) shouldBe None
    }

    "a hard delete" in {
      val inMemory   = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
      val (in130, _) = legacyStores(inMemory)
      run(in130.write(Seq(JournalTestSupport.row(accountX, 1L, "x1"))))
      val adapter    = new LostResponseAdapter(inMemory, underKey("k-account-"), times = 1)
      val (_, store) = legacyStores(adapter, writeBackoff = retryingBackoff)

      run(store.delete(Seq(PersistenceIdWithSeqNr(accountX, SequenceNumber(1)))))

      adapter.lostResponses shouldBe 1
      storedAt(inMemory, "k-account-", 1L) shouldBe None
    }

    "an in-place update" in {
      val inMemory   = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
      val (in130, _) = legacyStores(inMemory)
      run(in130.write(Seq(JournalTestSupport.row(accountX, 3L, "x3"))))
      val adapter    = new LostResponseAdapter(inMemory, underKey("k-account-"), times = 1)
      val (_, store) = legacyStores(adapter, writeBackoff = retryingBackoff)

      run(store.update(JournalTestSupport.row(accountX, 3L, "x3-new", ordering = 3L)))

      adapter.lostResponses shouldBe 1
      storedAt(inMemory, "k-account-", 3L).flatMap(_.get(schema.message)) shouldBe Some(
        DdbValue.Bin("x3-new".getBytes("UTF-8").toVector)
      )
      storedAt(inMemory, "k-account-1", 3L) shouldBe None
    }
  }
}
