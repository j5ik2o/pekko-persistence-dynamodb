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
import org.apache.pekko.stream.scaladsl.Source
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{ ClientVariant, RowKey }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }

/** Strongly consistent classification of one sequence number for `deleteMessages` gap/tail discovery (#1070).
  *
  * Unlike `StrongRowState` (used by replay, which collapses soft-deleted rows into `Absent`), delete discovery must
  * distinguish live rows, body-carrying soft-deleted rows, empty tombstones, and absence so that hard deletes preserve
  * body-carrying soft rows (PR #1077 H8) and soft deletes only mark live rows.
  */
private[dynamodb] sealed trait DeleteStrongRowResult

private[dynamodb] object DeleteStrongRowResult {

  /** Neither the current key nor any derivable legacy key holds a row for `(persistenceId, sequenceNumber)`. */
  case object Absent extends DeleteStrongRowResult

  /** One or more keys hold a row for `(persistenceId, sequenceNumber)`. All matching decoded rows and physical keys are
    * returned.
    */
  final case class Present(rows: Vector[(JournalRow, RowKey)]) extends DeleteStrongRowResult

  /** At least one key could not be read or classified (e.g., throttling, network failure, or corrupt item). Never
    * treated as `Absent`.
    */
  final case class Unknown(cause: Option[Throwable]) extends DeleteStrongRowResult
}

private[dynamodb] final case class DeleteStrongRowBatchResult(
    results: Vector[(Long, DeleteStrongRowResult)],
    processedKeys: Set[RowKey]
)

/** One bounded BatchGetItem round over at most 50 sequence numbers, hence at most 100 current and legacy keys. */
private[dynamodb] trait DeleteStrongRowBatchReads {

  private[dynamodb] def readRowsForDeleteStrongly(
      persistenceId: PersistenceId,
      sequenceNumbers: Vector[SequenceNumber]
  ): Source[DeleteStrongRowBatchResult, NotUsed]
}

private[dynamodb] object DeleteStrongRowBatchReads {
  val MaxSequenceNumbers: Int = 50
}

/** Internal capability for strongly consistent base-table discovery during `deleteMessages` (#1070). Only the standard
  * drivers of pekko-persistence-dynamodb implement it; public driver traits gain no method.
  */
private[dynamodb] trait DeleteStrongRowReads {

  private[dynamodb] def readRowForDeleteStrongly(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber
  ): Source[DeleteStrongRowResult, NotUsed]

  /** Highest sequence number visible in the journal rows index up to `toSequenceNr` regardless of `deleted` flag
    * (1-item reverse GSI query).
    */
  private[dynamodb] def highestSequenceNrUpTo(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber
  ): Source[Option[Long], NotUsed]

  /** Sequence numbers visible in the journal rows index as deleted (`deleted = true`) across every derivable base-table
    * key within `[fromSequenceNr, toSequenceNr]`, so soft-delete discovery does not spend strong-read budget
    * re-checking rows already confirmed deleted on every derivable key in the GSI.
    */
  private[dynamodb] def getDeletedSequenceNumbersInRange(
      persistenceId: PersistenceId,
      fromSequenceNr: SequenceNumber,
      toSequenceNr: SequenceNumber
  ): Source[Set[Long], NotUsed]
}

private[dynamodb] object DeleteStrongRowReads {

  private val registry: java.util.Map[JournalRowWriteDriver, DeleteStrongRowReads] =
    java.util.Collections.synchronizedMap(new java.util.WeakHashMap[JournalRowWriteDriver, DeleteStrongRowReads]())

  def register(driver: JournalRowWriteDriver, capability: DeleteStrongRowReads): Unit = {
    registry.put(driver, capability)
    ()
  }

  def unregister(driver: JournalRowWriteDriver): Unit = {
    registry.remove(driver)
    ()
  }

  def lookup(driver: JournalRowWriteDriver): Option[DeleteStrongRowReads] =
    driver match {
      case cap: DeleteStrongRowReads => Some(cap)
      case other                     => Option(registry.get(other))
    }

  def startupWarning(pluginConfig: JournalPluginConfig, driver: JournalRowWriteDriver): Option[String] =
    if (pluginConfig.journalRowDriverWrapperClassName.isDefined) {
      None
    } else {
      lookup(driver) match {
        case Some(_) => None
        case None =>
          val factoryKey = pluginConfig.clientVariant match {
            case ClientVariant.V1    => "v1-journal-row-write-driver-factory-class-name"
            case ClientVariant.V1Dax => "v1-dax-journal-row-write-driver-factory-class-name"
            case ClientVariant.V2    => "v2-journal-row-write-driver-factory-class-name"
            case ClientVariant.V2Dax => "v2-dax-journal-row-write-driver-factory-class-name"
          }
          Some(
            s"the journal row driver ${driver.getClass.getName} made by $factoryKey does not implement strongly " +
            "consistent delete lag checks (#1070); deleteMessages will rely on the eventually consistent index only."
          )
      }
    }
}
