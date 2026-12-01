/*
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

import org.apache.pekko.persistence.PersistentRepr
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import org.apache.pekko.{ actor, NotUsed }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.DaoSupport.{
  Continue,
  ContinueDelayed,
  FlowControl,
  Stop
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization.FlowPersistentReprSerializer
import com.github.j5ik2o.pekko.persistence.dynamodb.metrics.MetricsReporter
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }

import scala.concurrent.duration.{ Duration, FiniteDuration }
import scala.concurrent.{ ExecutionContext, Future }
import scala.util.{ Failure, Success, Try }

object DaoSupport {
  private sealed trait FlowControl

  /** Keep querying - used when we are sure that there is more events to fetch */
  private case object Continue extends FlowControl

  /** Keep querying with delay - used when we have consumed all events, but want to poll for future events
    */
  private case object ContinueDelayed extends FlowControl

  /** Stop querying - used when we reach the desired offset */
  private case object Stop extends FlowControl
}

trait DaoSupport {

  protected def serializer: FlowPersistentReprSerializer[JournalRow]
  protected def metricsReporter: Option[MetricsReporter]

  protected def journalRowDriver: JournalRowReadDriver

  implicit def ec: ExecutionContext
  implicit def mat: Materializer

  def getMessagesAsJournalRow(
      persistenceId: PersistenceId,
      fromSequenceNr: SequenceNumber,
      toSequenceNr: SequenceNumber,
      max: Long,
      deleted: Option[Boolean] = Some(false)
  ): Source[JournalRow, NotUsed] =
    journalRowDriver.getJournalRows(persistenceId, fromSequenceNr, toSequenceNr, max, deleted)

  def getMessagesAsPersistentRepr(
      persistenceId: PersistenceId,
      fromSequenceNr: SequenceNumber,
      toSequenceNr: SequenceNumber,
      max: Long,
      deleted: Option[Boolean] = Some(false)
  ): Source[Try[PersistentRepr], NotUsed] = {
    getMessagesAsJournalRow(persistenceId, fromSequenceNr, toSequenceNr, max, deleted)
      .via(serializer.deserializeFlowWithoutTagsAsTry)
  }

  def getMessagesAsPersistentReprWithBatch(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      batchSize: Int,
      refreshInterval: Option[(FiniteDuration, actor.Scheduler)]
  ): Source[Try[PersistentRepr], NotUsed] = {
    Source
      .unfoldAsync[(Long, FlowControl), scala.collection.immutable.Seq[Try[PersistentRepr]]](
        (Math.max(1, fromSequenceNr), Continue)
      ) { case (from, control) =>
        def retrieveNextBatch()
            : Future[Option[((Long, FlowControl), scala.collection.immutable.Seq[Try[PersistentRepr]])]] = {
          for {
            xs <- getMessagesAsPersistentRepr(
              PersistenceId(persistenceId),
              SequenceNumber(from),
              SequenceNumber(toSequenceNr),
              batchSize
            ).runWith(Sink.seq)
          } yield {
            val hasMoreEvents = xs.size == batchSize
            // Events are ordered by sequence number, therefore the last one is the largest)
            val lastSeqNrInBatch: Option[Long] = xs.lastOption match {
              case Some(Success(repr)) => Some(repr.sequenceNr)
              case Some(Failure(e))    => throw e // fail the returned Future
              case None                => None
            }
            val hasLastEvent = lastSeqNrInBatch.exists(_ >= toSequenceNr)
            val nextControl: FlowControl =
              if (hasLastEvent || from > toSequenceNr) Stop
              else if (hasMoreEvents) Continue
              else if (refreshInterval.isEmpty) Stop
              else ContinueDelayed

            val nextFrom: Long = lastSeqNrInBatch match {
              // Continue querying from the last sequence number (the events are ordered)
              case Some(lastSeqNr) => lastSeqNr + 1
              case None            => from
            }
            Some((nextFrom, nextControl), xs)
          }
        }
        control match {
          case Stop     => Future.successful(None)
          case Continue => retrieveNextBatch()
          case ContinueDelayed =>
            val (delay, scheduler) = refreshInterval.get
            org.apache.pekko.pattern.after(delay, scheduler)(retrieveNextBatch())
        }
      }
      .mapConcat(identity)
  }

