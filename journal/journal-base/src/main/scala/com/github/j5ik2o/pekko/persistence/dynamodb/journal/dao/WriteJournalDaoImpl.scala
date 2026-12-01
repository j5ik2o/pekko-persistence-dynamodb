/*
 * Copyright 2017 Dennis Vriend
 * Copyright 2019 Junichi Kato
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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream._
import org.apache.pekko.stream.scaladsl.{ Flow, Keep, Sink, Source, SourceQueueWithComplete }
import org.apache.pekko.{ Done, NotUsed }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal._
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.QueueOverflowStrategy
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.JournalHeadWriteRequest
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization.FlowPersistentReprSerializer
import com.github.j5ik2o.pekko.persistence.dynamodb.metrics.MetricsReporter
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.LoggingSupport

import scala.annotation.nowarn
import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.util.Try

final class WriteJournalDaoImpl(
    pluginContext: JournalPluginContext,
    protected val journalRowDriver: JournalRowWriteDriver,
    val serializer: FlowPersistentReprSerializer[JournalRow]
)(implicit
    val ec: ExecutionContext,
    system: ActorSystem
) extends JournalDaoWithUpdates
    with DaoSupport
    with LoggingSupport {

  override protected def metricsReporter: Option[MetricsReporter] = pluginContext.metricsReporter

  import pluginContext._

  implicit val mat: Materializer = SystemMaterializer(system).materializer

  private val queueBufferSize: Int  = if (pluginConfig.queueEnable) pluginConfig.queueBufferSize else 0
  private val queueParallelism: Int = if (pluginConfig.queueEnable) pluginConfig.queueParallelism else 0
  private val writeParallelism: Int = pluginConfig.writeParallelism

  private val logLevels: Attributes = Attributes.logLevels(
    onElement = Attributes.LogLevels.Debug,
    onFailure = Attributes.LogLevels.Error,
    onFinish = Attributes.LogLevels.Debug
  )

  private val queueOverflowStrategy = pluginConfig.queueOverflowStrategy

  private trait OfferQueue[A] {
    def offer(a: A): Future[QueueOfferResult]
  }

  private final class SourceQueueOfferQueue[A](queue: SourceQueueWithComplete[A]) extends OfferQueue[A] {
    override def offer(a: A): Future[QueueOfferResult] = queue.offer(a)
  }

  /** A `BoundedSourceQueue` refuses an offer by returning a result, but its `offer` can also throw, so the wrapper
    * turns both into the `Future` that the rest of the DAO handles.
    */
  private final class BoundedSourceQueueOfferQueue[A](queue: BoundedSourceQueue[A]) extends OfferQueue[A] {
    override def offer(a: A): Future[QueueOfferResult] = Future.fromTry(Try(queue.offer(a)))
  }

  private def createQueue[A](process: A => Future[Done]): (OfferQueue[A], UniqueKillSwitch) = {
    def runQueue[M](source: Source[A, M]): (M, UniqueKillSwitch) =
      source
        .viaMat(KillSwitches.single)(Keep.both)
        .mapAsync(writeParallelism)(process)
        .toMat(Sink.ignore)(Keep.left)
        .withAttributes(logLevels)
        .run()

    queueOverflowStrategy match {
      // Pekko 2.0 has no overflow strategy for `dropnew`, so `Source.queue(n)` carries its meaning: the new element is
      // dropped when the buffer is full. A `BoundedSourceQueue` cannot hold 0 elements, so a configured 0 reads as 1.
      case QueueOverflowStrategy.DropNew =>
        val (queue, killSwitch) = runQueue(Source.queue[A](if (queueBufferSize == 0) 1 else queueBufferSize))
        (new BoundedSourceQueueOfferQueue(queue), killSwitch)
      case other =>
        @nowarn("cat=deprecation")
        val (queue, killSwitch) = runQueue(Source.queue[A](queueBufferSize, other.toPekko.get))
        (new SourceQueueOfferQueue(queue), killSwitch)
    }
  }

  /** A put request of the journal rows. `withHead` is false when the rows are rewritten by a soft delete. */
  private final case class PutJournalRowsRequest(promise: Promise[Long], rows: Seq[JournalRow], withHead: Boolean)

  private def internalPutStream(request: PutJournalRowsRequest): Future[Done] = {
    val promise = request.promise
    val rows    = request.rows
    val s =
      if (request.withHead)
        JournalHeadWriteRequest
          .of(rows, pluginConfig.headConfig, pluginConfig.columnsDefConfig, partitionKeyResolver, sortKeyResolver)
          .fold(
            ex => Source.failed[Long](ex),
            journalHeadRequest => Source.single(journalHeadRequest).via(journalRowDriver.putJournalRowsWithHeadFlow)
          )
      else if (rows.size == 1)
        Source
          .single(rows.head).batch(pluginConfig.clientConfig.batchWriteItemLimit, Vector(_))(_ :+ _).flatMapConcat {
            request =>
              if (request.size == 1)
                Source.single(request.head).via(journalRowDriver.singlePutJournalRowFlow)
              else
                Source
                  .single(request)
                  .via(journalRowDriver.multiPutJournalRowsFlow)
          }
      else
        // All rows of one write go to the driver at once, however many there are. The store writes them with one
        // conditional request per row and, when one of them hits the key of another persistence id, deletes the
        // others again; that cleanup must see the whole write, or a prefix of a failed persistAll would remain.
        Source
          .single(rows)
          .via(journalRowDriver.multiPutJournalRowsFlow)
    s.map(result => promise.success(result))
      .recover { case t => promise.failure(t) }
      .runWith(Sink.ignore)
  }

  private def putQueue: (OfferQueue[PutJournalRowsRequest], UniqueKillSwitch) =
    createQueue[PutJournalRowsRequest] { request =>
      internalPutStream(request)
    }

  private val putQueues: Seq[(OfferQueue[PutJournalRowsRequest], UniqueKillSwitch)] =
    for (_ <- 1 to queueParallelism)
      yield putQueue

  private def queueIdFrom(persistenceId: PersistenceId): Int = Math.abs(persistenceId.asString.##) % queueParallelism

  private def selectPutQueue(persistenceId: PersistenceId): OfferQueue[PutJournalRowsRequest] =
    putQueues(queueIdFrom(persistenceId))._1

  private def internalDeleteStream(promise: Promise[Long], rows: Seq[PersistenceIdWithSeqNr]) = {
    val s =
      if (rows.size == 1)
        Source
          .single(rows.head).batch(pluginConfig.clientConfig.batchWriteItemLimit, Vector(_))(_ :+ _).flatMapConcat {
            request =>
              if (request.size == 1)
                Source.single(request.head).via(journalRowDriver.singleDeleteJournalRowFlow)
              else
                Source.single(request).via(journalRowDriver.multiDeleteJournalRowsFlow)
          }
      else if (rows.size > pluginConfig.clientConfig.batchWriteItemLimit)
        Source(rows.toVector)
          .grouped(pluginConfig.clientConfig.batchWriteItemLimit)
          .via(journalRowDriver.multiDeleteJournalRowsFlow)
          .fold(0L)(_ + _)
      else
        Source
          .single(rows)
          .via(journalRowDriver.multiDeleteJournalRowsFlow)
    s.map(result => promise.success(result))
      .recover { case t => promise.failure(t) }
      .runWith(Sink.ignore)
  }

  /** One request of the delete queues. Both kinds go into the same queues, with the same buffer size, overflow strategy
    * and failure types (design 5.8 of PPD 2.0.0, M8: a hard delete with the tombstone capability goes into the same
    * delete queue as the current hard delete, as one request); only the function that runs a request differs.
    */
  private sealed trait DeleteRequest {
    def promise: Promise[Long]
  }

  private final case class LegacyDeleteRequest(promise: Promise[Long], rows: Seq[PersistenceIdWithSeqNr])
      extends DeleteRequest

  private final case class HardDeleteRequest(
      promise: Promise[Long],
      persistenceId: PersistenceId,
      rows: Seq[KeyedJournalRow],
      highestRows: Seq[KeyedJournalRow],
      capability: HardDeleteTombstone
  ) extends DeleteRequest

  private def deleteQueue: (OfferQueue[DeleteRequest], UniqueKillSwitch) =
    createQueue[DeleteRequest] {
      case LegacyDeleteRequest(promise, rows) => internalDeleteStream(promise, rows)
      case request: HardDeleteRequest         => internalHardDeleteStream(request)
    }

  private val deleteQueues: Seq[(OfferQueue[DeleteRequest], UniqueKillSwitch)] =
    for (_ <- 1 to queueParallelism) yield deleteQueue

  override def dispose(): Unit = {
    putQueues.foreach { case (_, sw) => sw.shutdown() }
    deleteQueues.foreach { case (_, sw) => sw.shutdown() }
  }

  private def selectDeleteQueue(persistenceId: PersistenceId): OfferQueue[DeleteRequest] =
    deleteQueues(queueIdFrom(persistenceId))._1

  override def updateMessage(journalRow: JournalRow): Source[Unit, NotUsed] = {
    journalRowDriver.updateMessage(journalRow)
  }

  override def deleteMessages(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber
  ): Source[Long, NotUsed] = {
    if (!pluginConfig.softDeleted) {
      hardDeleteCapability match {
        case Some(capability) =>
          // The rows to delete are read through the driver that the factory made, before any wrapper, in one
          // paginated traversal of the index, together with the base table keys that the index returned for
          // them (design 5.8 of PPD 2.0.0, stage 4b-1; the lower-delete decision of PR #1077).
          return capability
            .getJournalRowsWithKeys(persistenceId, toSequenceNr)
            .flatMapConcat { observed =>
              // A body-carrying soft-deleted row is not part of a hard delete and does not make its number
              // observed; an empty tombstone that an earlier hard delete left is a candidate, so that the
              // delete converges on the one tombstone of the highest sequence number (design 5.8 of PPD 2.0.0,
              // M11).
              val rows = observed.filter(keyed => !keyed.deleted || !keyed.carriesBody)
              if (rows.isEmpty)
                Source.single(0L)
              else {
                // The key set of the chosen highest number is collected from the whole traversal, before
                // the filter above: a body-carrying soft row of that number can hold the surviving copy of
                // the event, so its key joins the keys that the strong read and the confirmation plan work
                // on, while its number stays ineligible on its own (the indexed-soft decision of PR #1077).
                val highest     = rows.map(_.sequenceNumber.value).max
                val highestRows = observed.filter(_.sequenceNumber.value == highest)
                hardDeleteBy(capability, persistenceId, rows, highestRows)
              }
            }.withAttributes(logLevels)
        case None =>
      }
    }
    val journalRows = journalRowDriver.getJournalRows(persistenceId, toSequenceNr, deleted = false)
    if (pluginConfig.softDeleted) {
      journalRows
        .flatMapConcat { rows =>
          // A soft delete rewrites existing journal rows. It must not go through the JournalHead path: the journal
          // condition (the row must not exist yet) would fail, and the head must not move on a delete.
          putJournalRows(rows.map(_.withDeleted), withHead = false)
        }.withAttributes(logLevels)
    } else {
      // A driver may answer the read with a source that completes without any element (Source.empty) instead of
      // one empty sequence. The hard delete of an empty range still counts 0 and succeeds, without calling a
      // delete flow (design 5.8 of PPD 2.0.0, L1).
      journalRows
        .flatMapConcat(rows => deleteBy(persistenceId, rows.map(_.sequenceNumber)))
        .orElse(Source.single(0L))
        .withAttributes(logLevels)
    }
  }

  private def hardDeleteCapability: Option[HardDeleteTombstone] =
    HardDeleteExecution.capability(
      pluginConfig.journalRowDriverWrapperClassName.isDefined,
      pluginContext.journalRowWriteDriver,
      journalRowDriver
    )

  /** Runs one hard delete request as its own stream, so a stopped queue stream does not stop a request that is already
    * running. The request first keeps the tombstone at the highest sequence number through the capability, and only
    * then deletes the rows below it, number by number in ascending sequence order, each under every known key (design
    * 5.8 of PPD 2.0.0, M11 and M13; the lower-delete decision of PR #1077).
    */
  private def internalHardDeleteStream(request: HardDeleteRequest): Future[Done] = {
    // The request is materialized once, as its own stream (design 5.8 of PPD 2.0.0, M8 and L21).
    HardDeleteExecution
      .stream(
        request.capability,
        request.persistenceId,
        request.rows,
        request.highestRows,
        pluginConfig.clientConfig.clientVersion.toString
      )
      .map(result => request.promise.success(result))
      .recover { case t => request.promise.failure(t) }
      .runWith(Sink.ignore)
  }

  private def hardDeleteBy(
      capability: HardDeleteTombstone,
      persistenceId: PersistenceId,
      rows: Seq[KeyedJournalRow],
      highestRows: Seq[KeyedJournalRow]
  ): Source[Long, NotUsed] = {
    if (rows.isEmpty) {
      Source.single(0L)
    } else if (pluginConfig.queueEnable) {
      Source
        .single((rows, highestRows))
        .via(
          Flow[(Seq[KeyedJournalRow], Seq[KeyedJournalRow])]
            .mapAsync(1) { case (keyedRows, keyedHighestRows) =>
              val promise = Promise[Long]()
              enqueue(
                selectDeleteQueue(persistenceId),
                HardDeleteRequest(promise, persistenceId, keyedRows, keyedHighestRows, capability),
                promise
              )
            }.withAttributes(logLevels)
        )
    } else {
      Source
        .single((rows, highestRows))
        .via(
          Flow[(Seq[KeyedJournalRow], Seq[KeyedJournalRow])]
            .mapAsync(writeParallelism) { case (keyedRows, keyedHighestRows) =>
              val promise = Promise[Long]()
              internalHardDeleteStream(
                HardDeleteRequest(promise, persistenceId, keyedRows, keyedHighestRows, capability)
              ).flatMap(_ => promise.future)
            }
        )
    }
  }

  override def putMessages(messages: Seq[JournalRow]): Source[Long, NotUsed] =
    putJournalRows(messages, withHead = pluginConfig.headConfig.enabled)

  private def putJournalRows(messages: Seq[JournalRow], withHead: Boolean): Source[Long, NotUsed] = {
    if (messages.isEmpty)
      Source.single(0L)
    else {
      if (pluginConfig.queueEnable)
        Source.single((messages, withHead)).via(requestPutJournalRows)
      else
        Source
          .single((messages, withHead)).via(requestPutJournalRowsPassThrough)
    }
  }

  override def highestSequenceNr(
      persistenceId: PersistenceId,
      fromSequenceNr: SequenceNumber
  ): Source[Option[Long], NotUsed] = {
    journalRowDriver.highestSequenceNr(persistenceId, Some(fromSequenceNr))
  }

  private def requestPutJournalRowsPassThrough: Flow[(Seq[JournalRow], Boolean), Long, NotUsed] = {
    Flow[(Seq[JournalRow], Boolean)]
      .mapAsync(writeParallelism) { case (messages, withHead) =>
        val promise = Promise[Long]()
        internalPutStream(PutJournalRowsRequest(promise, messages, withHead)).flatMap(_ => promise.future)
      }
  }

  /** Offers one write to a queue and waits for the driver to finish it.
    *
    * A queue whose stream has been detached refuses offers with `StreamDetachedException`, and the fail overflow
    * strategy refuses the overflowing offer with `Failure(BufferOverflowException)`. The backpressure strategy holds an
    * offer back while the buffer is full and fails the `Future` of any offer beyond its concurrent limit with
    * `IllegalStateException`. A `BoundedSourceQueue` reports a stop as `Failure(StageWasCompleted)`. Each carries the
    * reason a write was refused, so the typed failures keep it as their cause.
    */
  private def enqueue[A](queue: OfferQueue[A], request: A, promise: Promise[Long]): Future[Long] =
    queue
      .offer(request)
      .recoverWith {
        case t: StreamDetachedException => Future.failed(new JournalWriteQueueClosedException(t))
        case t: IllegalStateException   => Future.failed(new JournalWriteQueueBusyException(t))
      }
      .flatMap {
        case QueueOfferResult.Enqueued => promise.future
        case QueueOfferResult.Failure(t: BufferOverflowException) =>
          Future.failed(new JournalWriteQueueFullException(queueBufferSize, t))
        case QueueOfferResult.Failure(t) =>
          Future.failed(new JournalWriteQueueClosedException(t))
        case QueueOfferResult.Dropped =>
          // Only `dropnew` drops the offer, and only a configured size of 0 needs the 2.0.0 wording that says 2.0.0
          // reads it as 1 (design of 2.0.0, section 4.4). Every other strategy keeps the base message.
          val failure =
            if (queueOverflowStrategy == QueueOverflowStrategy.DropNew && queueBufferSize == 0)
              JournalWriteQueueFullException.forDropNewZeroBuffer()
            else new JournalWriteQueueFullException(queueBufferSize)
          Future.failed(failure)
        case QueueOfferResult.QueueClosed => Future.failed(new JournalWriteQueueClosedException)
      }

  private def requestPutJournalRows: Flow[(Seq[JournalRow], Boolean), Long, NotUsed] =
    Flow[(Seq[JournalRow], Boolean)]
      .mapAsync(1) { case (messages, withHead) =>
        val promise = Promise[Long]()
        enqueue(
          selectPutQueue(messages.head.persistenceId),
          PutJournalRowsRequest(promise, messages, withHead),
          promise
        )
      }.withAttributes(logLevels)

  private def deleteBy(persistenceId: PersistenceId, sequenceNrs: Seq[SequenceNumber]): Source[Long, NotUsed] = {
    if (sequenceNrs.isEmpty)
      // A hard delete of a range that holds no live row succeeds (design 5.8, L1 of PPD 2.0.0): the rows of the
      // range can all have been soft deleted before, and `Source.empty` made the caller fail on the empty stream.
      Source.single(0L)
    else {
      if (pluginConfig.queueEnable)
        Source
          .single(sequenceNrs.map(snr => PersistenceIdWithSeqNr(persistenceId, snr))).via(requestDeleteJournalRows)
      else
        Source
          .single(sequenceNrs.map(snr => PersistenceIdWithSeqNr(persistenceId, snr))).via(
            requestDeleteJournalRowsPassThrough
          )
    }
  }

  private def requestDeleteJournalRowsPassThrough: Flow[Seq[PersistenceIdWithSeqNr], Long, NotUsed] = {
    Flow[Seq[PersistenceIdWithSeqNr]]
      .mapAsync(writeParallelism) { messages =>
        val promise = Promise[Long]()
        internalDeleteStream(promise, messages).flatMap(_ => promise.future)
      }
  }

  private def requestDeleteJournalRows: Flow[Seq[PersistenceIdWithSeqNr], Long, NotUsed] =
    Flow[Seq[PersistenceIdWithSeqNr]]
      .mapAsync(writeParallelism) { messages =>
        val promise = Promise[Long]()
        enqueue(selectDeleteQueue(messages.head.persistenceId), LegacyDeleteRequest(promise, messages), promise)
      }.withAttributes(logLevels)

}
