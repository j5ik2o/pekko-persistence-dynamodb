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
  CapabilityProfile,
  DdbClientAdapter,
  DdbValue,
  Operation,
  OperationResult,
  RowKey
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.DuplicateJournalEventsException
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.JournalTestSupport
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ PartitionKey, PartitionKeyResolver }
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.Await
import scala.concurrent.duration._

object SuppressedWriteCausesSpec {

  /** The PutItem of the row `sequenceNr` failed without reaching the table. */
  final class PutNotApplied(val sequenceNr: Long)
      extends RuntimeException(s"injected: the PutItem of sequence number $sequenceNr was not applied")

  /** The GetItem that classifies the refused row `sequenceNr` failed. */
  final class ReadNotAnswered(val sequenceNr: Long)
      extends RuntimeException(s"injected: the GetItem of sequence number $sequenceNr failed")
}

/** Review of #1055: when a write fails with `DuplicateJournalEventsException` or with a `KeyConflict`, which rank above
  * a plain failure, the failures of the other rows are still in the failure, suppressed: the cause of every `Failed`
  * row, and the failed read of every refused row whose key could not be read.
  */
final class SuppressedWriteCausesSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {

  import JournalTestSupport.{ disabledBackoff, row, schema, sortKeyResolver }
  import SuppressedWriteCausesSpec._

  private implicit val system: ActorSystem = ActorSystem("suppressed-write-causes-spec")

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds)
    super.afterAll()
  }

  private val idA = PersistenceId("account-a")
  private val idB = PersistenceId("account-b")

  /** Every persistence id shares the key of each sequence number, so a row of `account-b` refuses one of `account-a`.
    */
  private val sharedPartitionKey: PartitionKeyResolver = new PartitionKeyResolver {
    override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
      PartitionKey("shared")
  }

  /** Fails the PutItem of each sequence number in `putFails` and the GetItem of each one in `readFails`. */
  private final class FailingAdapter(delegate: InMemoryDdbAdapter, putFails: Set[Long], readFails: Set[Long])
      extends DdbClientAdapter {
    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
      case put: Operation.Put =>
        put.item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong } match {
          case Some(seq) if putFails(seq) => Source.failed(new PutNotApplied(seq))
          case _                          => delegate.run(put)
        }
      case get: Operation.Get =>
        readFails.find(seq => keyOf(seq) == get.key) match {
          case Some(seq) => Source.failed(new ReadNotAnswered(seq))
          case None      => delegate.run(get)
        }
      case other => delegate.run(other)
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = ()
  }

  private def storeOver(adapter: DdbClientAdapter): JournalRowStore =
    new JournalRowStore(
      schema = schema,
      partitionKeyResolver = sharedPartitionKey,
      sortKeyResolver = sortKeyResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = disabledBackoff,
      headConfig = None
    )

  private def keyOf(sequenceNr: Long): RowKey =
    storeOver(new InMemoryDdbAdapter(Map.empty)).keyCodec
      .keyOf(idA, SequenceNumber(sequenceNr), sharedPartitionKey, sortKeyResolver)
      .toOption
      .get

  /** Seeds the rows, then writes rows 1 and 2 of `account-a` through an adapter that fails as told. */
  private def failureOf(seeded: Seq[(PersistenceId, Long)], putFails: Set[Long], readFails: Set[Long]): Throwable = {
    val table = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    seeded.foreach { case (id, seq) =>
      Await.result(storeOver(table).write(Seq(row(id, seq, s"another-write-$seq"))).runWith(Sink.ignore), 10.seconds)
    }
    Await.result(
      storeOver(new FailingAdapter(table, putFails, readFails))
        .write(Seq(row(idA, 1L, "a1"), row(idA, 2L, "a2")))
        .runWith(Sink.ignore)
        .failed,
      10.seconds
    )
  }

  private def suppressedPutFailures(failure: Throwable): Set[Long] =
    failure.getSuppressed.toSeq.collect { case put: PutNotApplied => put.sequenceNr }.toSet

  private def suppressedReadFailures(failure: Throwable): Set[Long] =
    failure.getSuppressed.toSeq.collect { case read: ReadNotAnswered => read.sequenceNr }.toSet

  "a write that fails with DuplicateJournalEventsException keeps in it, suppressed," - {

    "the cause of a row whose PutItem failed" in {
      val failure = failureOf(seeded = Seq(idA -> 1L), putFails = Set(2L), readFails = Set.empty)
      failure match {
        case duplicate: DuplicateJournalEventsException => duplicate.sequenceNrs shouldBe Seq(1L)
        case other                                      => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      suppressedPutFailures(failure) shouldBe Set(2L)
    }

    "the failed read of a refused row whose key could not be read" in {
      val failure = failureOf(seeded = Seq(idA -> 1L, idB -> 2L), putFails = Set.empty, readFails = Set(2L))
      failure match {
        case duplicate: DuplicateJournalEventsException => duplicate.sequenceNrs shouldBe Seq(1L)
        case other                                      => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      suppressedReadFailures(failure) shouldBe Set(2L)
    }
  }

  "a write that fails with the KeyConflict of its lowest refused row keeps in it, suppressed," - {

    "the cause of a row whose PutItem failed" in {
      val failure = failureOf(seeded = Seq(idB -> 1L), putFails = Set(2L), readFails = Set.empty)
      failure match {
        case conflict: JournalRowStoreException.KeyConflict =>
          conflict.sequenceNr shouldBe 1L
          conflict.conflictingPersistenceId shouldBe Some(idB.asString)
        case other => fail(s"expected the KeyConflict of 1, got $other")
      }
      suppressedPutFailures(failure) shouldBe Set(2L)
    }

    "the failed read of another refused row whose key could not be read" in {
      val failure = failureOf(seeded = Seq(idB -> 1L, idB -> 2L), putFails = Set.empty, readFails = Set(2L))
      failure match {
        case conflict: JournalRowStoreException.KeyConflict =>
          conflict.sequenceNr shouldBe 1L
          conflict.conflictingPersistenceId shouldBe Some(idB.asString)
        case other => fail(s"expected the KeyConflict of 1, got $other")
      }
      suppressedReadFailures(failure) shouldBe Set(2L)
    }
  }
}
