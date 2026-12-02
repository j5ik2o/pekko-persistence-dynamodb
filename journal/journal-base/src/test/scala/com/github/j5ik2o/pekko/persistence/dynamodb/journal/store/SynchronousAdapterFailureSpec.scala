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
  CapabilityProfile,
  DdbClientAdapter,
  DdbValue,
  Operation,
  OperationResult,
  RowKey
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.JournalTestSupport
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ PartitionKey, PartitionKeyResolver }
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Await
import scala.concurrent.duration._

object SynchronousAdapterFailureSpec {

  /** A failure that the adapter threw from `run` itself, before it returned a `Source`, for the row `sequenceNr`. */
  final class ThrownByAdapter(val request: String, val sequenceNr: Long)
      extends RuntimeException(s"injected: run threw for the $request of sequence number $sequenceNr")

  /** A failure of the PutItem of the row `sequenceNr`, returned as a failed `Source`, that did not reach the table. */
  final class PutNotApplied(val sequenceNr: Long)
      extends RuntimeException(s"injected: the PutItem of sequence number $sequenceNr was not applied")
}

/** Review of #1055: a `DdbClientAdapter` can throw from `run` before it returns a `Source`, as an SDK v2 client can
  * before it returns its future. The write treats such a throw as the failure of that one request, as it treats a
  * failed `Source`: a PutItem that throws is the `Failed` outcome of its row, a GetItem of the classification that
  * throws is a key that could not be read, and a DeleteItem of the undo that throws is an undo failure suppressed in
  * the failure of the write. Either way the write collects the outcome of every row before it decides, and undoes every
  * row it put. Each case runs with the backoff disabled and enabled; the adapter throws on every attempt.
  */
final class SynchronousAdapterFailureSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {

  import JournalTestSupport.{ disabledBackoff, row, schema, sortKeyResolver }
  import SynchronousAdapterFailureSpec._

  private implicit val system: ActorSystem = ActorSystem("synchronous-adapter-failure-spec")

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

  private val backoffs: Seq[(String, BackoffConfig)] = Seq(
    "disabled" -> disabledBackoff,
    "enabled"  -> disabledBackoff.copy(enabled = true, minBackoff = 1.millis, maxBackoff = 2.millis, maxRestarts = 2)
  )

