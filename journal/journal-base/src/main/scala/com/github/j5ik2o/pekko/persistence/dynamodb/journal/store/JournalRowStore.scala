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
import org.apache.pekko.stream.scaladsl.{ Keep, RestartSource, Sink, Source }
import org.apache.pekko.stream.stage.{ GraphStage, GraphStageLogic, OutHandler }
import org.apache.pekko.stream.{ Attributes, KillSwitches, Outlet, SourceShape, UniqueKillSwitch }
import com.github.j5ik2o.pekko.persistence.dynamodb.client.Backoff
import com.github.j5ik2o.pekko.persistence.dynamodb.config.BackoffConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb._
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.internal.{
  HardDeleteColumns,
  HardDeleteExecutor,
  HardDeletePlan
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.{
  JournalColumnsDefConfig,
  JournalHeadColumnsDefConfig,
  JournalHeadConfig
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.{
  DeleteStrongRowBatchReads,
  DeleteStrongRowBatchResult,
  DeleteStrongRowReads,
  DeleteStrongRowResult,
  KeyedJournalRow,
  PersistenceIdWithSeqNr,
  StrongRowState
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.{
  DuplicateJournalEventsException,
  DynamoDBItemSizeCalculator,
  JournalHeadAsyncUpdateEventUnsupportedException,
  JournalHeadConcurrentUpdateException,
  JournalHeadEvent,
  JournalHeadLimits,
  JournalHeadMissingException,
  JournalHeadRow,
  JournalHeadRowUpdateRejectedException,
  JournalRowSize,
  JournalRowUpdateRejection
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.{ JournalKeyCodec, JournalRowCodec, JournalSchema }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.write.WriteRejection
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{
  JournalPluginContext,
  JournalRow,
  PartitionKey,
  PartitionKeyResolver,
  SortKey,
  SortKeyResolver
}
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{
  PersistenceId,
  PersistenceIdKeyParts,
  Revision,
  SequenceNumber
}
import com.typesafe.config.{ ConfigFactory, ConfigValueFactory }

import java.nio.ByteBuffer
import java.util.UUID
import scala.concurrent.duration._
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

final class JournalRowStore(
    val schema: JournalSchema,
    partitionKeyResolver: PartitionKeyResolver,
    sortKeyResolver: SortKeyResolver,
    adapter: DdbClientAdapter,
    queryBatchSize: Int,
    consistentRead: Boolean,
    batchWriteLimit: Int,
    readBackoffConfig: BackoffConfig,
    writeBackoffConfig: BackoffConfig,
    headConfig: Option[JournalHeadConfig]
) {

  /** The dedicated one-attempt transport of the lower deletes of a hard delete, installed by the standard binding's
    * drivers before the store is used. It stays empty for a binding whose journal client comes from a custom factory,
    * whose automatic resends cannot be proven suppressed (the lower-delete decision of PR #1077).
    */
  private[dynamodb] var lowerDeleteAdapter: Option[DdbClientAdapter] = None

  // Set by a standard DAX binding before either store is published. Journal GSI reads, including every
  // page, use run(Query). Calling the primary adapter's queryAll directly would bypass this selection.
  private[dynamodb] var queryAdapter: Option[DdbClientAdapter] = None

  private val UpdateAttempts: Int = 3

  // The columns are rebuilt from the schema; the write-token name is handed over through the source config, so the
  // size check counts the mark under the configured name and not under the default.
  private val journalColumns: JournalColumnsDefConfig = JournalColumnsDefConfig(
    sourceConfig = ConfigFactory
      .empty()
      .withValue(
        JournalColumnsDefConfig.writeTokenColumnNameKey,
        ConfigValueFactory.fromAnyRef(schema.writeToken.value)
      ),
    partitionKeyColumnName = schema.partitionKey.value,
    sortKeyColumnName = schema.sortKey.value,
    persistenceIdColumnName = schema.persistenceId.value,
    sequenceNrColumnName = schema.sequenceNr.value,
    deletedColumnName = schema.deleted.value,
    messageColumnName = schema.message.value,
    orderingColumnName = schema.ordering.value,
    tagsColumnName = schema.tags.value
  )

  val rowCodec: JournalRowCodec = new JournalRowCodec(schema)

  private val hardDeleteColumns: HardDeleteColumns = HardDeleteColumns(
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
  val keyCodec: JournalKeyCodec = new JournalKeyCodec(schema)

  private val headTable: Option[HeadTable] = headConfig.filter(_.enabled).map { head =>
    val columns  = head.columnsDefConfig
    val idColumn = AttributeName(columns.persistenceIdColumnName)
    new HeadTable(
      TableSpec(
        table = TableName(head.tableName),
        columns = Vector(Column(idColumn, AttributeKind.S, Presence.Required)),
        primaryKey = PrimaryKey(idColumn, None),
        indexes = Vector.empty,
        stream = Some(StreamView.NewImage)
      ),
      idColumn,
      AttributeName(columns.sequenceNrColumnName),
      AttributeName(columns.eventsColumnName),
      AttributeName(JournalHeadColumnsDefConfig.revisionColumnName),
      columns.eventSequenceNrColumnName,
      columns.eventMessageColumnName,
      columns
    )
  }

  def read(
      persistenceId: PersistenceId,
      fromSequenceNr: Option[SequenceNumber],
      toSequenceNr: SequenceNumber,
      max: Option[Long],
      deleted: Option[Boolean]
  ): Source[JournalRow, NotUsed] = {
    if (max.contains(0L) || fromSequenceNr.exists(_.value > toSequenceNr.value)) {
      Source.empty
    } else {
      queryPages(readQuery(persistenceId, fromSequenceNr, toSequenceNr, deleted), max).map(decodeOrThrow)
    }
  }

  private[dynamodb] def readRowStrongly(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber
  ): Source[StrongRowState, NotUsed] = {
    val keys = (keyOf(persistenceId, sequenceNumber) +: legacyKeyOf(persistenceId, sequenceNumber).toVector).distinct
    Source(keys)
      .flatMapMerge(
        keys.size,
        key =>
          run(Operation.Get(schema.table, key, consistentRead = true), readBackoffConfig)
            .map {
              case OperationResult.Item(Some(item)) =>
                val storedId      = item.get(schema.persistenceId).collect { case DdbValue.Str(value) => value }
                val storedSeq     = item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong }
                val storedDeleted = item.get(schema.deleted).collect { case DdbValue.Bool(value) => value }
                (storedId, storedSeq, storedDeleted) match {
                  case (Some(id), Some(seq), Some(deleted))
                      if id == persistenceId.asString && seq == sequenceNumber.value =>
                    if (deleted) StrongRowState.Absent else StrongRowState.Live
                  case (Some(_), Some(_), Some(_)) =>
                    StrongRowState.Absent
                  case _ =>
                    StrongRowState.Unknown
                }
              case OperationResult.Item(None) =>
                StrongRowState.Absent
              case _ =>
                StrongRowState.Unknown
            }
            .recover { case NonFatal(_) => StrongRowState.Unknown }
      )
      .fold(StrongRowState.Absent: StrongRowState) { (acc, state) =>
        (acc, state) match {
          case (StrongRowState.Live, _)    => StrongRowState.Live
          case (_, StrongRowState.Live)    => StrongRowState.Live
          case (StrongRowState.Unknown, _) => StrongRowState.Unknown
          case (_, StrongRowState.Unknown) => StrongRowState.Unknown
          case _                           => StrongRowState.Absent
        }
      }
  }

  private[dynamodb] def asDeleteStrongRowReads: DeleteStrongRowReads =
    new DeleteStrongRowReads with DeleteStrongRowBatchReads {
      override private[dynamodb] def readRowForDeleteStrongly(
          persistenceId: PersistenceId,
          sequenceNumber: SequenceNumber
      ): Source[DeleteStrongRowResult, NotUsed] =
        JournalRowStore.this.readRowForDeleteStrongly(persistenceId, sequenceNumber)

      override private[dynamodb] def readRowsForDeleteStrongly(
          persistenceId: PersistenceId,
          sequenceNumbers: Vector[SequenceNumber]
      ): Source[DeleteStrongRowBatchResult, NotUsed] =
        JournalRowStore.this.readRowsForDeleteStrongly(persistenceId, sequenceNumbers)

      override private[dynamodb] def highestSequenceNrUpTo(
          persistenceId: PersistenceId,
          toSequenceNr: SequenceNumber
      ): Source[Option[Long], NotUsed] =
        JournalRowStore.this.highestSequenceNrUpTo(persistenceId, toSequenceNr)

      override private[dynamodb] def getDeletedSequenceNumbersInRange(
          persistenceId: PersistenceId,
          fromSequenceNr: SequenceNumber,
          toSequenceNr: SequenceNumber
      ): Source[Set[Long], NotUsed] =
        JournalRowStore.this.getDeletedSequenceNumbersInRange(persistenceId, fromSequenceNr, toSequenceNr)
    }

  /** Strongly consistent read of one sequence number for `deleteMessages` lag discovery (#1070). Checks both the
    * current key and any derivable legacy key; returns all matching decoded rows with their physical keys. If any key
    * read fails or returns an unclassifiable item, the whole result is `Unknown` so no copy is silently skipped.
    */
  private[dynamodb] def readRowForDeleteStrongly(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber
  ): Source[DeleteStrongRowResult, NotUsed] = {
    val keys = (keyOf(persistenceId, sequenceNumber) +: legacyKeyOf(persistenceId, sequenceNumber).toVector).distinct
    Source(keys)
      .flatMapMerge(
        keys.size,
        key =>
          run(Operation.Get(schema.table, key, consistentRead = true), readBackoffConfig)
            .map {
              case OperationResult.Item(item) => classifyDeleteRead(persistenceId, sequenceNumber, key, item)
              case _                          => DeleteStrongRowResult.Unknown(None)
            }
            .recover { case NonFatal(ex) => DeleteStrongRowResult.Unknown(Some(ex)) }
      )
      .fold(DeleteStrongRowResult.Absent: DeleteStrongRowResult) { (acc, result) =>
        (acc, result) match {
          case (u: DeleteStrongRowResult.Unknown, _) => u
          case (_, u: DeleteStrongRowResult.Unknown) => u
          case (DeleteStrongRowResult.Present(a), DeleteStrongRowResult.Present(b)) =>
            DeleteStrongRowResult.Present(a ++ b)
          case (p: DeleteStrongRowResult.Present, DeleteStrongRowResult.Absent) => p
          case (DeleteStrongRowResult.Absent, p: DeleteStrongRowResult.Present) => p
          case (DeleteStrongRowResult.Absent, DeleteStrongRowResult.Absent)     => DeleteStrongRowResult.Absent
        }
      }
  }

  /** One bounded strong batch round. Unprocessed keys and failed or malformed responses become Unknown; only a key that
    * was neither returned nor marked unprocessed is conclusively Absent. Retry limits belong to DeleteDiscovery, so
    * this method deliberately bypasses the store's read-backoff loop and accounts for exactly one adapter call.
    */
  private[dynamodb] def readRowsForDeleteStrongly(
      persistenceId: PersistenceId,
      sequenceNumbers: Vector[SequenceNumber]
  ): Source[DeleteStrongRowBatchResult, NotUsed] = {
    if (
      sequenceNumbers.isEmpty || sequenceNumbers.size > DeleteStrongRowBatchReads.MaxSequenceNumbers ||
      sequenceNumbers.map(_.value).distinct.size != sequenceNumbers.size
    ) {
      Source.failed(
        new IllegalArgumentException(
          s"a delete discovery batch needs 1 to ${DeleteStrongRowBatchReads.MaxSequenceNumbers} distinct sequence numbers"
        )
      )
    } else {
      val keysBySeq = sequenceNumbers.map { sequenceNumber =>
        sequenceNumber.value ->
        (keyOf(persistenceId, sequenceNumber) +: legacyKeyOf(persistenceId, sequenceNumber).toVector).distinct
          .map(canonicalDeleteKey)
      }
      val keys         = keysBySeq.flatMap(_._2).distinct
      val requestedSet = keys.toSet
      def unknown(cause: Option[Throwable]): DeleteStrongRowBatchResult =
        DeleteStrongRowBatchResult(
          sequenceNumbers.map(_.value -> (DeleteStrongRowResult.Unknown(cause): DeleteStrongRowResult)),
          requestedSet
        )
      val operation = Operation.BatchGet(schema.table, keys, consistentRead = true)
      val source    = Try(adapter.run(operation)).fold(ex => Source.failed(ex), identity)
      source
        .map {
          case OperationResult.BatchItems(items, unprocessed) =>
            val keyedItems = items.map(item => schema.tableSpec.keyOf(item).map(key => canonicalDeleteKey(key) -> item))
            val unprocessedKeys = unprocessed.map(canonicalDeleteKey)
            val valid =
              keyedItems.forall(_.isRight) &&
              keyedItems.flatMap(_.toOption).map(_._1).forall(requestedSet.contains) &&
              keyedItems.flatMap(_.toOption).map(_._1).distinct.size == items.size &&
              unprocessedKeys.forall(requestedSet.contains) &&
              unprocessedKeys.distinct.size == unprocessedKeys.size
            if (!valid) {
              unknown(Some(new IllegalStateException("BatchGetItem returned an invalid or duplicate journal key")))
            } else {
              val itemsByKey     = keyedItems.flatMap(_.toOption).toMap
              val unprocessedSet = unprocessedKeys.toSet
              val results = keysBySeq.map { case (seq, physicalKeys) =>
                val states = physicalKeys.map { key =>
                  if (unprocessedSet.contains(key)) {
                    DeleteStrongRowResult.Unknown(
                      Some(new IllegalStateException(s"BatchGetItem left journal key $key unprocessed"))
                    )
                  } else {
                    classifyDeleteRead(persistenceId, SequenceNumber(seq), key, itemsByKey.get(key))
                  }
                }
                seq -> combineDeleteReads(states)
              }
              DeleteStrongRowBatchResult(results, requestedSet)
            }
          case _ => unknown(None)
        }
        .recover { case NonFatal(ex) => unknown(Some(ex)) }
    }
  }

  private def canonicalDeleteKey(key: RowKey): RowKey = RowKey(key.table, key.values.sorted)

  private def classifyDeleteRead(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      key: RowKey,
      item: Option[AttributeMap]
  ): DeleteStrongRowResult =
    item match {
      case Some(values) =>
        val storedId  = values.get(schema.persistenceId).collect { case DdbValue.Str(value) => value }
        val storedSeq = values.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong }
        (storedId, storedSeq) match {
          case (Some(id), Some(seq)) if id == persistenceId.asString && seq == sequenceNumber.value =>
            rowCodec.decode(values) match {
              case Right(row) => DeleteStrongRowResult.Present(Vector(row -> key))
              case Left(error) =>
                DeleteStrongRowResult.Unknown(
                  Some(
                    new IllegalStateException(
                      s"cannot decode journal row of $persistenceId at $sequenceNumber: $error"
                    )
                  )
                )
            }
          case (Some(_), Some(_)) => DeleteStrongRowResult.Absent
          case _                  => DeleteStrongRowResult.Unknown(None)
        }
      case None => DeleteStrongRowResult.Absent
    }

  private def combineDeleteReads(results: Vector[DeleteStrongRowResult]): DeleteStrongRowResult =
    results.collectFirst { case unknown: DeleteStrongRowResult.Unknown => unknown }.getOrElse {
      val rows = results.flatMap {
        case DeleteStrongRowResult.Present(values) => values
        case _                                     => Vector.empty
      }
      if (rows.nonEmpty) DeleteStrongRowResult.Present(rows) else DeleteStrongRowResult.Absent
    }

  /** Highest sequence number visible in the journal rows index up to `toSequenceNr` regardless of `deleted` flag
    * (1-item reverse GSI query for `deleteMessages` soft-delete anchor discovery, #1070).
    */
  private[dynamodb] def highestSequenceNrUpTo(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber
  ): Source[Option[Long], NotUsed] = {
    val query = Operation.Query(
      table = schema.table,
      index = Some(schema.journalRowsIndex),
      hashKey = schema.persistenceId -> DdbValue.Str(persistenceId.asString),
      rangeKey = Some(schema.sequenceNr -> SortKeyCondition.Le(DdbValue.Num(BigDecimal(toSequenceNr.value)))),
      filter = None,
      limit = Some(1),
      consistentRead = consistentRead,
      scanForward = false
    )
    run(query, readBackoffConfig).map {
      case OperationResult.Items(values, _) =>
        values.headOption
          .flatMap(_.get(schema.sequenceNr))
          .collect { case DdbValue.Num(value) => value.toLong }
      case other =>
        throw new IllegalStateException(s"unexpected result for a query: $other")
    }
  }

  /** Sequence numbers visible in the journal rows index as deleted (`deleted = true`) on every derivable base-table key
    * within `[fromSequenceNr, toSequenceNr]` (#1070).
    *
    * When a persistence id has multiple derivable keys (e.g., current + legacy), a sequence number is included only if
    * every derivable key for `(persistenceId, seqNr)` was observed as `deleted = true` in the GSI; otherwise
    * soft-delete discovery strongly reads that sequence number so a lagging `Live` copy on another key is never missed.
    */
  private[dynamodb] def getDeletedSequenceNumbersInRange(
      persistenceId: PersistenceId,
      fromSequenceNr: SequenceNumber,
      toSequenceNr: SequenceNumber
  ): Source[Set[Long], NotUsed] =
    if (fromSequenceNr.value > toSequenceNr.value) {
      Source.single(Set.empty[Long])
    } else {
      queryPages(readQuery(persistenceId, Some(fromSequenceNr), toSequenceNr, Some(true)), None)
        .fold(Map.empty[Long, Set[RowKey]]) { (acc, item) =>
          (
            item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong },
            schema.tableSpec.keyOf(item).toOption
          ) match {
            case (Some(seq), Some(key)) =>
              acc.updated(seq, acc.getOrElse(seq, Set.empty) + key)
            case _ =>
              acc
          }
        }
        .map { deletedKeysBySeq =>
          deletedKeysBySeq.collect {
            case (seq, observedKeys) if {
                  val seqNr = SequenceNumber(seq)
                  val expectedKeys =
                    (keyOf(persistenceId, seqNr) +: legacyKeyOf(persistenceId, seqNr).toVector).toSet
                  expectedKeys.subsetOf(observedKeys)
                } =>
              seq
          }.toSet
        }
    }

  /** The rows to delete, each with the key of the base table that the journal rows index returned for it (part (i) of
    * the `HardDeleteTombstone` capability, design 5.8 of PPD 2.0.0). The index always projects the keys of the base
    * table, so a row stored under a key that the current resolvers cannot build is still reached.
    */
  private[dynamodb] def readRowsWithKeys(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber,
      deleted: Boolean
  ): Source[Seq[(JournalRow, RowKey)], NotUsed] =
    queryPages(readQuery(persistenceId, None, toSequenceNr, Some(deleted)), None)
      .map { item =>
        val key = schema.tableSpec.keyOf(item) match {
          case Right(rowKey) => rowKey
          case Left(error)   => throw new IllegalArgumentException(s"cannot build the journal row key: $error")
        }
        decodeOrThrow(item) -> key
      }
      .fold(Vector.empty[(JournalRow, RowKey)])(_ :+ _)
      .map(_.sortBy(_._1.sequenceNumber.value))

  /** Reads every journal row up to `toSequenceNr` in one paginated traversal of the index, whatever its deleted state,
    * together with the base table key the index returned for it. A hard delete classifies the rows itself: live rows
    * and empty tombstones are its candidates, a body-carrying soft-deleted row is not (design 5.8 of PPD 2.0.0, and the
    * lower-delete decision of PR #1077).
    */
  private[dynamodb] def readAllRowsWithKeys(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber
  ): Source[Seq[KeyedJournalRow], NotUsed] =
    queryPages(readQuery(persistenceId, None, toSequenceNr, None), None)
      .map { item =>
        val key = schema.tableSpec.keyOf(item) match {
          case Right(rowKey) => rowKey
          case Left(error)   => throw new IllegalArgumentException(s"cannot build the journal row key: $error")
        }
        // The row is classified as it is consumed and then dropped: the fold below accumulates only the key,
        // the sequence number and the classification, never the decoded body, so a traversal over many pages
        // does not retain the bodies of the earlier pages (the traversal decision of PR #1077).
        val row = decodeOrThrow(item)
        KeyedJournalRow(key, row.sequenceNumber, row.deleted, row.message.nonEmpty)
      }
      .fold(Vector.empty[KeyedJournalRow])(_ :+ _)
      .map(_.sortBy(_.sequenceNumber.value))

  /** Keeps a tombstone at the highest sequence number of a hard delete (design 5.8 and rule M11 of PPD 2.0.0). The
    * known keys of the event are the union of the keys handed in, the current key and the legacy key; the physical
    * state of every known key comes from a strong read of the journal table, and the one mutation that keeps the
    * tombstone either writes the retained row in place or checks every known key and deletes the copies. A soft-deleted
    * row that carries the event body is never changed: it is kept with a condition check, and the copies under the
    * other keys are deleted. The mutations run without write backoff, because a lost response must surface instead of
    * letting the retry layer resend the same mutation. Only a cancellation whose reasons cover every action of the
    * request and are all absent or conditional refusals, with at least one refusal, is classified again, and keeping
    * the tombstone and deleting the copies share one budget of three such rounds.
    */
  private[dynamodb] def writeTombstone(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      keys: Seq[RowKey]
  ): Source[Unit, NotUsed] = {
    val knownKeys: Either[Throwable, Vector[RowKey]] = Try {
      val current = keyOf(persistenceId, sequenceNumber)
      val ordered =
        (Vector(current) ++ legacyKeyOf(persistenceId, sequenceNumber).toVector ++ keys.toVector)
          .distinctBy(key => key.table -> key.values.sorted)
      ordered.foreach { key =>
        if (key.table != schema.table) {
          throw new IllegalArgumentException(
            s"a known key of $persistenceId at $sequenceNumber belongs to table '${key.table.value}', not '${schema.table.value}'"
          )
        }
        if (key.get(schema.partitionKey).isEmpty || key.get(schema.sortKey).isEmpty) {
          throw new IllegalArgumentException(
            s"a known key of $persistenceId at $sequenceNumber does not carry the journal key attributes"
          )
        }
      }
      ordered
    }.toEither
    knownKeys match {
      case Left(failure) => Source.failed(failure)
      case Right(known)  => confirmHighestTombstone(persistenceId, sequenceNumber, known, rejections = 0)
    }
  }

  /** Physically deletes one journal row under the exact key the index returned, for the rows below the highest sequence
    * number of a hard delete (design 5.8, rule M11.8 of PPD 2.0.0). The conditional delete removes a live row or an
    * empty tombstone; when the delete is refused, the row is read strongly again, and an absent row or a body-carrying
    * soft-deleted row counts as settled while any other state fails the delete.
    */
  private[dynamodb] def deleteRowByKey(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      key: RowKey
  ): Source[Long, NotUsed] =
    if (key.table != schema.table) {
      Source.failed(
        new IllegalArgumentException(
          s"the row key of $persistenceId at $sequenceNumber belongs to table '${key.table.value}', not '${schema.table.value}'"
        )
      )
    } else {
      run(
        Operation.Delete(schema.table, key, Some(liveOrTombstoneCondition(persistenceId, sequenceNumber))),
        writeBackoffConfig
      ).flatMapConcat {
        case OperationResult.Written(_) => Source.single(1L)
        case OperationResult.ConditionRejected(_) =>
          classifyHighestRow(persistenceId, sequenceNumber, key).map {
            case HighestAbsent | _: HighestSoft => 0L
            case _ =>
              throw new IllegalStateException(
                s"the row of $persistenceId at $sequenceNumber is still present after its conditional delete was refused"
              )
          }
        case other =>
          Source.failed(
            new IllegalStateException(
              s"unexpected result while deleting the row of $persistenceId at $sequenceNumber: $other"
            )
          )
      }
    }

  /** Whether the lower rows of a hard delete can be sent through the dedicated one-attempt transport whose automatic
    * resends are suppressed. Without it a hard delete that knows lower rows is refused before its first mutation (the
    * lower-delete decision of PR #1077).
    */
  private[dynamodb] def oneAttemptLowerDeleteSupported: Boolean = lowerDeleteAdapter.isDefined

  /** Deletes the copies of one lower event of a hard delete, after the highest row has been confirmed. The keys are the
    * union of the keys the index traversal returned for the number, the current key and the derivable legacy key,
    * deduplicated by physical identity (table plus canonical key attributes) and sent in a deterministic physical
    * order. Every Delete is conditional on the persistence id, the sequence number and the row being live or an empty
    * tombstone, and goes through the dedicated one-attempt adapter: neither the plugin write backoff nor an SDK/HTTP
    * automatic resend may turn a committed-but-unacknowledged delete into a success and let the next key be sent. A key
    * the traversal itself returned is deleted directly. A key only the resolvers produce is read strongly first:
    * absence and a same-event body-carrying soft row are settled without a delete, a live row or an empty tombstone is
    * then deleted under the same atomic condition, and a foreign, misnumbered or unclassifiable image fails. A refused
    * delete is classified by a strong read of the base table: only absence and a same-event body-carrying soft row are
    * settled; anything else fails and stops the remaining keys. The result counts the copies actually deleted.
    */
  private[dynamodb] def deleteLowerRow(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      indexedKeys: Seq[RowKey]
  ): Source[Long, NotUsed] = {
    // Each key is normalized exactly once, when its canonical identity is first computed; the identity is
    // then carried together with the original key and reused for the deduplication, the order and the
    // observed check, instead of normalizing the same key again at every step from the assembly to the
    // sending (the key-normalization decision of PR #1077).
    def identified(key: RowKey): (RowKey, (TableName, AttributeMap)) =
      key -> (key.table -> key.values.sorted)
    val indexedIdentified                        = indexedKeys.toVector.map(identified)
    val observed: Set[(TableName, AttributeMap)] = indexedIdentified.iterator.map(_._2).toSet
    val (_, candidates) = (
      indexedIdentified ++
        Vector(keyOf(persistenceId, sequenceNumber)).map(identified) ++
        legacyKeyOf(persistenceId, sequenceNumber).toVector.map(identified)
    ).foldLeft(
      (Set.empty[(TableName, AttributeMap)], Vector.empty[(RowKey, (TableName, AttributeMap))])
    ) { case ((seen, keys), entry) =>
      if (seen.contains(entry._2)) (seen, keys) else (seen + entry._2, keys :+ entry)
    }
    val ordered = candidates.sortBy(_._2)(physicalKeyOrdering)
    Source(ordered)
      .flatMapConcat { case (key, identity) =>
        deleteLowerKey(persistenceId, sequenceNumber, key, observed = observed.contains(identity))
      }
      .fold(0L)(_ + _)
  }

  /** The total order of physical keys: by table, then by the typed components of the canonical key attributes,
    * comparing the attribute names and their values separately, so component boundaries are preserved. Two keys order
    * equal only when they are the same physical key, so the send order of a lower delete never depends on the order in
    * which the index returned the keys.
    */
  private val physicalKeyOrdering: Ordering[(TableName, AttributeMap)] =
    new Ordering[(TableName, AttributeMap)] {
      override def compare(x: (TableName, AttributeMap), y: (TableName, AttributeMap)): Int = {
        val byTable = x._1.value.compareTo(y._1.value)
        if (byTable != 0) byTable
        else compareKeyEntries(x._2.entries, y._2.entries)
      }
    }

  private def compareKeyEntries(
      x: Vector[(AttributeName, DdbValue)],
      y: Vector[(AttributeName, DdbValue)]
  ): Int =
    (x.headOption, y.headOption) match {
      case (None, None) => 0
      case (None, _)    => -1
      case (_, None)    => 1
      case (Some((xName, xValue)), Some((yName, yValue))) =>
        val byName = xName.value.compareTo(yName.value)
        if (byName != 0) byName
        else {
          val byValue = compareKeyValues(xValue, yValue)
          if (byValue != 0) byValue else compareKeyEntries(x.tail, y.tail)
        }
    }

  private def compareKeyValues(x: DdbValue, y: DdbValue): Int = {
    def rank(value: DdbValue): Int = value match {
      case _: DdbValue.Str    => 0
      case _: DdbValue.Num    => 1
      case _: DdbValue.Bin    => 2
      case _: DdbValue.Bool   => 3
      case _: DdbValue.StrSet => 4
      case _: DdbValue.NumSet => 5
      case _: DdbValue.BinSet => 6
      case _: DdbValue.L      => 7
      case _: DdbValue.M      => 8
      case DdbValue.Null      => 9
    }
    val byRank = Integer.compare(rank(x), rank(y))
    if (byRank != 0) byRank
    else
      (x, y) match {
        case (DdbValue.Str(a), DdbValue.Str(b))   => a.compareTo(b)
        case (DdbValue.Num(a), DdbValue.Num(b))   => a.compare(b)
        case (DdbValue.Bin(a), DdbValue.Bin(b))   => compareKeyBytes(a, b)
        case (DdbValue.Bool(a), DdbValue.Bool(b)) => if (a == b) 0 else if (a) 1 else -1
        case (DdbValue.StrSet(a), DdbValue.StrSet(b)) =>
          compareKeySequence(a.toVector.sorted, b.toVector.sorted)((p, q) => p.compareTo(q))
        case (DdbValue.NumSet(a), DdbValue.NumSet(b)) =>
          compareKeySequence(a.toVector.sorted, b.toVector.sorted)((p, q) => p.compare(q))
        case (DdbValue.BinSet(a), DdbValue.BinSet(b)) =>
          compareKeySequence(a.toVector.sorted(keyBytesOrdering), b.toVector.sorted(keyBytesOrdering))(
            compareKeyBytes
          )
        case (DdbValue.L(a), DdbValue.L(b)) => compareKeySequence(a, b)(compareKeyValues)
        case (DdbValue.M(a), DdbValue.M(b)) =>
          compareKeySequence(a, b) { case ((aName, aValue), (bName, bValue)) =>
            val byName = aName.compareTo(bName)
            if (byName != 0) byName else compareKeyValues(aValue, bValue)
          }
        case _ => 0
      }
  }

  private val keyBytesOrdering: Ordering[Vector[Byte]] = new Ordering[Vector[Byte]] {
    override def compare(x: Vector[Byte], y: Vector[Byte]): Int = compareKeyBytes(x, y)
  }

  private def compareKeyBytes(x: Vector[Byte], y: Vector[Byte]): Int =
    (x.headOption, y.headOption) match {
      case (None, None) => 0
      case (None, _)    => -1
      case (_, None)    => 1
      case (Some(a), Some(b)) =>
        val byByte = java.lang.Byte.compare(a, b)
        if (byByte != 0) byByte else compareKeyBytes(x.tail, y.tail)
    }

  private def compareKeySequence[A](x: Vector[A], y: Vector[A])(compareElement: (A, A) => Int): Int =
    (x.headOption, y.headOption) match {
      case (None, None) => 0
      case (None, _)    => -1
      case (_, None)    => 1
      case (Some(a), Some(b)) =>
        val byElement = compareElement(a, b)
        if (byElement != 0) byElement else compareKeySequence(x.tail, y.tail)(compareElement)
    }

  private def deleteLowerKey(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      key: RowKey,
      observed: Boolean
  ): Source[Long, NotUsed] =
    if (key.table != schema.table) {
      Source.failed(
        new IllegalArgumentException(
          s"the row key of $persistenceId at $sequenceNumber belongs to table '${key.table.value}', not '${schema.table.value}'"
        )
      )
    } else if (lowerDeleteAdapter.isEmpty) {
      Source.failed(
        new UnsupportedOperationException(
          s"the journal client of $persistenceId cannot suppress automatic resends of a lower hard delete; " +
          "refusing to delete the row at " + sequenceNumber
        )
      )
    } else if (observed) {
      // The traversal saw a live row or an empty tombstone under this key; the conditional delete rechecks
      // the state atomically.
      sendLowerDelete(persistenceId, sequenceNumber, key)
    } else {
      classifyHighestRow(persistenceId, sequenceNumber, key).flatMapConcat {
        case HighestAbsent | _: HighestSoft => Source.single(0L)
        case _: HighestLive | _: HighestTombstone =>
          sendLowerDelete(persistenceId, sequenceNumber, key)
      }
    }

  private def sendLowerDelete(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      key: RowKey
  ): Source[Long, NotUsed] =
    lowerDeleteAdapter match {
      case None =>
        Source.failed(
          new UnsupportedOperationException(
            s"the journal client of $persistenceId cannot suppress automatic resends of a lower hard delete; " +
            "refusing to delete the row at " + sequenceNumber
          )
        )
      case Some(transport) =>
        transport
          .run(Operation.Delete(schema.table, key, Some(liveOrTombstoneCondition(persistenceId, sequenceNumber))))
          .flatMapConcat {
            case OperationResult.Written(_) => Source.single(1L)
            case OperationResult.ConditionRejected(_) =>
              classifyHighestRow(persistenceId, sequenceNumber, key).map {
                case HighestAbsent | _: HighestSoft => 0L
                case _ =>
                  throw new IllegalStateException(
                    s"the row of $persistenceId at $sequenceNumber is still present after its conditional delete was refused"
                  )
              }
            case other =>
              Source.failed(
                new IllegalStateException(
                  s"unexpected result while deleting the row of $persistenceId at $sequenceNumber: $other"
                )
              )
          }
    }

  private sealed trait HighestRowClass {
    def stored: Option[AttributeMap]
  }

  private case object HighestAbsent extends HighestRowClass {
    override val stored: Option[AttributeMap] = None
  }

  private final case class HighestLive(storedItem: AttributeMap) extends HighestRowClass {
    override val stored: Option[AttributeMap] = Some(storedItem)
  }

  private final case class HighestTombstone(storedItem: AttributeMap) extends HighestRowClass {
    override val stored: Option[AttributeMap] = Some(storedItem)
  }

  private final case class HighestSoft(storedItem: AttributeMap) extends HighestRowClass {
    override val stored: Option[AttributeMap] = Some(storedItem)
  }

  private def classifyHighestRow(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      key: RowKey
  ): Source[HighestRowClass, NotUsed] =
    run(Operation.Get(schema.table, key, consistentRead = true), readBackoffConfig).map {
      case OperationResult.Item(Some(item)) =>
        val storedId      = item.get(schema.persistenceId).collect { case DdbValue.Str(value) => value }
        val storedSeqNr   = item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value }
        val storedDeleted = item.get(schema.deleted).collect { case DdbValue.Bool(value) => value }
        val storedMessage = item.get(schema.message).collect { case DdbValue.Bin(value) => value }
        (storedId, storedSeqNr, storedDeleted, storedMessage) match {
          case (Some(id), _, _, _) if id != persistenceId.asString =>
            throw new JournalRowStoreException.KeyConflict(
              persistenceId.asString,
              sequenceNumber.value,
              Some(id),
              keyDescription(key)
            )
          case (Some(_), Some(number), Some(deleted), Some(message)) if number == BigDecimal(sequenceNumber.value) =>
            (deleted, message.isEmpty) match {
              case (false, false) => HighestLive(item)
              case (true, true)   => HighestTombstone(item)
              case (true, false)  => HighestSoft(item)
              case (false, true) =>
                throw new IllegalStateException(
                  s"the live row of $persistenceId at $sequenceNumber carries an empty message"
                )
            }
          case (Some(_), Some(number), _, _) if number != BigDecimal(sequenceNumber.value) =>
            throw new IllegalStateException(
              s"the key of $persistenceId at $sequenceNumber holds the row of sequence number $number"
            )
          case _ =>
            throw new IllegalStateException(
              s"the row of $persistenceId at $sequenceNumber cannot be classified from its stored attributes"
            )
        }
      case OperationResult.Item(None) => HighestAbsent
      case other =>
        throw new IllegalStateException(
          s"unexpected result while reading the row of $persistenceId at $sequenceNumber: $other"
        )
    }

  private def classifyHighestRows(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      keys: Vector[RowKey]
  ): Source[Vector[(RowKey, HighestRowClass)], NotUsed] =
    Source(keys)
      .flatMapMerge(keys.size, key => classifyHighestRow(persistenceId, sequenceNumber, key).map(row => key -> row))
      .fold(Map.empty[RowKey, HighestRowClass])((byKey, entry) => byKey + entry)
      .map(byKey => keys.map(key => key -> byKey(key)))

  private def deletedIs(flag: Boolean): Condition =
    Condition.Compare(Operand.Column(schema.deleted), CompareOp.Eq, Operand.Literal(DdbValue.Bool(flag)))

  private def messageIsEmptyBin: Condition =
    Condition.Compare(Operand.Column(schema.message), CompareOp.Eq, Operand.Literal(DdbValue.Bin(Vector.empty)))

  private def messageIsNonEmptyBin: Condition =
    Condition.Compare(Operand.Column(schema.message), CompareOp.Gt, Operand.Literal(DdbValue.Bin(Vector.empty)))

  private def liveRowCondition(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): Condition =
    Condition.And(
      Condition.And(sameEvent(persistenceId, sequenceNumber), deletedIs(false)),
      messageIsNonEmptyBin
    )

  private def absentRowCondition: Condition =
    Condition.AttributeNotExists(schema.partitionKey)

  private def liveOrTombstoneCondition(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): Condition =
    Condition.And(
      sameEvent(persistenceId, sequenceNumber),
      Condition.Or(
        Condition.And(deletedIs(false), messageIsNonEmptyBin),
        Condition.And(deletedIs(true), messageIsEmptyBin)
      )
    )

  private def tombstoneUpdateActions: Vector[AttributeUpdate] =
    Vector(
      AttributeUpdate.Set(schema.deleted, DdbValue.Bool(true)),
      AttributeUpdate.Set(schema.message, DdbValue.Bin(Vector.empty)),
      AttributeUpdate.Remove(schema.tags),
      AttributeUpdate.Remove(schema.writeToken)
    )

  private def tombstoneItem(persistenceId: PersistenceId, sequenceNumber: SequenceNumber, key: RowKey): AttributeMap =
    rowCodec.encode(
      JournalRow(persistenceId, sequenceNumber, deleted = true, Array.emptyByteArray, ordering = 0L),
      key
    )

  private def confirmHighestTombstone(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      knownKeys: Vector[RowKey],
      rejections: Int
  ): Source[Unit, NotUsed] =
    classifyHighestRows(persistenceId, sequenceNumber, knownKeys).flatMapConcat { classified =>
      val softKeys      = classified.collect { case (key, _: HighestSoft) => key }
      val tombstoneKeys = classified.collect { case (key, _: HighestTombstone) => key }
      val liveKeys      = classified.collect { case (key, _: HighestLive) => key }
      if (softKeys.nonEmpty || tombstoneKeys.nonEmpty) {
        // A retained row already keeps the highest sequence number. With one known key there is nothing to send;
        // with several, the plan checks the keeper and every soft or absent key and deletes only the copies: a
        // live row anywhere, and an empty tombstone anywhere but at the keeper when no soft row keeps the event.
        val keeper = if (softKeys.nonEmpty) softKeys.head else tombstoneKeys.head
        val deletesCopy = classified.exists { case (key, rowClass) =>
          rowClass match {
            case _: HighestLive      => true
            case _: HighestTombstone => softKeys.nonEmpty || key != keeper
            case _                   => false
          }
        }
        if (!deletesCopy && knownKeys.size == 1) {
          Source.single(())
        } else {
          runTombstonePlan(persistenceId, sequenceNumber, knownKeys, rejections, classified, done = true)
        }
      } else if (liveKeys.nonEmpty) {
        val keeper = liveKeys.head
        if (knownKeys.size == 1) {
          runTombstoneSingle(
            persistenceId,
            sequenceNumber,
            knownKeys,
            rejections,
            Operation.Update(
              schema.table,
              keeper,
              tombstoneUpdateActions,
              Some(liveRowCondition(persistenceId, sequenceNumber))
            )
          )
        } else {
          val copiesRemain = classified.exists { case (key, rowClass) =>
            key != keeper && (rowClass.isInstanceOf[HighestLive] || rowClass.isInstanceOf[HighestTombstone])
          }
          runTombstonePlan(persistenceId, sequenceNumber, knownKeys, rejections, classified, done = !copiesRemain)
        }
      } else {
        val current = knownKeys.head
        if (knownKeys.size == 1) {
          runTombstoneSingle(
            persistenceId,
            sequenceNumber,
            knownKeys,
            rejections,
            Operation.Put(schema.table, tombstoneItem(persistenceId, sequenceNumber, current), Some(absentRowCondition))
          )
        } else {
          runTombstonePlan(persistenceId, sequenceNumber, knownKeys, rejections, classified, done = true)
        }
      }
    }

  /** Sends one round of the highest-row confirmation as a validated hard-delete plan through the internal transport of
    * the wrapped adapter, without write backoff: a lost response surfaces instead of letting a retry layer resend the
    * same mutation. The plan construction itself rejects an oversized known key set, an excess total size and any
    * observation that does not correspond to the frozen keys, before anything is sent.
    */
  private def runTombstonePlan(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      knownKeys: Vector[RowKey],
      rejections: Int,
      classified: Vector[(RowKey, HighestRowClass)],
      done: Boolean
  ): Source[Unit, NotUsed] = {
    val observations = classified.map { case (key, rowClass) => key -> rowClass.stored }
    HardDeletePlan.prepare(
      schema.table,
      hardDeleteColumns,
      persistenceId.asString,
      sequenceNumber.value,
      knownKeys,
      observations
    ) match {
      case Left(failure) => Source.failed(failure)
      case Right(plan) =>
        Try(HardDeleteExecutor.run(adapter, plan)) match {
          case Failure(failure) => Source.failed(failure)
          case Success(sent) =>
            sent.flatMapConcat {
              case OperationResult.TransactionCommitted(_) =>
                if (done) {
                  Source.single(())
                } else {
                  confirmHighestTombstone(persistenceId, sequenceNumber, knownKeys, rejections)
                }
              case OperationResult.TransactionRejected(reasons) =>
                afterTombstoneRejection(persistenceId, sequenceNumber, knownKeys, rejections, reasons, plan.slots.size)
              case other =>
                Source.failed(
                  new IllegalStateException(
                    s"unexpected result while keeping the tombstone of $persistenceId at $sequenceNumber: $other"
                  )
                )
            }
        }
    }
  }

  private def runTombstoneSingle(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      knownKeys: Vector[RowKey],
      rejections: Int,
      operation: Operation
  ): Source[Unit, NotUsed] =
    Try(adapter.run(operation)) match {
      case Failure(failure) => Source.failed(failure)
      case Success(sent) =>
        sent.flatMapConcat {
          case OperationResult.Written(_) => Source.single(())
          case OperationResult.ConditionRejected(reasons) =>
            afterTombstoneRejection(persistenceId, sequenceNumber, knownKeys, rejections, reasons, itemCount = 1)
          case other =>
            Source.failed(
              new IllegalStateException(
                s"unexpected result while keeping the tombstone of $persistenceId at $sequenceNumber: $other"
              )
            )
        }
    }

  private def afterTombstoneRejection(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      knownKeys: Vector[RowKey],
      rejections: Int,
      reasons: Vector[ConditionFailure],
      itemCount: Int
  ): Source[Unit, NotUsed] = {
    val classifiable =
      reasons.size == itemCount &&
      reasons.forall(reason => reason.code == "None" || reason.code == "ConditionalCheckFailed") &&
      reasons.exists(_.code == "ConditionalCheckFailed")
    if (!classifiable) {
      Source.failed(
        new IllegalStateException(
          s"the mutation that keeps the tombstone of $persistenceId at $sequenceNumber was cancelled with reasons that cannot be classified: ${reasons.map(_.code).mkString(", ")}"
        )
      )
    } else if (rejections + 1 >= JournalRowStore.MaxTombstoneRejections) {
      Source.failed(
        new IllegalStateException(
          s"keeping the tombstone of $persistenceId at $sequenceNumber used its budget of ${JournalRowStore.MaxTombstoneRejections} rejected rounds"
        )
      )
    } else {
      confirmHighestTombstone(persistenceId, sequenceNumber, knownKeys, rejections + 1)
    }
  }

  def highestSequenceNr(
      persistenceId: PersistenceId,
      fromSequenceNr: Option[SequenceNumber],
      deleted: Option[Boolean]
  ): Source[Option[Long], NotUsed] = {
    val rangeKey = fromSequenceNr.map { from =>
      schema.sequenceNr -> (SortKeyCondition.Ge(DdbValue.Num(BigDecimal(from.value))): SortKeyCondition)
    }
    val query = Operation.Query(
      table = schema.table,
      index = Some(schema.journalRowsIndex),
      hashKey = schema.persistenceId -> DdbValue.Str(persistenceId.asString),
      rangeKey = rangeKey,
      filter = deletedFilter(deleted),
      limit = Some(if (deleted.isDefined) Int.MaxValue else 1),
      consistentRead = consistentRead,
      scanForward = false
    )
    run(query, readBackoffConfig).map {
      case OperationResult.Items(values, _) =>
        values.headOption
          .flatMap(_.get(schema.sequenceNr))
          .collect { case DdbValue.Num(value) => value.toLong }
      case other =>
        throw new IllegalStateException(s"unexpected result for a query: $other")
    }
  }

  /** Writes the rows, each with its own conditional PutItem, at most `batchWriteLimit` at a time.
    *
    * A new event is written only when its key holds no row (`attribute_not_exists(pkey)`), so a write that follows a
    * stale view of the highest sequence number fails instead of replacing the event that is already stored (issue
    * #1026). A refused row is classified by a strongly consistent read of its key (see `classifyRejected`): a row of
    * another persistence id fails with `JournalRowStoreException.KeyConflict`, an event of the same persistence id and
    * sequence number from another write fails with `DuplicateJournalEventsException`, and a row that this write itself
    * put there (a resend refused by its own row, told by its `write-token`) counts as written. Two persistence ids can
    * resolve to the same key (issue #1009), and an unconditional write would replace the event of the other id without
    * a trace. When a write fails, the new events it did write are deleted again (see `undoWrites`). A rewrite of an
    * event of the same persistence id, such as a soft delete, is accepted. BatchWriteItem is not used, because it
    * cannot carry a condition.
    *
    * A row with `deleted = true` is the rewrite of an existing event by a soft delete. Releases up to 1.3.0 may have
    * stored that event under another key (see `legacyKeyOf`), and the current key can hold a row of another persistence
    * id. Such an event is marked deleted in place under both keys instead (see `softDeleteInPlace`). Only an event that
    * neither key holds is written under the current key.
    */
  def write(rows: Seq[JournalRow]): Source[Long, NotUsed] = {
    val (underLegacyKey, others) =
      rows.partition(row => row.deleted && legacyKeyOf(row.persistenceId, row.sequenceNumber).isDefined)
    if (underLegacyKey.isEmpty) {
      writeRows(rows)
    } else {
      Source(underLegacyKey.toVector)
        .flatMapMerge(batchWriteLimit, row => softDeleteInPlace(row).map(row -> _))
        .fold(Vector.empty[(JournalRow, Boolean)])(_ :+ _)
        .flatMapConcat { results =>
          val notStored = results.collect { case (row, false) => row }
          writeRows(others ++ notStored).map(_ + results.count(_._2))
        }
    }
  }

  /** Marks the event of `row` deleted in place under the current key and under the key of a release up to 1.3.0. Each
    * update is conditional only on the row being the event (the persistence id and the sequence number), not on its
    * `deleted` flag, so a retry after a lost response succeeds again instead of looking like a missing event. Both keys
    * are updated, because a release up to 1.3.0 run after a rollback can leave the event under both keys. The result is
    * true when either key held the event.
    */
  private def softDeleteInPlace(row: JournalRow): Source[Boolean, NotUsed] = {
    val keys =
      keyOf(row.persistenceId, row.sequenceNumber) +: legacyKeyOf(row.persistenceId, row.sequenceNumber).toVector
    val storedEvent =
      Condition.And(Condition.AttributeExists(schema.partitionKey), sameEvent(row.persistenceId, row.sequenceNumber))
    Source(keys)
      .flatMapConcat { key =>
        run(
          Operation.Update(
            schema.table,
            key,
            Vector(AttributeUpdate.Set(schema.deleted, DdbValue.Bool(true))),
            Some(storedEvent)
          ),
          writeBackoffConfig
        ).map {
          case OperationResult.Written(_)           => true
          case OperationResult.ConditionRejected(_) => false
          case other => throw new IllegalStateException(s"unexpected result for a soft delete: $other")
        }
      }
      .fold(false)(_ || _)
  }

  /** One row of a write, its key, and the mark of the write. The mark (`write-token`, 16 bytes) is made once per row
    * before the first send, so a resend of the same request by the SDK or by `write-backoff` carries the same mark. A
    * rewrite by a soft delete (`deleted = true`) carries no mark.
    */
  private final case class WriteEntry(row: JournalRow, key: RowKey, writeToken: Option[Vector[Byte]])

  /** How a row that the write condition refused is classified by the row under its key, read back with a strongly
    * consistent GetItem (see `classifyRejected`).
    */
  private sealed trait RejectedClass

  private object RejectedClass {

    /** The key holds the row that this write itself put there: a resend was refused by its own row. */
    case object AlreadyWritten extends RejectedClass

    /** The key holds an event of the same persistence id and sequence number from another write. */
    case object SameEvent extends RejectedClass

    /** The key holds a row of another persistence id, a row of the same id at another sequence number, or no row any
      * more, or the row under the key could not be read (`readFailure` then holds the failure of the GetItem).
      */
    final case class KeyConflict(conflictingPersistenceId: Option[String], readFailure: Option[Throwable])
        extends RejectedClass
  }

  private def newWriteToken(): Vector[Byte] = {
    val uuid   = UUID.randomUUID()
    val buffer = ByteBuffer.allocate(16)
    buffer.putLong(uuid.getMostSignificantBits)
    buffer.putLong(uuid.getLeastSignificantBits)
    buffer.array().toVector
  }

  /** The result of the PutItem of one row, as a value. A failure for a reason other than the condition is a `Failed`,
    * never a failure of the stream, so one failed row cannot cancel the requests of the other rows: the write collects
    * the result of every row before it decides (design (a-3b)).
    */
  private sealed trait RowOutcome {

    def entry: WriteEntry
  }

  private object RowOutcome {

    final case class Written(entry: WriteEntry) extends RowOutcome

    final case class Rejected(entry: WriteEntry) extends RowOutcome

    final case class Failed(entry: WriteEntry, cause: Throwable) extends RowOutcome
  }

  /** A row outcome after the refused rows were classified (see `classifyRejected`). */
  private sealed trait SettledRow {

    def entry: WriteEntry
  }

  private object SettledRow {

    final case class Written(entry: WriteEntry) extends SettledRow

    final case class AlreadyWritten(entry: WriteEntry) extends SettledRow

    final case class SameEvent(entry: WriteEntry) extends SettledRow

    final case class Conflicted(entry: WriteEntry, conflict: RejectedClass.KeyConflict) extends SettledRow

    final case class Failed(entry: WriteEntry, cause: Throwable) extends SettledRow
  }

  private def writeRows(rows: Seq[JournalRow]): Source[Long, NotUsed] = {
    if (rows.isEmpty) {
      Source.single(0L)
    } else {
      val entries = rows.map { row =>
        WriteEntry(
          row,
          keyOf(row.persistenceId, row.sequenceNumber),
          if (row.deleted) None else Some(newWriteToken())
        )
      }.toVector
      if (entries.map(_.key).distinct.size != entries.size) {
        // Two rows that resolve to the same key would silently collapse in one batch. Report it as a rejected write
        // instead of throwing: a throw here runs inside a stream stage and aborts every later write on the queue.
        val persistenceId = rows.head.persistenceId.asString
        val keys          = entries.map(entry => entry.key.toString)
        Source.failed(WriteRejection.DuplicateJournalKeys(persistenceId, keys).toJournalHeadException)
      } else {
        // Each row is encoded inside the merge, just before its PutItem is sent, so earlier rows may already be in
        // flight. The `Try` keeps an encoding failure the `Failed` outcome of its row, not a failure of the merge,
        // which would cancel the other rows (design (a-3b), J1 (iii)).
        Source(entries)
          .flatMapMerge(
            batchWriteLimit,
            entry =>
              Try(
                Operation.Put(
                  schema.table,
                  rowCodec.encode(entry.row, entry.key, entry.writeToken),
                  Some(writeCondition(entry.row))
                )
              ) match {
                case Success(operation) =>
                  run(operation, writeBackoffConfig)
                    .map {
                      case OperationResult.Written(_)           => RowOutcome.Written(entry): RowOutcome
                      case OperationResult.ConditionRejected(_) => RowOutcome.Rejected(entry): RowOutcome
                      case other =>
                        RowOutcome.Failed(
                          entry,
                          new IllegalStateException(s"unexpected result for a write: $other")
                        ): RowOutcome
                    }
                    .recover { case NonFatal(cause) => RowOutcome.Failed(entry, cause) }
                case Failure(cause) => Source.single(RowOutcome.Failed(entry, cause))
              }
          )
          .fold(Vector.empty[RowOutcome])(_ :+ _)
          .flatMapConcat { outcomes =>
            val rejected = outcomes.collect { case RowOutcome.Rejected(entry) => entry }
            Source(rejected)
              .flatMapMerge(batchWriteLimit, entry => classifyRejected(entry).map(entry -> _))
              .fold(Map.empty[RowKey, RejectedClass]) { case (classified, (entry, rejectedClass)) =>
                classified.updated(entry.key, rejectedClass)
              }
              .flatMapConcat { classified =>
                val settled = outcomes.map {
                  case RowOutcome.Written(entry)       => SettledRow.Written(entry)
                  case RowOutcome.Failed(entry, cause) => SettledRow.Failed(entry, cause)
                  case RowOutcome.Rejected(entry) =>
                    classified(entry.key) match {
                      case RejectedClass.AlreadyWritten        => SettledRow.AlreadyWritten(entry)
                      case RejectedClass.SameEvent             => SettledRow.SameEvent(entry)
                      case conflict: RejectedClass.KeyConflict => SettledRow.Conflicted(entry, conflict)
                    }
                }
                settle(settled) match {
                  case Right(count) => Source.single(count)
                  case Left((failureRoot, undo)) =>
                    undoWrites(undo).flatMapConcat { undoFailures =>
                      Source.failed(finalizeFailure(failureRoot, undoFailures))
                    }
                }
              }
          }
      }
    }
  }

  /** Decides a write from the settled outcome of every row (design (a-3b), settle S1 to S3). The write succeeds exactly
    * when every row is `Written` or `AlreadyWritten`. Otherwise the result is the failure root to report and the rows
    * to undo: the rows of this write that may be under their key, which are the `deleted = false` rows that are
    * `Written`, `AlreadyWritten`, `Failed` (a request that DynamoDB applied can still report a failure), or `Unread` (a
    * refused row whose key could not be read, which may hold the row of this write). A row whose key is known to hold
    * another row, or no row, is not undone, and a rewrite by a soft delete is never undone.
    *
    * The failure is a `DuplicateJournalEventsException` of every `SameEvent` row when there is one, else the
    * `KeyConflict` of the refused row with the lowest sequence number, else the cause of the `Failed` row with the
    * lowest sequence number. `finalizeFailure` attaches the causes of the other `Failed` rows, the failed reads of the
    * `Unread` rows, and any undo failures as suppressed exceptions; for an externally-owned failure cause, it wraps the
    * cause in a fresh exception when suppressed causes are present so reused exception instances are never mutated.
    */
  private def settle(settled: Vector[SettledRow]): Either[(JournalRowStore.FailureRoot, Vector[WriteEntry]), Long] = {
    val sameEvents = settled.collect { case SettledRow.SameEvent(entry) => entry }
    val conflicts  = settled.collect { case row @ SettledRow.Conflicted(_, _) => row }
    val failed     = settled.collect { case SettledRow.Failed(entry, cause) => entry -> cause }
    if (sameEvents.isEmpty && conflicts.isEmpty && failed.isEmpty) {
      Right(settled.size.toLong)
    } else {
      val otherCauses: Vector[Throwable] = failed.map(_._2) ++ conflicts.flatMap(_.conflict.readFailure)
      val failureRoot: JournalRowStore.FailureRoot =
        if (sameEvents.nonEmpty) {
          val duplicate = new DuplicateJournalEventsException(
            sameEvents.head.row.persistenceId.asString,
            sameEvents.map(_.row.sequenceNumber.value)
          )
          JournalRowStore.FailureRoot.Owned(duplicate, otherCauses)
        } else if (conflicts.nonEmpty) {
          val lowest = conflicts.minBy(_.entry.row.sequenceNumber.value)
          val failure = new JournalRowStoreException.KeyConflict(
            lowest.entry.row.persistenceId.asString,
            lowest.entry.row.sequenceNumber.value,
            lowest.conflict.conflictingPersistenceId,
            keyDescription(lowest.entry.key)
          )
          // `KeyConflict` fixes its cause to null, so the failure of a GetItem that could not read a key is attached
          // with `addSuppressed` instead (design (a-3b), S3).
          JournalRowStore.FailureRoot.Owned(failure, otherCauses)
        } else {
          val lowestCause = failed.minBy(_._1.row.sequenceNumber.value)._2
          JournalRowStore.FailureRoot.External(lowestCause, failed.map(_._2))
        }
      val undo = settled.collect {
        case SettledRow.Written(entry) if !entry.row.deleted        => entry
        case SettledRow.AlreadyWritten(entry) if !entry.row.deleted => entry
        case SettledRow.Failed(entry, _) if !entry.row.deleted      => entry
        case SettledRow.Conflicted(entry, conflict)
            if !entry.row.deleted && conflict.conflictingPersistenceId.isEmpty && conflict.readFailure.isDefined =>
          entry
      }
      Left(failureRoot -> undo)
    }
  }

  /** Builds the final failure to report after undo completes. Freshly-created store exceptions receive suppressed
    * causes directly. Externally-owned failure causes are never mutated: when there are no distinct suppressed causes
    * to attach, the original cause is returned unchanged; otherwise a fresh wrapper holds `cause` as its cause and
    * carries the suppressed failures.
    */
  private def finalizeFailure(
      failureRoot: JournalRowStore.FailureRoot,
      undoFailures: Vector[Throwable]
  ): Throwable =
    failureRoot match {
      case JournalRowStore.FailureRoot.Owned(error, otherCauses) =>
        distinctSuppressed(error, otherCauses ++ undoFailures).foreach(error.addSuppressed)
        error
      case JournalRowStore.FailureRoot.External(cause, otherCauses) =>
        val toAttach = distinctSuppressed(cause, otherCauses ++ undoFailures)
        if (toAttach.isEmpty) {
          cause
        } else {
          val wrapper = new JournalRowStore.WriteFailureWithSuppressed(cause)
          toAttach.foreach(wrapper.addSuppressed)
          wrapper
        }
    }

  /** Collects every distinct failure in `failures`, excluding `primary` itself and reference-equal duplicates while
    * preserving order: a failure cannot suppress itself, and the same instance can be the cause of more than one row
    * (design (a-3b), S3).
    */
  private def distinctSuppressed(primary: Throwable, failures: Seq[Throwable]): Vector[Throwable] = {
    val unique = scala.collection.mutable.ArrayBuffer.empty[Throwable]
    failures.foreach { failure =>
      if ((failure ne primary) && !unique.exists(_ eq failure)) {
        unique += failure
      }
    }
    unique.toVector
  }

  /** The condition of one PutItem of `writeRows`. A new event is written only into an empty key
    * (`attribute_not_exists(pkey)`, the condition of the JournalHead path), so a stale view of the highest sequence
    * number can no longer replace an event that is already stored. A rewrite by a soft delete keeps the condition it
    * has always had.
    */
  private def writeCondition(row: JournalRow): Condition =
    if (row.deleted) sameRowOrNone(row.persistenceId) else Condition.AttributeNotExists(schema.partitionKey)

  /** Classifies one refused row by the row under its key, read with a strongly consistent GetItem, which DynamoDB
    * answers itself even when the client goes through DAX. A row of another persistence id is a `KeyConflict`; a row
    * that carries the mark of this write counts as written; any other event of the same persistence id and sequence
    * number is a `SameEvent`; a key that holds no row any more, or whose row cannot be read, is a `KeyConflict` with no
    * other persistence id, and a failed read is never counted as written.
    */
  private def classifyRejected(entry: WriteEntry): Source[RejectedClass, NotUsed] =
    run(Operation.Get(schema.table, entry.key, consistentRead = true), readBackoffConfig)
      .map {
        case OperationResult.Item(Some(item)) =>
          val storedId      = item.get(schema.persistenceId).collect { case DdbValue.Str(value) => value }
          val storedSeq     = item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong }
          val storedDeleted = item.get(schema.deleted).collect { case DdbValue.Bool(value) => value }
          val storedToken   = item.get(schema.writeToken).collect { case DdbValue.Bin(value) => value }
          (storedId, storedSeq) match {
            case (Some(id), _) if id != entry.row.persistenceId.asString =>
              RejectedClass.KeyConflict(Some(id), None)
            case (Some(_), Some(seq)) if seq != entry.row.sequenceNumber.value =>
              RejectedClass.KeyConflict(Some(entry.row.persistenceId.asString), None)
            case (Some(_), Some(_))
                if storedDeleted.contains(false) && entry.writeToken.isDefined &&
                storedToken == entry.writeToken =>
              RejectedClass.AlreadyWritten
            case _ => RejectedClass.SameEvent
          }
        case OperationResult.Item(None) =>
          RejectedClass.KeyConflict(None, None)
        case other =>
          RejectedClass.KeyConflict(
            None,
            Some(new IllegalStateException(s"unexpected result for a read of a refused row: $other"))
          )
      }
      .recover { case NonFatal(failure) => RejectedClass.KeyConflict(None, Some(failure)) }

  private def keyDescription(key: RowKey): String =
    key.values.entries.map { case (name, value) => s"${name.value}=$value" }.mkString(", ")

  /** Deletes the new events of a write that failed, so the failed write leaves no part of itself: a restarted actor
    * must not replay the later events of a `persistAll` without the event that was refused. A row is deleted only while
    * it still carries the mark of this write (`write-token`), so a row of another write is never deleted. A rewrite of
    * an existing event, such as a soft delete (`deleted = true`), is not undone, because deleting it would delete the
    * event.
    *
    * Every DeleteItem is collected as a value, as the PutItems are, so one failed DeleteItem cannot cancel the others
    * and the write does not complete while a DeleteItem of it is still unanswered (J1 (iii)). The result is the
    * failures of the DeleteItems, which the caller suppresses in the failure of the write itself, so an undo failure
    * never hides the reason the write failed.
    */
  private def undoWrites(written: Vector[WriteEntry]): Source[Vector[Throwable], NotUsed] =
    Source(
      written
        .filterNot(_.row.deleted)
        .flatMap(entry => entry.writeToken.map(token => entry -> token))
    )
      .flatMapMerge(
        batchWriteLimit,
        { case (entry, token) =>
          run(Operation.Delete(schema.table, entry.key, Some(undoCondition(token))), writeBackoffConfig)
            .map(_ => Option.empty[Throwable])
            .recover { case NonFatal(cause) => Some(cause) }
        }
      )
      .fold(Vector.empty[Throwable]) { case (failures, failure) => failures ++ failure.toVector }

  /** The condition of one DeleteItem of the undo: the row still carries the mark of this write and is still the new
    * event of this write (`deleted = false`). A soft delete that rewrote the row in place keeps the mark but sets
    * `deleted = true`; that row is the deleted event, not the new event of this write, and the condition keeps it.
    * Every row that reaches the undo carries a mark: `writeRows` marks every new event, and a rewrite by a soft delete,
    * which carries no mark, is never undone.
    */
  private def undoCondition(token: Vector[Byte]): Condition =
    Condition.And(
      Condition.Compare(Operand.Column(schema.writeToken), CompareOp.Eq, Operand.Literal(DdbValue.Bin(token))),
      Condition.Compare(Operand.Column(schema.deleted), CompareOp.Eq, Operand.Literal(DdbValue.Bool(false)))
    )

  private def sameSequenceNr(sequenceNumber: SequenceNumber): Condition =
    Condition.Compare(
      Operand.Column(schema.sequenceNr),
      CompareOp.Eq,
      Operand.Literal(DdbValue.Num(BigDecimal(sequenceNumber.value)))
    )

  /** Deletes the rows, each with its own conditional DeleteItem, at most `batchWriteLimit` at a time. A key that holds
    * the row of another persistence id is left as it is, because that row is not the event to delete. The copies that
    * releases up to 1.3.0 stored under another key are deleted too (see `deleteLegacyRows`).
    */
  def delete(keys: Seq[PersistenceIdWithSeqNr]): Source[Long, NotUsed] =
    deleteRows(keys).flatMapConcat(count => deleteLegacyRows(keys).map(_ => count))

  private def deleteRows(keys: Seq[PersistenceIdWithSeqNr]): Source[Long, NotUsed] = {
    if (keys.isEmpty) {
      Source.single(0L)
    } else {
      Source(keys.toVector)
        .flatMapMerge(
          batchWriteLimit,
          key =>
            run(
              Operation.Delete(
                schema.table,
                keyOf(key.persistenceId, key.sequenceNumber),
                Some(sameRowOrNone(key.persistenceId))
              ),
              writeBackoffConfig
            ).map {
              case OperationResult.ConditionRejected(_) => 0L
              case other                                => expectWritten(other)
            }
        )
        .fold(0L)(_ + _)
    }
  }

  /** Deletes the rows that releases up to 1.3.0 stored under a key that differs from the current one (issue #1009).
    * Such a key can hold the row of another persistence id that shared it, so a row is deleted only while it is the
    * event of the same persistence id and sequence number. A key that holds no such row is left as it is. An id whose
    * key did not change sends no request here.
    */
  private def deleteLegacyRows(keys: Seq[PersistenceIdWithSeqNr]): Source[Unit, NotUsed] = {
    val legacyKeys = keys.flatMap(key => legacyKeyOf(key.persistenceId, key.sequenceNumber).map(key -> _)).toVector
    if (legacyKeys.isEmpty) {
      Source.single(())
    } else {
      Source(legacyKeys)
        .flatMapMerge(
          batchWriteLimit,
          { case (key, legacyKey) =>
            run(
              Operation.Delete(schema.table, legacyKey, Some(sameEvent(key.persistenceId, key.sequenceNumber))),
              writeBackoffConfig
            ).map {
              case OperationResult.Written(_) | OperationResult.ConditionRejected(_) => ()
              case other => throw new IllegalStateException(s"unexpected result for a delete: $other")
            }
          }
        )
        .fold(())((_, _) => ())
    }
  }

  /** The row is the event `sequenceNumber` of `persistenceId`. */
  private def sameEvent(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): Condition =
    Condition.And(samePersistenceId(persistenceId), sameSequenceNr(sequenceNumber))

  /** The key holds no row, or a row of `persistenceId`. */
  private def sameRowOrNone(persistenceId: PersistenceId): Condition =
    Condition.Or(Condition.AttributeNotExists(schema.partitionKey), samePersistenceId(persistenceId))

  private def samePersistenceId(persistenceId: PersistenceId): Condition =
    Condition.Compare(
      Operand.Column(schema.persistenceId),
      CompareOp.Eq,
      Operand.Literal(DdbValue.Str(persistenceId.asString))
    )

  /** Rewrites one journal row. With `head.enabled`, the JournalHead event of the same sequence number is rewritten in
    * the same transaction, so the journal and the head stream cannot disagree about the event.
    */
  def update(row: JournalRow): Source[Unit, NotUsed] =
    headTable match {
      case None       => updateRow(row)
      case Some(head) => updateRowAndHead(head, row)
    }

  /** Rewrites the journal row under the condition that it exists and is not deleted, so an update cannot create a
    * missing row or bring a soft deleted one back. A row that is missing or deleted is refused with
    * `JournalHeadRowUpdateRejectedException`, the same failure that `head.enabled` gives. When the condition failed but
    * the row is there and not deleted, a concurrent writer changed it while it was checked, and the update is sent
    * again. After `UpdateAttempts` attempts the failure is `JournalHeadConcurrentUpdateException`.
    *
    * The update goes to the current key first. When that key holds no row of the event, and releases up to 1.3.0 stored
    * the event under another key (see `legacyKeyOf`), the update goes to that key, so an id whose rows are under the
    * current key sends no extra request.
    */
  private def updateRow(row: JournalRow): Source[Unit, NotUsed] =
    updateRowAttempt(row, keyOf(row.persistenceId, row.sequenceNumber), 1)

  private def updateRowAttempt(row: JournalRow, key: RowKey, attempt: Int): Source[Unit, NotUsed] = {
    val persistenceId = row.persistenceId.asString
    val sequenceNr    = row.sequenceNumber.value
    run(
      Operation.Update(
        schema.table,
        key,
        rowContentUpdates(row) :+ AttributeUpdate.Set(schema.deleted, DdbValue.Bool(row.deleted)),
        Some(updatableRowCondition(row, key))
      ),
      writeBackoffConfig
    ).flatMapConcat {
      case OperationResult.Written(_) =>
        Source.single(())
      case OperationResult.ConditionRejected(_) =>
        rowStateAt(row, key).flatMapConcat {
          case (storedKey, Some(false)) if storedKey != key =>
            updateRowAttempt(row, storedKey, attempt)
          case (_, None) =>
            Source.failed(
              new JournalHeadRowUpdateRejectedException(
                persistenceId,
                sequenceNr,
                JournalRowUpdateRejection.RowDoesNotExist
              )
            )
          case (_, Some(true)) =>
            Source.failed(
              new JournalHeadRowUpdateRejectedException(persistenceId, sequenceNr, JournalRowUpdateRejection.RowDeleted)
            )
          case (_, Some(false)) if attempt < UpdateAttempts =>
            updateRowAttempt(row, key, attempt + 1)
          case (_, Some(false)) =>
            Source.failed(
              new JournalHeadConcurrentUpdateException(
                persistenceId,
                sequenceNr,
                UpdateAttempts,
                "the journal row changed while it was checked"
              )
            )
        }
      case other =>
        Source.failed(
          new IllegalStateException(s"persistenceId=[$persistenceId]: unexpected result for a row update: $other")
        )
    }
  }

  /** The journal row under `key` exists, is a row of the persistence id of `row`, and is not soft deleted. Another
    * persistence id can resolve to the same key (issue #1009), and its row must not be changed. Under a key of a
    * release up to 1.3.0 the row must also be the event of `row`.
    */
  private def updatableRowCondition(row: JournalRow, key: RowKey): Condition = {
    val updatable = Condition.And(
      Condition.And(Condition.AttributeExists(schema.partitionKey), samePersistenceId(row.persistenceId)),
      Condition.Not(
        Condition.Compare(Operand.Column(schema.deleted), CompareOp.Eq, Operand.Literal(DdbValue.Bool(true)))
      )
    )
    if (key == keyOf(row.persistenceId, row.sequenceNumber)) updatable
    else Condition.And(updatable, sameSequenceNr(row.sequenceNumber))
  }

  private def rowContentUpdates(row: JournalRow): Vector[AttributeUpdate] =
    Vector(
      AttributeUpdate.Set(schema.message, DdbValue.Bin(row.message.toVector)),
      AttributeUpdate.Set(schema.ordering, DdbValue.Num(BigDecimal(row.ordering)))
    ) ++ row.tags.map(tag => AttributeUpdate.Set(schema.tags, DdbValue.Str(tag))).toVector

  /** The head keeps only the events of its latest write, so an event outside that write cannot be changed there. The
    * update is refused for such an event, because the head stream has already delivered it.
    *
    * The head is read, replaced with the new event and a revision one higher, and written back under the condition that
    * its `sequence-nr` and `revision` are still the ones that were read. A concurrent write or update fails that
    * condition, and the whole read and write is tried again against the new head. A transaction conflict or throttling
    * is tried again after a backoff. When the attempts are used up the failure is
    * `JournalHeadConcurrentUpdateException`, which the caller can retry. The journal row keeps its `deleted` flag and
    * is not updated when it is missing or deleted, so an update cannot bring a soft deleted event back.
    */
  private def updateRowAndHead(head: HeadTable, row: JournalRow): Source[Unit, NotUsed] = {
    val key = keyOf(row.persistenceId, row.sequenceNumber)
    legacyKeyOf(row.persistenceId, row.sequenceNumber) match {
      // The size of the row depends on its key. When the current key and the key of a release up to 1.3.0 disagree
      // about the limit, the row is located first, and the size is checked with the key it is stored under.
      case Some(legacyKey)
          if rowTooLarge(row, key, countWriteToken = true).isDefined != rowTooLarge(
            row,
            legacyKey,
            countWriteToken = true
          ).isDefined =>
        rowStateAt(row, key).flatMapConcat { case (storedKey, _) => checkedUpdate(head, row, storedKey) }
      case _ => checkedUpdate(head, row, key)
    }
  }

  private def checkedUpdate(head: HeadTable, row: JournalRow, key: RowKey): Source[Unit, NotUsed] =
    rowTooLarge(row, key, countWriteToken = true) match {
      case None => updateAttempt(head, row, key, 1, None)
      case Some(_) =>
        storedRowTokenAt(row, key).flatMapConcat { case (storedKey, storedHasToken) =>
          rowTooLarge(row, storedKey, countWriteToken = storedHasToken) match {
            case Some(tooLarge) => Source.failed(tooLarge.toJournalHeadException)
            case None           => updateAttempt(head, row, storedKey, 1, None)
          }
        }
    }

  /** The rejection when the journal row of `row` under `key` exceeds the DynamoDB item limit. */
  private def rowTooLarge(
      row: JournalRow,
      key: RowKey,
      countWriteToken: Boolean
  ): Option[WriteRejection.JournalRowTooLarge] = {
    def keyPart(name: AttributeName): String =
      key.values.get(name).collect { case DdbValue.Str(value) => value }.getOrElse("")
    val pk = keyPart(schema.partitionKey)
    val sk = keyPart(schema.sortKey)
    val size =
      if (key.table == schema.table && PersistenceIdKeyParts.fitsDynamoDB(pk, sk)) {
        val partitionKey = PartitionKey(pk)
        val sortKey      = SortKey(sk)
        if (countWriteToken) JournalRowSize.withWriteToken(row, journalColumns, partitionKey, sortKey)
        else JournalRowSize.withoutWriteToken(row, journalColumns, partitionKey, sortKey)
      } else {
        // Internal keys outside the journal schema keep the original size arithmetic, including absent columns.
        if (countWriteToken) DynamoDBItemSizeCalculator.journalItemSize(row, journalColumns, pk, sk)
        else DynamoDBItemSizeCalculator.journalItemSizeWithoutWriteToken(row, journalColumns, pk, sk)
      }
    if (size > JournalHeadLimits.MaxItemSizeBytes)
      Some(
        WriteRejection.JournalRowTooLarge(
          row.persistenceId.asString,
          row.sequenceNumber.value,
          size,
          JournalHeadLimits.MaxItemSizeBytes
        )
      )
    else None
  }

  private def updateAttempt(
      head: HeadTable,
      row: JournalRow,
      key: RowKey,
      attempt: Int,
      previous: Option[ObservedHead]
  ): Source[Unit, NotUsed] = {
    val persistenceId = row.persistenceId.asString
    val sequenceNr    = row.sequenceNumber.value
    def illegalState(detail: String): Source[Unit, NotUsed] =
      Source.failed(
        new IllegalStateException(
          s"persistenceId=[$persistenceId]: cannot update the event at sequence number $sequenceNr because $detail"
        )
      )
    readHead(head, row.persistenceId).flatMapConcat {
      case None =>
        Source.failed(new JournalHeadMissingException(persistenceId, sequenceNr))
      case Some(item) =>
        ObservedHead.parse(item, head.names) match {
          case Left(detail) =>
            illegalState(s"the JournalHead item is malformed: $detail")
          case Right(observed) if previous.exists(observed.isBehind) =>
            illegalState(
              s"the JournalHead item went backwards from (${previous.get.sequenceNr.value}, ${previous.get.revisionOrZero.value}) to (${observed.sequenceNr.value}, ${observed.revisionOrZero.value})"
            )
          case Right(observed) =>
            replaceHeadEvent(head, observed, row) match {
              case Left(failure) =>
                Source.failed(failure)
              case Right((headCondition, newHeadItem)) =>
                def again(reason: String, delayed: Boolean): Source[Unit, NotUsed] =
                  if (attempt < UpdateAttempts) {
                    val next = updateAttempt(head, row, key, attempt + 1, Some(observed))
                    if (delayed && writeBackoffConfig.enabled)
                      Source.single(()).initialDelay(backoffDelay(attempt)).flatMapConcat(_ => next)
                    else next
                  } else {
                    Source.failed(
                      new JournalHeadConcurrentUpdateException(persistenceId, sequenceNr, UpdateAttempts, reason)
                    )
                  }
                run(updateTransaction(head, row, key, newHeadItem, headCondition), writeBackoffConfig).flatMapConcat {
                  case OperationResult.TransactionCommitted(_) =>
                    Source.single(())
                  case OperationResult.TransactionRejected(reasons) =>
                    UpdateCancellation.classify(reasons) match {
                      case UpdateCancellation.HeadChanged =>
                        again("the JournalHead item was changed by another write or update", delayed = false)
                      case UpdateCancellation.Contended(code) =>
                        again(s"DynamoDB reported $code", delayed = true)
                      case UpdateCancellation.RowConditionFailed =>
                        rowStateAt(row, key).flatMapConcat {
                          case (storedKey, Some(false)) if storedKey != key =>
                            updateAttempt(head, row, storedKey, attempt, Some(observed))
                          case (_, None) =>
                            Source.failed(
                              new JournalHeadRowUpdateRejectedException(
                                persistenceId,
                                sequenceNr,
                                JournalRowUpdateRejection.RowDoesNotExist
                              )
                            )
                          case (_, Some(true)) =>
                            Source.failed(
                              new JournalHeadRowUpdateRejectedException(
                                persistenceId,
                                sequenceNr,
                                JournalRowUpdateRejection.RowDeleted
                              )
                            )
                          case (_, Some(false)) =>
                            again("the journal row changed while it was checked", delayed = false)
                        }
                      case UpdateCancellation.Unknown(unknown) =>
                        illegalState(
                          s"DynamoDB cancelled the transaction for a reason that is not handled: ${unknown.mkString(", ")}"
                        )
                    }
                  case other =>
                    illegalState(s"the transactional write returned an unexpected result: $other")
                }
            }
        }
    }
  }

  private def updateTransaction(
      head: HeadTable,
      row: JournalRow,
      key: RowKey,
      newHeadItem: AttributeMap,
      headCondition: Condition
  ): Operation.TransactWrite =
    Operation.TransactWrite(
      Vector(
        TransactItem.Update(
          schema.table,
          key,
          rowContentUpdates(row),
          Some(updatableRowCondition(row, key))
        ),
        TransactItem.Put(head.spec.table, newHeadItem, Some(headCondition))
      )
    )

  /** The key that holds the event of `row` and the `deleted` flag of that row, after an update under `key` was refused.
    * When `key` holds no row of the event, the key of a release up to 1.3.0 is read (see `legacyKeyOf`). The flag is
    * none when neither key holds the event.
    */
  private def rowStateAt(row: JournalRow, key: RowKey): Source[(RowKey, Option[Boolean]), NotUsed] =
    readRowState(key, row).flatMapConcat {
      case None if key == keyOf(row.persistenceId, row.sequenceNumber) =>
        legacyKeyOf(row.persistenceId, row.sequenceNumber) match {
          case None => Source.single(key -> None)
          case Some(legacyKey) =>
            readRowState(legacyKey, row).map(state => if (state.isDefined) legacyKey -> state else key -> None)
        }
      case state => Source.single(key -> state)
    }

  /** The `deleted` flag of the row under `key`, or none when `key` holds no row of the event of `row`: no row, or a row
    * of another persistence id or sequence number.
    */
  private def readRowState(key: RowKey, row: JournalRow): Source[Option[Boolean], NotUsed] =
    readStoredRow(key, row).map(_.map(_.get(schema.deleted).contains(DdbValue.Bool(true))))

  private def storedRowTokenAt(row: JournalRow, key: RowKey): Source[(RowKey, Boolean), NotUsed] =
    readStoredRow(key, row).flatMapConcat {
      case Some(item) => Source.single(key -> item.contains(schema.writeToken))
      case None if key == keyOf(row.persistenceId, row.sequenceNumber) =>
        legacyKeyOf(row.persistenceId, row.sequenceNumber) match {
          case None => Source.single(key -> false)
          case Some(legacyKey) =>
            readStoredRow(legacyKey, row).map(item => legacyKey -> item.exists(_.contains(schema.writeToken)))
        }
      case None => Source.single(key -> false)
    }

  private def readStoredRow(key: RowKey, row: JournalRow): Source[Option[AttributeMap], NotUsed] =
    run(Operation.Get(schema.table, key, consistentRead = true), readBackoffConfig).map {
      case OperationResult.Item(item) =>
        item.filter(values =>
          values.get(schema.persistenceId).contains(DdbValue.Str(row.persistenceId.asString)) &&
          values.get(schema.sequenceNr).contains(DdbValue.Num(BigDecimal(row.sequenceNumber.value)))
        )
      case other => throw new IllegalStateException(s"unexpected result for a journal row read: $other")
    }

  private def backoffDelay(attempt: Int): FiniteDuration = Backoff.backoffDelay(writeBackoffConfig, attempt)

  /** The condition that the head is still the one that was read, and the head item with the event of the row replaced
    * and its revision raised by one.
    */
  private def replaceHeadEvent(
      head: HeadTable,
      observed: ObservedHead,
      row: JournalRow
  ): Either[Throwable, (Condition, AttributeMap)] = {
    val persistenceId = row.persistenceId.asString
    val target        = row.sequenceNumber
    if (!observed.events.exists(_.sequenceNr == target)) {
      Left(new JournalHeadAsyncUpdateEventUnsupportedException(persistenceId, row.sequenceNumber.value))
    } else if (observed.revisionOrZero == Revision.MaxValue) {
      Left(
        new IllegalStateException(
          s"persistenceId=[$persistenceId]: cannot update the event at sequence number ${target.value} because the JournalHead revision has reached ${Revision.MaxValue.value}"
        )
      )
    } else {
      val replaced = observed.events.map(event =>
        if (event.sequenceNr == target) event.withMessage(head.names.eventMessage, row.message.toVector) else event
      )
      val newRevision = Revision(observed.revisionOrZero.value + 1L)
      val headRow = JournalHeadRow(
        row.persistenceId,
        observed.sequenceNr,
        replaced.map(event => JournalHeadEvent(event.sequenceNr, event.message.toArray))
      )
      val headSize = DynamoDBItemSizeCalculator.journalHeadItemSize(headRow, head.columns) +
        DynamoDBItemSizeCalculator.stringSize(head.revision.value) +
        DynamoDBItemSizeCalculator.numberSize(newRevision.value)
      if (headSize > JournalHeadLimits.MaxItemSizeBytes) {
        Left(
          WriteRejection
            .HeadItemTooLarge(persistenceId, headSize, JournalHeadLimits.MaxItemSizeBytes).toJournalHeadException
        )
      } else {
        val unchanged = Condition.And(
          Condition.Compare(
            Operand.Column(head.sequenceNr),
            CompareOp.Eq,
            Operand.Literal(DdbValue.Num(BigDecimal(observed.sequenceNr.value)))
          ),
          observed.revision.fold[Condition](Condition.AttributeNotExists(head.revision))(revision =>
            Condition.Compare(
              Operand.Column(head.revision),
              CompareOp.Eq,
              Operand.Literal(DdbValue.Num(BigDecimal(revision.value)))
            )
          )
        )
        Right(
          (
            unchanged,
            observed.item
              .updated(head.events, DdbValue.L(replaced.map(_.toValue)))
              .updated(head.revision, DdbValue.Num(BigDecimal(newRevision.value)))
          )
        )
      }
    }
  }

  private def readHead(head: HeadTable, persistenceId: PersistenceId): Source[Option[AttributeMap], NotUsed] =
    head.spec.keyOf(
      AttributeMap.of(head.persistenceId -> DdbValue.Str(persistenceId.asString))
    ) match {
      case Left(error) =>
        Source.failed(new IllegalArgumentException(s"cannot build the JournalHead row key: $error"))
      case Right(key) =>
        run(Operation.Get(head.spec.table, key, consistentRead = true), readBackoffConfig).map {
          case OperationResult.Item(item) => item
          case other => throw new IllegalStateException(s"unexpected result for a head read: $other")
        }
    }

  def headSequenceNr(persistenceId: PersistenceId): Source[Option[Long], NotUsed] =
    headTable match {
      case None =>
        Source.single(None)
      case Some(head) =>
        readHead(head, persistenceId).map(
          _.flatMap(_.get(head.sequenceNr).collect { case DdbValue.Num(value) => value.toLong })
        )
    }

  private def readQuery(
      persistenceId: PersistenceId,
      fromSequenceNr: Option[SequenceNumber],
      toSequenceNr: SequenceNumber,
      deleted: Option[Boolean]
  ): Operation.Query = {
    val upperBound = DdbValue.Num(BigDecimal(toSequenceNr.value))
    val rangeKey = fromSequenceNr match {
      case Some(from) =>
        schema.sequenceNr -> (SortKeyCondition.Between(
          DdbValue.Num(BigDecimal(from.value)),
          upperBound
        ): SortKeyCondition)
      case None =>
        schema.sequenceNr -> (SortKeyCondition.Le(upperBound): SortKeyCondition)
    }
    Operation.Query(
      table = schema.table,
      index = Some(schema.journalRowsIndex),
      hashKey = schema.persistenceId -> DdbValue.Str(persistenceId.asString),
      rangeKey = Some(rangeKey),
      filter = deletedFilter(deleted),
      limit = Some(queryBatchSize),
      consistentRead = consistentRead
    )
  }

  private def deletedFilter(deleted: Option[Boolean]): Option[Condition] =
    deleted.map { flag =>
      Condition.Compare(
        Operand.Column(schema.deleted),
        CompareOp.Eq,
        Operand.Literal(DdbValue.Bool(flag))
      )
    }

  private def queryPages(query: Operation.Query, max: Option[Long]): Source[AttributeMap, NotUsed] =
    Source.fromGraph(new QueryPagesStage(query, max))

  /** Supplies the items of one paginated query. One page is requested at a time and the page buffer is dropped before
    * the next request is sent, so consuming a page never keeps that page, or any earlier page, reachable through a
    * chain of nested sources while the traversal continues (the traversal decision of PR #1077). The range, the
    * continuation key, empty pages and the limit keep the behaviour of one request per page, and a result of any other
    * kind fails the traversal. The stage owns the request it has in flight, retries included: when the stage stops, for
    * any reason, it shuts that request down, so a failure that arrives afterwards cannot start another attempt.
    */
  private final class QueryPagesStage(query: Operation.Query, max: Option[Long])
      extends GraphStage[SourceShape[AttributeMap]] {
    private val out: Outlet[AttributeMap]         = Outlet("queryPages")
    override val shape: SourceShape[AttributeMap] = SourceShape(out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) {
        private var nextKey: Option[AttributeMap]           = None
        private var remaining: Option[Long]                 = max
        private var page: Vector[AttributeMap]              = Vector.empty
        private var pageIndex: Int                          = 0
        private var lastPageSeen: Boolean                   = false
        private var requestInFlight: Boolean                = false
        private var requestSwitch: Option[UniqueKillSwitch] = None

        private val pageArrived = getAsyncCallback[Try[OperationResult]] {
          case Success(OperationResult.Items(values, lastEvaluatedKey)) =>
            requestInFlight = false
            requestSwitch = None
            val limited = remaining match {
              case None        => values
              case Some(limit) => values.take(math.min(limit, Int.MaxValue.toLong).toInt)
            }
            val continue = lastEvaluatedKey.nonEmpty && remaining.forall(_ > values.size)
            remaining = remaining.map(_ - limited.size)
            nextKey = if (continue) lastEvaluatedKey else None
            lastPageSeen = !continue
            page = limited
            pageIndex = 0
            pump()
          case Success(other) =>
            requestSwitch = None
            failStage(new IllegalStateException(s"unexpected result for a query: $other"))
          case Failure(failure) =>
            requestSwitch = None
            failStage(failure)
        }

        private def pump(): Unit =
          if (isAvailable(out)) {
            if (pageIndex < page.size) {
              val item = page(pageIndex)
              pageIndex += 1
              if (pageIndex == page.size) page = Vector.empty
              push(out, item)
            } else if (lastPageSeen) {
              completeStage()
            } else if (!requestInFlight) {
              requestInFlight = true
              page = Vector.empty
              pageIndex = 0
              val request = nextKey.fold(query)(key => query.copy(exclusiveStartKey = Some(key)))
              val (switch, pageArrivedFuture) = run(request, readBackoffConfig)
                .viaMat(KillSwitches.single)(Keep.right)
                .toMat(Sink.head)(Keep.both)
                .run()(materializer)
              requestSwitch = Some(switch)
              pageArrivedFuture.onComplete(pageArrived.invoke)(materializer.executionContext)
            }
          }

        override def postStop(): Unit = {
          requestSwitch.foreach(_.shutdown())
          requestSwitch = None
        }

        setHandler(
          out,
          new OutHandler {
            override def onPull(): Unit = pump()
          }
        )
      }
  }

  private def keyOf(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): RowKey =
    keyCodec.keyOf(persistenceId, sequenceNumber, partitionKeyResolver, sortKeyResolver) match {
      case Right(key)  => key
      case Left(error) => throw new IllegalArgumentException(s"cannot build the journal row key: $error")
    }

  private def legacyKeyOf(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): Option[RowKey] =
    keyCodec.legacyKeyOf(persistenceId, sequenceNumber, partitionKeyResolver, sortKeyResolver)

  private def decodeOrThrow(values: AttributeMap): JournalRow =
    rowCodec.decode(values) match {
      case Right(row)  => row
      case Left(error) => throw new IllegalArgumentException(s"cannot decode a journal row: $error")
    }

  private def expectWritten(result: OperationResult): Long =
    result match {
      case OperationResult.Written(count) => count.toLong
      case other                          => throw new IllegalStateException(s"unexpected result for a write: $other")
    }

  /** With `write-backoff` enabled the operation restarts after any failure, at most `max-restarts` times in total
    * however long each attempt takes.
    *
    * An adapter can throw before it returns a Source, as an SDK client can before it returns its future. The `Try` sits
    * inside the factory, so such a throw is one failed attempt of the operation: with the backoff the operation is sent
    * again, and without it the caller collects the throw as the failure of this one request, instead of the throw
    * escaping the function that built the Source and failing the whole stage.
    */
  private def run(operation: Operation, backoffConfig: BackoffConfig): Source[OperationResult, NotUsed] = {
    val selected = operation match {
      case _: Operation.Query => queryAdapter.getOrElse(adapter)
      case _                  => adapter
    }
    def source: Source[OperationResult, NotUsed] =
      Try(selected.run(operation)).fold(failure => Source.failed(failure), identity)
    if (backoffConfig.enabled) {
      RestartSource.onFailuresWithBackoff(Backoff.restartSettings(backoffConfig))(() => source)
    } else {
      source
    }
  }

  private final class HeadTable(
      val spec: TableSpec,
      val persistenceId: AttributeName,
      val sequenceNr: AttributeName,
      val events: AttributeName,
      val revision: AttributeName,
      val eventSequenceNr: String,
      val eventMessage: String,
      val columns: JournalHeadColumnsDefConfig
  ) {
    val names: ObservedHead.Names = ObservedHead.Names(sequenceNr, events, revision, eventSequenceNr, eventMessage)
  }
}

