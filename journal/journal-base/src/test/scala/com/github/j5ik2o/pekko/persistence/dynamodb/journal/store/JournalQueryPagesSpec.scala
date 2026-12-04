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

import org.apache.pekko.{ Done, NotUsed }
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.{ KillSwitches, Materializer, SystemMaterializer }
import org.apache.pekko.stream.scaladsl.{ Keep, Sink, Source }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb._
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.JournalTestSupport._
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration._
import scala.util.Success

final class JournalQueryPagesSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {
  private implicit val system: ActorSystem = ActorSystem("journal-query-pages")
  private implicit val mat: Materializer   = SystemMaterializer(system).materializer
  private val pid                          = PersistenceId("page-lifecycle")
  private val deadline                     = 5.seconds
  private val emptyPage                    = OperationResult.Items(Vector.empty, None)

  private class QueryAdapter extends DdbClientAdapter {
    private val table = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    override def capabilities: CapabilityProfile = table.capabilities
    override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
      case q: Operation.Query => query(q)
      case other              => table.run(other)
    }
    def query(q: Operation.Query): Source[OperationResult, NotUsed]          = table.run(q)
    override def queryAll(q: Operation.Query): Source[AttributeMap, NotUsed] = table.queryAll(q)
    override def close(): Unit                                               = table.close()
  }

  private def store(adapter: QueryAdapter) = new JournalRowStore(
    schema,
    new ShardedPartitionKeyResolver(4),
    sortKeyResolver,
    adapter,
    queryBatchSize = 2,
    consistentRead = false,
    batchWriteLimit = 25,
    readBackoffConfig = disabledBackoff.copy(
      enabled = true,
      minBackoff = 10.millis,
      maxBackoff = 20.millis,
      randomFactor = 0,
      maxRestarts = 1
    ),
    writeBackoffConfig = disabledBackoff,
    headConfig = None
  )

  override protected def afterAll(): Unit =
    try {
      Await.result(system.terminate(), deadline)
      ()
    } finally super.afterAll()

  "the direct adapter receives journal GSI queries for replay and delete discovery" in {
    class RecordingAdapter extends QueryAdapter {
      var sent          = Vector.empty[Operation]
      var queryAllCalls = 0
      override def run(op: Operation): Source[OperationResult, NotUsed] = synchronized {
        sent :+= op
        super.run(op)
      }
      override def queryAll(q: Operation.Query): Source[AttributeMap, NotUsed] = {
        queryAllCalls += 1
        super.queryAll(q)
      }
    }
    val primary = new RecordingAdapter
    val direct  = new RecordingAdapter
    val journal = store(primary)
    val visible = (1L to 4L).map(n => row(pid, n, s"payload-$n", deleted = n == 3))
    Await.result(store(direct).write(visible).runWith(Sink.seq), deadline)
    val seeded = direct.sent.size
    journal.queryAdapter = Some(direct)
    Await.result(journal.write(Seq(row(pid, 5, "primary"))).runWith(Sink.seq), deadline)
    Await.result(journal.readRowStrongly(pid, SequenceNumber(5)).runWith(Sink.head), deadline) shouldBe
    com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.StrongRowState.Live
    Await.result(journal.highestSequenceNr(pid, None, None).runWith(Sink.head), deadline) shouldBe Some(4L)
    Await
      .result(journal.read(pid, None, SequenceNumber(9), None, Some(false)).runWith(Sink.seq), deadline)
      .map(_.sequenceNumber.value) shouldBe Seq(1L, 2L, 4L)
    Await.result(journal.highestSequenceNrUpTo(pid, SequenceNumber(3)).runWith(Sink.head), deadline) shouldBe Some(3L)
    Await.result(
      journal
        .getDeletedSequenceNumbersInRange(pid, SequenceNumber(1), SequenceNumber(4))
        .runWith(Sink.head),
      deadline
    ) shouldBe Set(3L)
    Await
      .result(journal.readAllRowsWithKeys(pid, SequenceNumber(4)).runWith(Sink.seq), deadline)
      .flatten.map(_.sequenceNumber.value) shouldBe Seq(1L, 2L, 3L, 4L)
    primary.sent.exists(_.isInstanceOf[Operation.Query]) shouldBe false
    primary.sent.exists(_.isInstanceOf[Operation.Put]) shouldBe true
    primary.sent.exists(_.isInstanceOf[Operation.Get]) shouldBe true
    val directQueries = direct.sent.drop(seeded).collect { case q: Operation.Query => q }
    direct.sent.drop(seeded) shouldBe directQueries
    directQueries.forall(_.index.contains(schema.journalRowsIndex)) shouldBe true
    directQueries.exists(_.exclusiveStartKey.nonEmpty) shouldBe true
    (primary.queryAllCalls, direct.queryAllCalls) shouldBe ((0, 0))

    // Calling queryAll on an adapter is outside JournalRowStore. It sees only that adapter's table.
    val primaryRows = Await.result(primary.queryAll(directQueries.head).runWith(Sink.seq), deadline)
    primaryRows.map(_.get(schema.sequenceNr)) shouldBe Seq(Some(DdbValue.Num(5)))
    (primary.queryAllCalls, direct.queryAllCalls) shouldBe ((1, 0))
  }

  "read carries an empty page's cursor and range to the next request and stops at the maximum" in {
    val requests    = scala.collection.mutable.ArrayBuffer.empty[Operation.Query]
    val firstCursor = Promise[AttributeMap]()
    val adapter = new QueryAdapter {
      override def query(q: Operation.Query): Source[OperationResult, NotUsed] = {
        requests.synchronized { requests += q }
        super.query(q).map {
          case OperationResult.Items(rows, Some(cursor)) if q.exclusiveStartKey.isEmpty =>
            rows.size shouldBe 2
            firstCursor.success(cursor)
            OperationResult.Items(Vector.empty, Some(cursor))
          case result => result
        }
      }
    }
    val journal = store(adapter)
    Await.result(journal.write((1L to 8L).map(n => row(pid, n, s"payload-$n"))).runWith(Sink.seq), deadline)

    val rows = Await.result(
      journal.read(pid, Some(SequenceNumber(2)), SequenceNumber(7), Some(1L), None).runWith(Sink.seq),
      deadline
    )
    rows.map(_.sequenceNumber.value) shouldBe Vector(4L)
    val cursor = Await.result(firstCursor.future, deadline)
    val sent   = requests.synchronized(requests.toVector)
    sent should have size 2
    sent.head.rangeKey shouldBe Some(schema.sequenceNr -> SortKeyCondition.Between(DdbValue.Num(2), DdbValue.Num(7)))
    sent.head.limit shouldBe Some(2)
    sent.head.exclusiveStartKey shouldBe None
    sent.last shouldBe sent.head.copy(exclusiveStartKey = Some(cursor))
  }

  "cancelling replay cancels the in-flight query and prevents a retry after a late failure" in {
    val started  = Promise[Promise[Option[OperationResult]]]()
    val retried  = Promise[Unit]()
    val attempts = new AtomicInteger()
    val adapter = new QueryAdapter {
      override def query(q: Operation.Query): Source[OperationResult, NotUsed] =
        if (attempts.incrementAndGet() == 1)
          Source.maybe[OperationResult].mapMaterializedValue { request =>
            started.success(request)
            NotUsed
          }
        else {
          retried.success(())
          Source.single(emptyPage)
        }
    }
    val (kill, done) = store(adapter)
      .read(pid, None, SequenceNumber(10), None, None)
      .viaMat(KillSwitches.single)(Keep.right).toMat(Sink.seq)(Keep.both).run()
    val original = Await.result(started.future, deadline)
    kill.shutdown()
    Await.result(done, deadline) shouldBe empty

    // Source.maybe completes its promise with None when its downstream cancels. If the query is still
    // attached to a running retry source, failing that promise exercises the real backoff and adapter.
    try Await.ready(original.future, 2.seconds)
    catch { case _: TimeoutException => () }
    val cancelled           = original.future.value.contains(Success(None))
    val acceptedLateFailure = original.tryFailure(new IllegalStateException("read failed after cancellation"))
    if (acceptedLateFailure) Await.ready(retried.future, deadline)
    info(s"query cancelled=$cancelled, late failure accepted=$acceptedLateFailure, adapter calls=${attempts.get()}")
    (cancelled, acceptedLateFailure, attempts.get()) shouldBe ((true, false, 1))
  }

  for (recover <- Vector(true, false)) {
    s"read terminates each query attempt through one retry (second attempt succeeds=$recover)" in {
      val attempts = new AtomicInteger()
      val stopped  = Vector.fill(2)(Promise[Future[Done]]())
      val failure  = new IllegalStateException("read attempt failed")
      val adapter = new QueryAdapter {
        override def query(q: Operation.Query): Source[OperationResult, NotUsed] = {
          val index    = attempts.getAndIncrement()
          val response = if (index == 1 && recover) Source.single(emptyPage) else Source.failed(failure)
          response.watchTermination { (_, completion) =>
            stopped(index).success(completion)
            NotUsed
          }
        }
      }
      val done = store(adapter).read(pid, None, SequenceNumber(10), None, None).runWith(Sink.seq)
      if (recover) Await.result(done, deadline) shouldBe empty
      else Await.result(done.failed, deadline) should be theSameInstanceAs failure
      val lifetimes = stopped.map(p => Await.result(p.future, deadline))
      Await.result(lifetimes.head.failed, deadline) should be theSameInstanceAs failure
      if (recover) Await.result(lifetimes.last, deadline) shouldBe Done
      else Await.result(lifetimes.last.failed, deadline) should be theSameInstanceAs failure
      attempts.get() shouldBe 2
    }
  }
}