  /** Throws from `run` for the requests that `throwOn` names, and records every request it received. */
  private final class ThrowingAdapter(
      delegate: InMemoryDdbAdapter,
      throwOn: Operation => Option[Throwable],
      failOn: Operation => Option[Throwable] = _ => None
  ) extends DdbClientAdapter {
    private val received = new ConcurrentLinkedQueue[Operation]()

    def operations: Vector[Operation] = received.toArray(Array.empty[Operation]).toVector

    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = {
      received.add(operation)
      throwOn(operation).foreach(failure => throw failure)
      failOn(operation) match {
        case Some(failure) => Source.failed(failure)
        case None          => delegate.run(operation)
      }
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = ()
  }

  private def newTable(): InMemoryDdbAdapter =
    new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))

  private def storeOver(adapter: DdbClientAdapter, backoff: BackoffConfig): JournalRowStore =
    storeOver(adapter, readBackoff = backoff, writeBackoff = backoff)

  private def storeOver(
      adapter: DdbClientAdapter,
      readBackoff: BackoffConfig,
      writeBackoff: BackoffConfig
  ): JournalRowStore =
    new JournalRowStore(
      schema = schema,
      partitionKeyResolver = sharedPartitionKey,
      sortKeyResolver = sortKeyResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = readBackoff,
      writeBackoffConfig = writeBackoff,
      headConfig = None
    )

  private def keyOf(sequenceNr: Long): RowKey =
    storeOver(newTable(), disabledBackoff).keyCodec
      .keyOf(idA, SequenceNumber(sequenceNr), sharedPartitionKey, sortKeyResolver)
      .toOption
      .get

  private def sequenceNrOf(item: AttributeMap): Option[Long] =
    item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong }

  private def sequenceNrOfKey(key: RowKey): Long = (1L to 3L).find(seq => keyOf(seq) == key).get

  private def stored(table: InMemoryDdbAdapter, sequenceNr: Long): Option[AttributeMap] =
    Await.result(
      table.run(Operation.Get(schema.table, keyOf(sequenceNr), consistentRead = true)).runWith(Sink.head),
      10.seconds
    ) match {
      case OperationResult.Item(item) => item
      case other                      => fail(s"unexpected result of a read: $other")
    }

  private def idAt(table: InMemoryDdbAdapter, sequenceNr: Long): Option[String] =
    stored(table, sequenceNr).flatMap(_.get(schema.persistenceId)).collect { case DdbValue.Str(id) => id }

  private def failureOf(store: JournalRowStore, sequenceNrs: Seq[Long]): Throwable =
    Await.result(
      store.write(sequenceNrs.map(seq => row(idA, seq, s"a$seq"))).runWith(Sink.ignore).failed,
      10.seconds
    )

  private def putSequenceNrs(adapter: ThrowingAdapter): Set[Long] =
    adapter.operations.collect { case put: Operation.Put => put.item }.flatMap(sequenceNrOf).toSet

  private def deletedSequenceNrs(adapter: ThrowingAdapter): Set[Long] =
    adapter.operations.collect { case delete: Operation.Delete => sequenceNrOfKey(delete.key) }.toSet

  for ((backoffName, backoff) <- backoffs) {
    s"with the backoff $backoffName" - {

      "a PutItem that throws from run is the failure of its row, and the rows the write put are undone" in {
        val table = newTable()
        val adapter = new ThrowingAdapter(
          table,
          throwOn = {
            case put: Operation.Put if sequenceNrOf(put.item).contains(2L) => Some(new ThrownByAdapter("PutItem", 2L))
            case _                                                         => None
          }
        )

        val failure = failureOf(storeOver(adapter, backoff), Seq(1L, 2L, 3L))

        failure match {
          case thrown: ThrownByAdapter => (thrown.request, thrown.sequenceNr) shouldBe (("PutItem", 2L))
          case other                   => fail(s"expected the throw of the PutItem of 2, got $other")
        }
        withClue("the write sent the PutItem of every row: ")(putSequenceNrs(adapter) shouldBe Set(1L, 2L, 3L))
        withClue("the write undid the rows it put: ")(deletedSequenceNrs(adapter) should contain allOf (1L, 3L))
        Seq(1L, 2L, 3L).foreach(seq => withClue(s"the key of $seq: ")(stored(table, seq) shouldBe None))
      }

      "a GetItem of a refused row that throws from run is a key that could not be read, and the write is undone" in {
        val table = newTable()
        Await.result(
          storeOver(table, disabledBackoff).write(Seq(row(idB, 2L, "b2"))).runWith(Sink.ignore),
          10.seconds
        )
        val adapter = new ThrowingAdapter(
          table,
          throwOn = {
            case get: Operation.Get if get.key == keyOf(2L) => Some(new ThrownByAdapter("GetItem", 2L))
            case _                                          => None
          }
        )

        val failure = failureOf(storeOver(adapter, backoff), Seq(1L, 2L, 3L))

        failure match {
          case conflict: JournalRowStoreException.KeyConflict =>
            conflict.sequenceNr shouldBe 2L
            conflict.conflictingPersistenceId shouldBe None
            withClue("the throw of the GetItem is suppressed in the failure: ") {
              failure.getSuppressed.toSeq.exists {
                case thrown: ThrownByAdapter => thrown.request == "GetItem" && thrown.sequenceNr == 2L
                case _                       => false
              } shouldBe true
            }
          case other => fail(s"expected the KeyConflict of 2, got $other")
        }
        withClue("the write undid the rows it put: ")(deletedSequenceNrs(adapter) should contain allOf (1L, 3L))
        stored(table, 1L) shouldBe None
        stored(table, 3L) shouldBe None
        withClue("the row of the other id is kept: ")(idAt(table, 2L) shouldBe Some(idB.asString))
      }

      "a DeleteItem of the undo that throws from run is suppressed, and the other rows are still undone" in {
        val table = newTable()
        val adapter = new ThrowingAdapter(
          table,
          throwOn = {
            case delete: Operation.Delete if delete.key == keyOf(1L) => Some(new ThrownByAdapter("DeleteItem", 1L))
            case _                                                   => None
          },
          failOn = {
            case put: Operation.Put if sequenceNrOf(put.item).contains(3L) => Some(new PutNotApplied(3L))
            case _                                                         => None
          }
        )

        val failure = failureOf(storeOver(adapter, backoff), Seq(1L, 2L, 3L))

        failure.getCause match {
          case notApplied: PutNotApplied =>
            notApplied.sequenceNr shouldBe 3L
            notApplied.getSuppressed shouldBe empty
            withClue("the throw of the DeleteItem is suppressed in the failure of the write: ") {
              failure.getSuppressed.toSeq.exists {
                case thrown: ThrownByAdapter => thrown.request == "DeleteItem" && thrown.sequenceNr == 1L
                case _                       => false
              } shouldBe true
            }
          case other => fail(s"expected the failure of the PutItem of 3 as cause, got $other")
        }
        withClue("the undo sent a DeleteItem for every row it may have put: ") {
          deletedSequenceNrs(adapter) shouldBe Set(1L, 2L, 3L)
        }
        withClue("the row whose DeleteItem did not throw is undone: ")(stored(table, 2L) shouldBe None)
      }
    }
  }

  /** The GetItem that classifies a refused row is a read, so `read-backoff` decides whether it is sent again, whatever
    * `write-backoff` is. The adapter throws from `run` on every attempt; with `read-backoff` enabled the read is sent
    * `1 + max-restarts` times and then counts as a key that could not be read, and with it disabled it is sent once.
    */
  for {
    (readName, readBackoff) <- backoffs
    (writeName, writeBackoff) <- backoffs
  } {
    s"with the read backoff $readName and the write backoff $writeName" - {

      "a GetItem of a refused row that throws from run is sent as the read backoff allows, and the write is undone" in {
        val table = newTable()
        Await.result(
          storeOver(table, disabledBackoff).write(Seq(row(idB, 2L, "b2"))).runWith(Sink.ignore),
          10.seconds
        )
        val adapter = new ThrowingAdapter(
          table,
          throwOn = {
            case get: Operation.Get if get.key == keyOf(2L) => Some(new ThrownByAdapter("GetItem", 2L))
            case _                                          => None
          }
        )

        val failure = failureOf(storeOver(adapter, readBackoff, writeBackoff), Seq(1L, 2L, 3L))

        failure match {
          case conflict: JournalRowStoreException.KeyConflict =>
            conflict.sequenceNr shouldBe 2L
            conflict.conflictingPersistenceId shouldBe None
          case other => fail(s"expected the KeyConflict of 2, got $other")
        }
        withClue("the throw of the GetItem is the only suppressed failure: ") {
          failure.getSuppressed.toSeq.map {
            case thrown: ThrownByAdapter => thrown.request -> thrown.sequenceNr
            case other                   => fail(s"unexpected suppressed failure $other")
          } shouldBe Seq("GetItem" -> 2L)
        }
        val reads = adapter.operations.count {
          case get: Operation.Get => get.key == keyOf(2L)
          case _                  => false
        }
        withClue("the GetItems of the refused key, as many as the read backoff allows: ") {
          reads shouldBe (if (readBackoff.enabled) 1 + readBackoff.maxRestarts else 1)
        }
        withClue("the write undid the rows it put: ")(deletedSequenceNrs(adapter) should contain allOf (1L, 3L))
        stored(table, 1L) shouldBe None
        stored(table, 3L) shouldBe None
        withClue("the row of the other id is kept: ")(idAt(table, 2L) shouldBe Some(idB.asString))
      }
    }
  }
}
