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

import org.apache.pekko.NotUsed
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.RowKey
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ JournalPluginContext, JournalRow }
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }

import scala.concurrent.{ ExecutionContext, Future }

/** Phase 1 (read-only) discovery for `deleteMessages` under GSI eventual-consistency lag (#1070).
  *
  * Design: `docs/design/ppd-1070-delete-gsi-lag.md`. Formal specification: `specs/delete-gsi-lag/delete_gsi_lag.qnt`.
  *
  * Discovery completes all strongly consistent reads and fails closed on unresolved `Unknown` reads or budget
  * exhaustion before Phase 2 mutates any row in DynamoDB.
  */
private[dynamodb] object DeleteDiscovery {

  final case class Limits(
      maxStrongReads: Int,
      maxUnknownRetries: Int,
      tailExhaustiveLimit: Int,
      prefixExhaustiveLimit: Int,
      consecutiveAbsentStop: Int
  )

  object Limits {
    def default(queryBatchSize: Int): Limits =
      Limits(
        maxStrongReads = math.max(64, 4 * math.max(1, queryBatchSize)),
        maxUnknownRetries = 3,
        tailExhaustiveLimit = 64,
        prefixExhaustiveLimit = 64,
        consecutiveAbsentStop = 2
      )
  }

  /** Resolves the `DeleteStrongRowReads` capability for `WriteJournalDaoImpl`.
    *
    * Uses `daoDriver` directly when it provides `DeleteStrongRowReads` (standard drivers without a wrapper, and unit
    * test drivers). When a wrapper is configured, `WriteJournalDaoImpl` does not bypass the wrapper to the underlying
    * factory driver (matching `HardDeleteExecution.capability`).
    */
  def capability(
      wrapperConfigured: Boolean,
      @scala.annotation.unused contextDriver: JournalRowWriteDriver,
      daoDriver: JournalRowWriteDriver,
      @scala.annotation.unused softDelete: Boolean
  ): Option[DeleteStrongRowReads] =
    if (wrapperConfigured) DeleteStrongRowReads.lookup(daoDriver)
    else DeleteStrongRowReads.lookup(daoDriver)

  def resolveHardDeleteObserved(
      pluginContext: JournalPluginContext,
      journalRowDriver: JournalRowWriteDriver,
      capability: HardDeleteTombstone,
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber
  )(implicit ec: ExecutionContext, mat: Materializer): Source[Seq[KeyedJournalRow], NotUsed] = {
    val cfg = pluginContext.pluginConfig
    val strongReads = this.capability(
      cfg.journalRowDriverWrapperClassName.isDefined,
      pluginContext.journalRowWriteDriver,
      journalRowDriver,
      cfg.softDeleted
    )
    val gsiSource = capability.getJournalRowsWithKeys(persistenceId, toSequenceNr)
    strongReads match {
      case Some(reader) =>
        gsiSource.flatMapConcat { gsiObserved =>
          // If the binding cannot suppress automatic resends for lower deletes and the GSI traversal already observed
          // at least two distinct eligible sequence numbers, HardDeleteExecution.stream will refuse with
          // UnsupportedOperationException before any mutation; skip strong base-table reads so the refusal completes
          // after the GSI query alone.
          val eligibleSeqCount = gsiObserved.iterator
            .collect { case k if !k.deleted || !k.carriesBody => k.sequenceNumber.value }
            .toSet
            .size
          if (!capability.oneAttemptLowerDeleteSupported && eligibleSeqCount >= 2) {
            Source.single(gsiObserved)
          } else {
            discoverForHardDelete(
              persistenceId,
              toSequenceNr.value,
              gsiObserved,
              reader,
              cfg.headConfig.enabled,
              journalRowDriver.headSequenceNr,
              Limits.default(cfg.queryBatchSize)
            )
          }
        }
      case None => gsiSource
    }
  }

  def resolveSoftDeleteRows(
      pluginContext: JournalPluginContext,
      journalRowDriver: JournalRowWriteDriver,
      gsiSource: Source[Seq[JournalRow], NotUsed],
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber
  )(implicit ec: ExecutionContext, mat: Materializer): Source[Seq[JournalRow], NotUsed] = {
    val cfg = pluginContext.pluginConfig
    val strongReads = this.capability(
      cfg.journalRowDriverWrapperClassName.isDefined,
      pluginContext.journalRowWriteDriver,
      journalRowDriver,
      cfg.softDeleted
    )
    strongReads match {
      case Some(reader) =>
        gsiSource
          .orElse(Source.single(Seq.empty)).flatMapConcat(
            discoverForSoftDelete(
              persistenceId,
              toSequenceNr.value,
              _,
              reader,
              cfg.headConfig.enabled,
              journalRowDriver.headSequenceNr,
              Limits.default(cfg.queryBatchSize)
            )
          )
      case None => gsiSource
    }
  }

  private final class Budget(limits: Limits, persistenceId: PersistenceId, toSequenceNr: Long) {
    private var strongReads: Int    = 0
    private var unknownRetries: Int = 0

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

  /** Discovers all lagging rows for a soft delete and merges them with the GSI live rows. */
  def discoverForSoftDelete(
      persistenceId: PersistenceId,
      toSequenceNr: Long,
      gsiLiveRows: Seq[JournalRow],
      strongReader: DeleteStrongRowReads,
      headEnabled: Boolean,
      headSequenceNr: PersistenceId => Source[Option[Long], NotUsed],
      limits: Limits
  )(implicit ec: ExecutionContext, mat: Materializer): Source[Seq[JournalRow], NotUsed] = {
    val fut: Future[Seq[JournalRow]] =
      for {
        gsiHighestAnyOpt <- strongReader
          .highestSequenceNrUpTo(persistenceId, SequenceNumber(toSequenceNr)).runWith(Sink.head)
        gsiLiveSeqs = gsiLiveRows.iterator.map(_.sequenceNumber.value).toSet
        gsiHighestAny = gsiHighestAnyOpt.getOrElse(0L)
        gsiMax = math.max(if (gsiLiveSeqs.isEmpty) 0L else gsiLiveSeqs.max, gsiHighestAny)
        gsiMin = if (gsiLiveSeqs.isEmpty) gsiMax else gsiLiveSeqs.min
        // When interior gaps exist in [gsiMin, gsiMax] (e.g. rows already soft-deleted by an earlier partial delete),
        // fetch deleted sequence numbers in [gsiMin, gsiMax] from the GSI so already-deleted rows do not consume the
        // strong-read budget (#1070 review). When gsiLiveSeqs is empty and gsiMin == gsiMax == gsiHighestAny, the
        // unconfirmed anchor is intentionally NOT skipped and is strongly read.
        hasInteriorGap = gsiMin > 0L && gsiMax > gsiMin && gsiLiveSeqs.size.toLong < (gsiMax - gsiMin + 1L)
        gsiDeletedInGap <-
          if (hasInteriorGap)
            strongReader
              .getDeletedSequenceNumbersInRange(persistenceId, SequenceNumber(gsiMin), SequenceNumber(gsiMax))
              .runWith(Sink.head)
          else Future.successful(Set.empty[Long])
        gsiObservedSeqs = gsiLiveSeqs ++ gsiDeletedInGap
        discovered <- discoverMissing(
          persistenceId = persistenceId,
          toSequenceNr = toSequenceNr,
          gsiObservedSeqs = gsiObservedSeqs,
          gsiMin = gsiMin,
          gsiMax = gsiMax,
          headEnabled = headEnabled,
          headSequenceNr = headSequenceNr,
          strongReader = strongReader,
          limits = limits,
          isSoftMode = true
        )
      } yield {
        val bySeq = scala.collection.mutable.LinkedHashMap.empty[Long, JournalRow]
        gsiLiveRows.foreach(r => bySeq.update(r.sequenceNumber.value, r))
        discovered.foreach { case (row, _) =>
          if (!row.deleted) {
            bySeq.update(row.sequenceNumber.value, row)
          }
        }
        bySeq.values.toVector.sortBy(_.sequenceNumber.value)
      }
    Source.future(fut)
  }

  /** Discovers all lagging rows for a hard delete (`HardDeleteTombstone`) and merges them with the GSI observed rows.
    */
  def discoverForHardDelete(
      persistenceId: PersistenceId,
      toSequenceNr: Long,
      gsiObserved: Seq[KeyedJournalRow],
      strongReader: DeleteStrongRowReads,
      headEnabled: Boolean,
      headSequenceNr: PersistenceId => Source[Option[Long], NotUsed],
      limits: Limits
  )(implicit ec: ExecutionContext, mat: Materializer): Source[Seq[KeyedJournalRow], NotUsed] = {
    val gsiSeqs = gsiObserved.iterator.map(_.sequenceNumber.value).toSet
    val gsiMax  = if (gsiSeqs.isEmpty) 0L else gsiSeqs.max
    val gsiMin  = if (gsiSeqs.isEmpty) 0L else gsiSeqs.min
    // A sequence number where GSI only observed body-carrying Soft copy(ies) may still have a lagging Live copy under
    // another derivable key (#1070 review). Exclude soft-only numbers from gsiObservedSeqs so discoverMissing verifies
    // them strongly under the shared budget while keeping all GSI physical keys in the merged result.
    val gsiEligibleSeqs = gsiObserved.iterator.collect {
      case k if !k.deleted || !k.carriesBody => k.sequenceNumber.value
    }.toSet
    val fut: Future[Seq[KeyedJournalRow]] =
      discoverMissing(
        persistenceId = persistenceId,
        toSequenceNr = toSequenceNr,
        gsiObservedSeqs = gsiEligibleSeqs,
        gsiMin = gsiMin,
        gsiMax = gsiMax,
        headEnabled = headEnabled,
        headSequenceNr = headSequenceNr,
        strongReader = strongReader,
        limits = limits,
        isSoftMode = false
      ).map { discovered =>
        val discoveredKeyed = discovered.map { case (row, key) =>
          KeyedJournalRow(key, row.sequenceNumber, row.deleted, row.message.nonEmpty)
        }
        val seen   = scala.collection.mutable.HashSet.empty[(RowKey, Long)]
        val merged = Vector.newBuilder[KeyedJournalRow]
        // Prefer strongly read classification when both GSI and strong read observed the same (key, seqNr).
        discoveredKeyed.foreach { k =>
          if (seen.add(k.key -> k.sequenceNumber.value)) merged += k
        }
        gsiObserved.foreach { k =>
          if (seen.add(k.key -> k.sequenceNumber.value)) merged += k
        }
        merged.result().sortBy(_.sequenceNumber.value)
      }
    Source.future(fut)
  }

  private def discoverMissing(
      persistenceId: PersistenceId,
      toSequenceNr: Long,
      gsiObservedSeqs: Set[Long],
      gsiMin: Long,
      gsiMax: Long,
      headEnabled: Boolean,
      headSequenceNr: PersistenceId => Source[Option[Long], NotUsed],
      strongReader: DeleteStrongRowReads,
      limits: Limits,
      isSoftMode: Boolean
  )(implicit ec: ExecutionContext, mat: Materializer): Future[Vector[(JournalRow, RowKey)]] = {
    val budget = new Budget(limits, persistenceId, toSequenceNr)

    val headOptFuture: Future[Option[Long]] =
      if (headEnabled) headSequenceNr(persistenceId).runWith(Sink.head)
      else Future.successful(None)

    headOptFuture.flatMap { headOpt =>
      val acc = Vector.newBuilder[(JournalRow, RowKey)]

      def probeRangeSequential(seqNrs: Iterator[Long]): Future[Unit] =
        if (!seqNrs.hasNext) Future.successful(())
        else {
          val next = seqNrs.next()
          budget.readStrongly(strongReader, next).flatMap { rows =>
            acc ++= rows
            probeRangeSequential(seqNrs)
          }
        }

      // Region A: interior holes and unconfirmed anchors in [gsiMin, gsiMax] not in gsiObservedSeqs.
      def runInteriorHoles(): Future[Unit] =
        if (gsiMin <= 0L || gsiMax < gsiMin) Future.successful(())
        else {
          val holeIter = new Iterator[Long] {
            private var cur = gsiMin
            private def advance(): Unit =
              while (cur <= gsiMax && gsiObservedSeqs.contains(cur)) cur += 1
            advance()
            override def hasNext: Boolean = cur <= gsiMax
            override def next(): Long = {
              val v = cur
              cur += 1
              advance()
              v
            }
          }
          probeRangeSequential(holeIter)
        }

      // Region B: tail above gsiMax up to effective upper bound.
      def runTail(): Future[Unit] =
        if (gsiMax >= toSequenceNr) {
          Future.successful(())
        } else if (headEnabled) {
          val upper = math.min(toSequenceNr, math.max(gsiMax, headOpt.getOrElse(0L)))
          if (upper <= gsiMax) Future.successful(())
          else probeRangeSequential(longRangeIterator(gsiMax + 1L, upper))
        } else if (toSequenceNr - gsiMax <= limits.tailExhaustiveLimit.toLong) {
          probeRangeSequential(longRangeIterator(gsiMax + 1L, toSequenceNr))
        } else {
          // Forward probe from gsiMax + 1 up to toSequenceNr, stopping after consecutiveAbsentStop consecutive Absents.
          def fwd(cur: Long, consecAbsent: Int): Future[Unit] =
            if (cur > toSequenceNr || consecAbsent >= limits.consecutiveAbsentStop) {
              Future.successful(())
            } else {
              budget.readStrongly(strongReader, cur).flatMap { rows =>
                if (rows.nonEmpty) {
                  acc ++= rows
                  if (cur == Long.MaxValue) Future.successful(())
                  else fwd(cur + 1L, 0)
                } else {
                  val nextConsec = consecAbsent + 1
                  if (nextConsec >= limits.consecutiveAbsentStop || cur == Long.MaxValue) Future.successful(())
                  else fwd(cur + 1L, nextConsec)
                }
              }
            }
          fwd(gsiMax + 1L, 0)
        }

      // Region C: prefix below gsiMin (when gsiMin > 1).
      def runPrefix(): Future[Unit] =
        if (gsiMin <= 1L) {
          Future.successful(())
        } else if (gsiMin - 1L <= limits.prefixExhaustiveLimit.toLong) {
          probeRangeSequential(longRangeIterator(1L, gsiMin - 1L).filterNot(gsiObservedSeqs.contains))
        } else {
          def bwd(cur: Long, consecAbsent: Int): Future[Unit] =
            if (cur < 1L || consecAbsent >= limits.consecutiveAbsentStop) {
              Future.successful(())
            } else {
              budget.readStrongly(strongReader, cur).flatMap { rows =>
                if (rows.isEmpty) {
                  val nextConsec = consecAbsent + 1
                  if (nextConsec >= limits.consecutiveAbsentStop || cur == 1L) Future.successful(())
                  else bwd(cur - 1L, nextConsec)
                } else {
                  acc ++= rows
                  val continueBackward =
                    if (isSoftMode) rows.exists { case (r, _) => !r.deleted }
                    else rows.exists { case (r, _) => !r.deleted || r.message.isEmpty }
                  if (continueBackward && cur > 1L) bwd(cur - 1L, 0)
                  else Future.successful(())
                }
              }
            }
          bwd(gsiMin - 1L, 0)
        }

      for {
        _ <- runInteriorHoles()
        _ <- runTail()
        _ <- runPrefix()
      } yield acc.result()
    }
  }

  private def longRangeIterator(start: Long, endInclusive: Long): Iterator[Long] =
    new Iterator[Long] {
      private var cur               = start
      private var done              = start > endInclusive
      override def hasNext: Boolean = !done
      override def next(): Long = {
        val v = cur
        if (cur == endInclusive) done = true else cur += 1L
        v
      }
    }
}
