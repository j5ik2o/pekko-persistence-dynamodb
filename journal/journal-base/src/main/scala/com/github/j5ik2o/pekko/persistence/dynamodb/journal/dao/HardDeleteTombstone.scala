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
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }

/** The classification of one journal row that a hard delete works on, together with the key of the base table that the
  * journal rows index returned for it: the key, the sequence number, whether the row is soft deleted and whether it
  * still carries the event body. The body itself is not part of the record: a traversal classifies each row as it is
  * consumed and drops it, so the rows of every page are not accumulated with their decoded bodies (the traversal
  * decision of PR #1077).
  */
private[dynamodb] final case class KeyedJournalRow(
    key: RowKey,
    sequenceNumber: SequenceNumber,
    deleted: Boolean,
    carriesBody: Boolean
)

/** The capability of keeping the highest sequence number of a persistence id when every event of it is hard deleted, by
  * leaving the last deleted row as an empty tombstone (design 5.8 of PPD 2.0.0). Only the drivers of
  * pekko-persistence-dynamodb implement it; the public driver traits gain no method.
  *
  * The capability has three parts: (i) reading the rows to delete together with the base table keys that the index
  * returned for them, (ii) turning one row into a tombstone under the keys given, and (iii) deleting the remaining
  * rows. Stage 4b-1 wires the delete queue to this capability but does not call (ii) yet, and (iii) is the current
  * `JournalRowStore.delete`; the tombstone itself is written from stage 4b-2.
  */
private[dynamodb] trait HardDeleteTombstone {

  private[dynamodb] def getJournalRowsWithKeys(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber,
      deleted: Boolean
  ): Source[Seq[KeyedJournalRow], NotUsed]

  /** Reads every row up to `toSequenceNr` in one index traversal, whatever its deleted state, so that a hard delete
    * observes its candidates (live rows and empty tombstones) and the lower keys from the same pages (the lower-delete
    * decision of PR #1077).
    */
  private[dynamodb] def getJournalRowsWithKeys(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber
  ): Source[Seq[KeyedJournalRow], NotUsed]

  private[dynamodb] def writeTombstone(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      keys: Seq[RowKey]
  ): Source[Unit, NotUsed]

  private[dynamodb] def deleteJournalRows(
      keys: Seq[PersistenceIdWithSeqNr]
  ): Source[Long, NotUsed]

  /** Physically deletes the one journal row under the exact `key` the index returned, for the rows below the highest
    * sequence number of a hard delete (design 5.8, rule M11.8 of PPD 2.0.0). The result is 1 when the row was deleted
    * and 0 when the row was already absent or had become a body-carrying soft-deleted row.
    */
  private[dynamodb] def deleteJournalRowByKey(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      key: RowKey
  ): Source[Long, NotUsed]

  /** Whether the lower rows of a hard delete can be sent with automatic resends suppressed (neither the plugin write
    * backoff nor an SDK/HTTP resend). A driver whose journal client comes from a custom factory cannot prove that
    * suppression, so it answers false and a hard delete with known lower rows is refused before its first mutation (the
    * lower-delete decision of PR #1077).
    */
  private[dynamodb] def oneAttemptLowerDeleteSupported: Boolean

  /** Deletes the copies of one lower event under every known key (the keys the index traversal returned, the current
    * key and the derivable legacy key), in a deterministic physical order, after the highest row has been confirmed.
    * Each delete is conditional on the persistence id, the sequence number and a live or empty-tombstone state, and is
    * sent once: a refusal is classified by a strong read, and anything but absence or a same-event body-carrying soft
    * row fails and stops the remaining keys. The result counts the copies actually deleted.
    */
  private[dynamodb] def deleteLowerRow(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      indexedKeys: Seq[RowKey]
  ): Source[Long, NotUsed]
}

private[dynamodb] object HardDeleteTombstone {

  /** The warning of a hard delete whose tombstone is not kept, at journal startup, before any delete (design 5.8 of PPD
    * 2.0.0, stage 4b-1). The journal still starts in both cases. With a wrapper, a hard delete goes through the wrapper
    * as in 1.x; with a driver that the configured factory made and that does not implement the capability, a hard
    * delete keeps the current behaviour and the highest sequence number can fall. A soft delete, and a driver with the
    * capability and no wrapper, warn about nothing.
    */
  def startupWarning(pluginConfig: JournalPluginConfig, driver: JournalRowWriteDriver): Option[String] =
    if (pluginConfig.softDeleted) {
      None
    } else if (pluginConfig.journalRowDriverWrapperClassName.isDefined) {
      Some(
        "soft-delete = false is set together with journal-row-driver-wrapper-class-name: a hard delete goes " +
        "through the wrapper as in 1.x. With JournalHead disabled, when every event of a persistence id is " +
        "hard deleted, its highest sequence number can fall and new events can reuse old sequence numbers."
      )
    } else {
      driver match {
        case _: HardDeleteTombstone => None
        case _ =>
          val factoryKey = pluginConfig.clientVariant match {
            case ClientVariant.V1    => "v1-journal-row-write-driver-factory-class-name"
            case ClientVariant.V1Dax => "v1-dax-journal-row-write-driver-factory-class-name"
            case ClientVariant.V2    => "v2-journal-row-write-driver-factory-class-name"
            case ClientVariant.V2Dax => "v2-dax-journal-row-write-driver-factory-class-name"
          }
          Some(
            s"soft-delete = false, but the journal row driver ${driver.getClass.getName} made by " +
            s"$factoryKey cannot keep the tombstone of a hard delete. With JournalHead disabled, when every " +
            "event of a persistence id is hard deleted, its highest sequence number can fall (to 0, or to a " +
            "tombstone that the standard driver left) and new events can reuse old sequence numbers."
          )
      }
    }
}