  private[dynamodb] def getMessagesAsPersistentReprWithStrongReads(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      batchSize: Int,
      refreshInterval: (FiniteDuration, actor.Scheduler),
      recoveryEventTimeout: Option[FiniteDuration],
      strongRowReads: StrongRowReads,
      max: Long
  ): Source[Try[PersistentRepr], NotUsed] = {
    val tau: FiniteDuration =
      recoveryEventTimeout.filter(_ > Duration.Zero).getOrElse(FiniteDuration(30, scala.concurrent.duration.SECONDS))
    val unknownRereadCap: Int = 4 * batchSize

    final case class LoopState(
        from: Long,
        control: FlowControl,
        live: Set[Long],
        absent: Set[Long],
        unknown: Set[Long],
        unknownRereads: Int,
        stallSince: Option[Long],
        pendingScanFrom: Option[Long] = None,
        delivered: Long = 0L
    )

    sealed trait ScanDecision
    case object ScanFinish extends ScanDecision
    final case class ScanWait(failure: Option[Throwable]) extends ScanDecision

    /** A remembered live number answered `Absent`: it has vanished, and the index is asked again before the loop
      * re-reads the next remembered number. Rule 5 re-reads one live number between two index reads, so the drain of
      * vanished numbers steps through the index instead of reading them all in one go.
      */
    case object ScanRereadIndex extends ScanDecision

    Source
      .unfoldAsync[LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]]](
        LoopState(Math.max(1, fromSequenceNr), Continue, Set.empty, Set.empty, Set.empty, 0, None)
      ) { state =>
        def scan(nextFrom: Long, stallSince: Long): Future[(ScanDecision, LoopState)] = {
          var live    = state.live
          var absent  = state.absent
          var unknown = state.unknown
          var rereads = state.unknownRereads

          def currentState(): LoopState =
            state.copy(live = live, absent = absent, unknown = unknown, unknownRereads = rereads)

          def waitFailure(waited: Seq[Long]): Option[Throwable] =
            if (rereads > unknownRereadCap) {
              Some(
                new IllegalStateException(
                  s"replay-batch-size: the replay of [$persistenceId] gave up after $rereads re-reads of rows that could not be read, over the limit of $unknownRereadCap (4 x replay-batch-size), while waiting for sequence number(s) ${waited.mkString(", ")} in [$nextFrom, $toSequenceNr]; unknown re-reads: $rereads"
                )
              )
            } else if (System.nanoTime() - stallSince > tau.toNanos) {
              Some(
                new IllegalStateException(
                  s"recovery-event-timeout: the replay of [$persistenceId] waited longer than $tau for sequence number(s) ${waited.mkString(", ")} in [$nextFrom, $toSequenceNr]; unknown re-reads: $rereads"
                )
              )
            } else {
              None
            }

          def readOne(sequenceNr: Long): Future[StrongRowState] =
            strongRowReads
              .readRowStrongly(PersistenceId(persistenceId), SequenceNumber(sequenceNr))
              .runWith(Sink.head)
              .recover { case _ => StrongRowState.Unknown }

          def scanChunks(high: Long): Future[(ScanDecision, LoopState)] = {
            val chunk = scala.collection.mutable.ArrayBuffer.empty[Long]
            var cur   = high
            while (cur >= nextFrom && chunk.size < 16) {
              if (!absent.contains(cur) && !live.contains(cur)) chunk += cur
              cur -= 1
            }
            if (chunk.isEmpty) {
              Future.successful((ScanFinish, currentState()))
            } else {
              Source(chunk.toVector)
                .mapAsyncUnordered(16)(n => readOne(n).map(n -> _))
                .runWith(Sink.seq)
                .flatMap { results =>
                  val waited = scala.collection.mutable.ArrayBuffer.empty[Long]
                  results.foreach { case (n, answer) =>
                    if (unknown.contains(n)) rereads += 1
                    answer match {
                      case StrongRowState.Live =>
                        live += n
                        unknown -= n
                        waited += n
                      case StrongRowState.Absent =>
                        absent += n
                        unknown -= n
                      case StrongRowState.Unknown =>
                        unknown += n
                        waited += n
                    }
                  }
                  if (waited.nonEmpty) {
                    Future.successful((ScanWait(waitFailure(waited.toVector)), currentState()))
                  } else {
                    scanChunks(cur)
                  }
                }
            }
          }

          // Rule 5: re-read the remembered live numbers from the highest down until one answers `Live` or `Unknown`.
          // A number that answers `Absent` has vanished (an earlier delete removed it), so the loop drops it from the
          // remembered set and asks the index again before it re-reads the next remembered number (ScanRereadIndex).
          // When no remembered number is left, nothing in the remembered set can still be a lag, and the loop goes on
          // with `scanChunks` over the numbers that the index did not return.
          def readRememberedLive(): Future[(ScanDecision, LoopState)] = {
            val liveInRange = live.filter(n => n >= nextFrom && n <= toSequenceNr)
            if (liveInRange.isEmpty) {
              scanChunks(toSequenceNr)
            } else {
              val top = liveInRange.max
              readOne(top).flatMap {
                case StrongRowState.Live =>
                  Future.successful((ScanWait(waitFailure(Vector(top))), currentState()))
                case StrongRowState.Unknown =>
                  rereads += 1
                  live -= top
                  unknown += top
                  Future.successful((ScanWait(waitFailure(Vector(top))), currentState()))
                case StrongRowState.Absent =>
                  live -= top
                  absent += top
                  if (live.exists(n => n >= nextFrom && n <= toSequenceNr)) {
                    Future.successful((ScanRereadIndex, currentState()))
                  } else {
                    scanChunks(toSequenceNr)
                  }
              }
            }
          }
          readRememberedLive()
        }

        def retrieveBatch(): Future[Option[(LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]])]] = {
          val batchStartedAt = System.nanoTime()
          val pid            = PersistenceId(persistenceId)
          for {
            rows <- getMessagesAsJournalRow(
              pid,
              SequenceNumber(state.from),
              SequenceNumber(toSequenceNr),
              batchSize,
              None
            ).runWith(Sink.seq)
            batchReturnedAt = System.nanoTime()
            remaining = math.max(0L, max - state.delivered)
            reprs <- Source(
              rows.filterNot(_.deleted).take(math.min(remaining, Int.MaxValue.toLong).toInt)
            )
              .via(serializer.deserializeFlowWithoutTagsAsTry)
              .runWith(Sink.seq)
            outcome <- reprs.collectFirst { case Failure(e) => e } match {
              case Some(e) =>
                Future.failed[Option[(LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]])]](e)
              case None =>
                val lastSeqNr: Option[Long] = rows.lastOption.map(_.sequenceNumber.value)
                val advancedFrom: Long      = lastSeqNr.map(_ + 1).getOrElse(state.from)
                val deliveredNow: Long      = state.delivered + reprs.size.toLong
                if (state.from > toSequenceNr || lastSeqNr.exists(_ >= toSequenceNr)) {
                  Future.successful(
                    Some((state.copy(from = advancedFrom, control = Stop, delivered = deliveredNow), reprs)): Option[
                      (LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]])
                    ]
                  )
                } else if (deliveredNow >= max) {
                  Future.successful(
                    Some((state.copy(from = advancedFrom, control = Stop, delivered = deliveredNow), reprs)): Option[
                      (LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]])
                    ]
                  )
                } else if (rows.size == batchSize) {
                  Future.successful(
                    Some(
                      (
                        state
                          .copy(from = advancedFrom, control = Continue, stallSince = None, delivered = deliveredNow),
                        reprs
                      )
                    ): Option[
                      (LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]])
                    ]
                  )
                } else {
                  val stallSince: Long =
                    if (rows.nonEmpty) batchReturnedAt else state.stallSince.getOrElse(batchStartedAt)
                  Future.successful(
                    Some(
                      (
                        state.copy(
                          from = advancedFrom,
                          control = Continue,
                          stallSince = Some(stallSince),
                          pendingScanFrom = Some(advancedFrom),
                          delivered = deliveredNow
                        ),
                        reprs
                      )
                    ): Option[(LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]])]
                  )
                }
            }
          } yield outcome
        }

        def runPendingScan(): Future[Option[(LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]])]] = {
          val nextFrom = state.pendingScanFrom.get
          val stall    = state.stallSince.getOrElse(System.nanoTime())
          scan(nextFrom, stall).flatMap {
            case (ScanFinish, nextState) =>
              Future.successful(
                Some(
                  (
                    nextState.copy(from = nextFrom, control = Stop, pendingScanFrom = None),
                    scala.collection.immutable.Seq.empty
                  )
                ): Option[(LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]])]
              )
            case (ScanRereadIndex, nextState) =>
              // rule 5: one index read, then the next remembered number; the stall keeps running, because the index
              // shows no new row by itself here.
              Future.successful(
                Some(
                  (
                    nextState.copy(from = nextFrom, control = Continue, pendingScanFrom = None),
                    scala.collection.immutable.Seq.empty
                  )
                ): Option[(LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]])]
              )
            case (ScanWait(Some(failure)), _) =>
              Future.failed[Option[(LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]])]](failure)
            case (ScanWait(None), nextState) =>
              Future.successful(
                Some(
                  (
                    nextState.copy(
                      from = nextFrom,
                      control = ContinueDelayed,
                      stallSince = Some(stall),
                      pendingScanFrom = None
                    ),
                    scala.collection.immutable.Seq.empty
                  )
                ): Option[(LoopState, scala.collection.immutable.Seq[Try[PersistentRepr]])]
              )
          }
        }

        if (state.pendingScanFrom.isDefined) {
          runPendingScan()
        } else {
          state.control match {
            case Stop     => Future.successful(None)
            case Continue => retrieveBatch()
            case ContinueDelayed =>
              val (delay, scheduler) = refreshInterval
              org.apache.pekko.pattern.after(delay, scheduler)(retrieveBatch())
          }
        }
      }
      .mapConcat(identity)
  }
}