object JournalRowStore {

  private sealed trait FailureRoot {
    def suppressed: Vector[Throwable]
  }

  private object FailureRoot {
    final case class Owned(error: Throwable, suppressed: Vector[Throwable]) extends FailureRoot
    final case class External(cause: Throwable, suppressed: Vector[Throwable]) extends FailureRoot
  }

  private final class WriteFailureWithSuppressed(cause: Throwable)
      extends RuntimeException(
        s"journal write failed: ${Option(cause.getMessage).getOrElse(cause.getClass.getName)}",
        cause
      )

  /** The number of rejected rounds that keeping the highest tombstone and deleting its copies may use before the delete
    * fails (design 5.8, rule M11.5 of PPD 2.0.0).
    */
  private val MaxTombstoneRejections: Int = 3

  def fromPluginContext(pluginContext: JournalPluginContext, adapter: DdbClientAdapter): JournalRowStore = {
    val config = pluginContext.pluginConfig
    new JournalRowStore(
      schema = JournalSchema.fromPluginConfig(config),
      partitionKeyResolver = pluginContext.partitionKeyResolver,
      sortKeyResolver = pluginContext.sortKeyResolver,
      adapter = adapter,
      queryBatchSize = config.queryBatchSize,
      consistentRead = config.consistentRead,
      batchWriteLimit = config.clientConfig.batchWriteItemLimit,
      readBackoffConfig = config.readBackoffConfig,
      writeBackoffConfig = config.writeBackoffConfig,
      headConfig = Some(config.headConfig)
    )
  }
}
