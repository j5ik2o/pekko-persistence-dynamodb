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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Sink
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.RowKey
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }

import scala.concurrent.{ ExecutionContext, Future }

private[dao] final class DeleteDiscoveryBudget(
    limits: DeleteDiscovery.Limits,
    persistenceId: PersistenceId,
    toSequenceNr: Long,
    observedSeqNrs: Set[Long]
) {
  private var strongReads: Int                       = 0
  private var unknownRetries: Int                    = 0
  private var batchAttempts: Long                    = 0L
  private var visibleRangeAttempts: Long             = 0L
  private var batchPhysicalReads: Long               = 0L
  private var batchRetries: Long                     = 0L
  private var batchProcessedKeys: Set[RowKey]        = Set.empty
  private var visibleRangeProcessedKeys: Set[RowKey] = Set.empty

  private val maxBatchAttempts        = 4L * limits.maxStrongReads.toLong
  private val maxBatchKeys            = 4L * limits.maxStrongReads.toLong
  private val maxVisibleRangeAttempts = observedSeqNrs.size.toLong
  private val maxVisibleRangeKeys     = 2L * observedSeqNrs.size.toLong
  private val maxBatchPhysicalReads   = limits.maxStrongReads.toLong * (limits.maxUnknownRetries.toLong + 1L)
  private val maxBatchRetries         = limits.maxStrongReads.toLong * limits.maxUnknownRetries.toLong

  private def batchFailure(detail: String): IllegalStateException =
    new IllegalStateException(
      s"deleteMessages($persistenceId, $toSequenceNr): $detail " +
      s"(batchAttempts=$batchAttempts, visibleRangeAttempts=$visibleRangeAttempts, " +
      s"batchKeys=${batchProcessedKeys.size}, visibleRangeKeys=${visibleRangeProcessedKeys.size}, " +
      s"batchPhysicalReads=$batchPhysicalReads, batchRetries=$batchRetries)"
    )

  def readBatchStrongly(
      strongReader: DeleteStrongRowBatchReads,
      seqNrs: Vector[Long],
      observedConfirmation: Boolean
  )(implicit ec: ExecutionContext, mat: Materializer): Future[Vector[(JournalRow, RowKey)]] = {
    def attempt(
        pending: Vector[Long],
        retriesBySeq: Map[Long, Int],
        acc: Vector[(JournalRow, RowKey)],
        isRetry: Boolean
    ): Future[Vector[(JournalRow, RowKey)]] = {
      val visibleFirstAttempt = observedConfirmation && !isRetry
      if (pending.isEmpty) Future.successful(acc)
      else if (visibleFirstAttempt && visibleRangeAttempts + pending.size.toLong > maxVisibleRangeAttempts) {
        Future.failed(batchFailure(s"exceeded visible-range attempt budget of $maxVisibleRangeAttempts"))
      } else if (!visibleFirstAttempt && batchAttempts + pending.size.toLong > maxBatchAttempts) {
        Future.failed(batchFailure(s"exceeded batch sequence-attempt budget of $maxBatchAttempts"))
      } else if (batchPhysicalReads >= maxBatchPhysicalReads) {
        Future.failed(batchFailure(s"exceeded batch physical-read budget of $maxBatchPhysicalReads"))
      } else {
        if (visibleFirstAttempt) visibleRangeAttempts += pending.size.toLong
        else batchAttempts += pending.size.toLong
        batchPhysicalReads += 1L
        strongReader
          .readRowsForDeleteStrongly(persistenceId, pending.map(SequenceNumber.apply))
          .runWith(Sink.head)
          .flatMap { batch =>
            if (batch.results.map(_._1) != pending) {
              Future.failed(batchFailure("batch read returned a missing, duplicate, or reordered sequence result"))
            } else {
              val nextKeys =
                if (observedConfirmation) visibleRangeProcessedKeys ++ batch.processedKeys
                else batchProcessedKeys ++ batch.processedKeys
              val maxKeys = if (observedConfirmation) maxVisibleRangeKeys else maxBatchKeys
              if (nextKeys.size.toLong > maxKeys) {
                val category = if (observedConfirmation) "visible-range" else "batch"
                Future.failed(batchFailure(s"exceeded $category physical-key budget of $maxKeys"))
              } else {
                if (observedConfirmation) visibleRangeProcessedKeys = nextKeys
                else batchProcessedKeys = nextKeys
                val bySeq = batch.results.toMap
                val nextAcc = acc ++ pending.flatMap { seq =>
                  bySeq(seq) match {
                    case DeleteStrongRowResult.Present(rows) => rows
                    case _                                   => Vector.empty
                  }
                }
                val unknownSeqs = pending.filter(seq => bySeq(seq).isInstanceOf[DeleteStrongRowResult.Unknown])
                if (unknownSeqs.isEmpty) {
                  Future.successful(nextAcc)
                } else {
                  unknownSeqs.find(seq => retriesBySeq.getOrElse(seq, 0) >= limits.maxUnknownRetries) match {
                    case Some(seq) =>
                      val ex = batchFailure(
                        s"batch read for sequence number $seq remained Unknown after ${limits.maxUnknownRetries} retries"
                      )
                      bySeq(seq) match {
                        case DeleteStrongRowResult.Unknown(cause) => cause.foreach(ex.initCause)
                        case _                                    => ()
                      }
                      Future.failed(ex)
                    case None if batchRetries + unknownSeqs.size.toLong > maxBatchRetries =>
                      Future.failed(batchFailure(s"exceeded batch retry budget of $maxBatchRetries"))
                    case None =>
                      batchRetries += unknownSeqs.size.toLong
                      val nextRetries = unknownSeqs.foldLeft(retriesBySeq) { case (retries, seq) =>
                        retries.updated(seq, retries.getOrElse(seq, 0) + 1)
                      }
                      attempt(unknownSeqs, nextRetries, nextAcc, isRetry = true)
                  }
                }
              }
            }
          }
      }
    }
    attempt(seqNrs, Map.empty, Vector.empty, isRetry = false)
  }

  def readStrongly(
      strongReader: DeleteStrongRowReads,
      seqNr: Long
  )(implicit ec: ExecutionContext, mat: Materializer): Future[Vector[(JournalRow, RowKey)]] = {
    def attempt(isRetry: Boolean): Future[Vector[(JournalRow, RowKey)]] = {
      if (strongReads >= limits.maxStrongReads) {
        Future.failed(
          new IllegalStateException(
            s"deleteMessages($persistenceId, $toSequenceNr): exceeded strong read budget of ${limits.maxStrongReads} " +
            s"while checking sequence number $seqNr (strongReads=$strongReads, unknownRetries=$unknownRetries)"
          )
        )
      } else if (isRetry && unknownRetries >= limits.maxUnknownRetries) {
        Future.failed(
          new IllegalStateException(
            s"deleteMessages($persistenceId, $toSequenceNr): exceeded Unknown retry limit of ${limits.maxUnknownRetries} " +
            s"while checking sequence number $seqNr (strongReads=$strongReads, unknownRetries=$unknownRetries)"
          )
        )
      } else {
        strongReads += 1
        if (isRetry) unknownRetries += 1
        strongReader
          .readRowForDeleteStrongly(persistenceId, SequenceNumber(seqNr))
          .runWith(Sink.head)
          .flatMap {
            case DeleteStrongRowResult.Present(rows) => Future.successful(rows)
            case DeleteStrongRowResult.Absent        => Future.successful(Vector.empty)
            case DeleteStrongRowResult.Unknown(cause) =>
              if (unknownRetries >= limits.maxUnknownRetries) {
                val ex = new IllegalStateException(
                  s"deleteMessages($persistenceId, $toSequenceNr): strong read for sequence number $seqNr " +
                  s"remained Unknown after $unknownRetries retry/retries (limit=${limits.maxUnknownRetries})"
                )
                cause.foreach(ex.initCause)
                Future.failed(ex)
              } else {
                attempt(isRetry = true)
              }
          }
      }
    }
    attempt(isRetry = false)
  }
}
