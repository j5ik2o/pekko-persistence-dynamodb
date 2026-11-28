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
  OperationResult
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.JournalTestSupport
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Await
import scala.concurrent.duration._

/** Review of #1055 (CodeRabbit, the third review): a write of many rows sends at most `batchWriteLimit` PutItem
  * requests at a time, and it encodes a row only shortly before it sends the row, not every row before the first
  * request. An encoded row holds its message bytes a second time (`encode` copies the array into a `Vector`), so
  * encoding every row of a long `persistAll` up front holds the whole write twice while the rows wait for their turn.
  *
  * The store builds its codec itself and `JournalRow` is final, so the time a row is encoded is read from the row: its
  * message is a counter that the adapter sets, in the array of every row of the write, to the number of PutItem
  * requests it has received. A row carries in its PutItem the count of the requests sent before it was encoded. From
  * those counts the test knows, at each request, how many rows were encoded and not yet sent; that number stays near
  * the width of the write, whatever the number of rows.
  */
final class EncodingAheadOfPutSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {

  import JournalTestSupport.{ disabledBackoff, schema, sortKeyResolver, ShardedPartitionKeyResolver }

  private implicit val system: ActorSystem = ActorSystem("encoding-ahead-of-put-spec")

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds)
    super.afterAll()
  }

  private val partitionKeyResolver = new ShardedPartitionKeyResolver(4)
  private val persistenceId        = PersistenceId("account-1")

  private val width     = 4
  private val rowCount  = 100
  private val CountSize = java.lang.Integer.BYTES

  /** Sets the counter of every row to the number of PutItem requests received, and records each request with the
    * counter that its row carried when it was encoded.
    */
  private final class StampingAdapter(delegate: InMemoryDdbAdapter, messages: Seq[Array[Byte]])
      extends DdbClientAdapter {
    private val received = new AtomicInteger(0)
    val countsAtEncoding = new ConcurrentLinkedQueue[Integer]()

    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = {
      operation match {
        case put: Operation.Put =>
          put.item.get(schema.message) match {
            case Some(DdbValue.Bin(bytes)) =>
              countsAtEncoding.add(Integer.valueOf(ByteBuffer.wrap(bytes.toArray).getInt))
            case other => fail(s"a PutItem without the message bytes: $other")
          }
          val count = received.incrementAndGet()
          messages.synchronized {
            messages.foreach(message => ByteBuffer.wrap(message).putInt(0, count))
          }
        case _ => ()
      }
      delegate.run(operation)
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = ()
  }

  /** At each PutItem request `m` (counted from 0), the rows encoded before it and not yet sent: the rows encoded while
    * `m` or fewer requests had been received, less the `m` requests already sent.
    */
  private def encodedAhead(countsAtEncoding: Seq[Int]): Seq[Int] =
    countsAtEncoding.indices.map(m => countsAtEncoding.count(_ <= m) - m)

  s"a write of $rowCount rows with a width of $width encodes a row only shortly before it sends the row" in {
    val messages = Vector.fill(rowCount)(new Array[Byte](CountSize))
    val rows = messages.zipWithIndex.map { case (message, index) =>
      JournalRow(persistenceId, SequenceNumber(index + 1L), deleted = false, message, ordering = index + 1L)
    }
    val adapter = new StampingAdapter(
      new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey))),
      messages
    )
    val store = new JournalRowStore(
      schema = schema,
      partitionKeyResolver = partitionKeyResolver,
      sortKeyResolver = sortKeyResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = width,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = disabledBackoff,
      headConfig = None
    )

    Await.result(store.write(rows).runWith(Sink.head), 30.seconds) shouldBe rowCount.toLong

    val counts = adapter.countsAtEncoding.toArray(Array.empty[Integer]).toVector.map(_.intValue)
    counts.size shouldBe rowCount
    val ahead = encodedAhead(counts)
    // The width bounds the requests in flight, and a stage of the stream may pull a few more rows than it sends; twice
    // the width leaves room for that and still tells a write that encodes every row before its first request.
    withClue(s"the rows encoded and not yet sent, at each request: $ahead: ") {
      ahead.max should be <= 2 * width
    }
  }
}
