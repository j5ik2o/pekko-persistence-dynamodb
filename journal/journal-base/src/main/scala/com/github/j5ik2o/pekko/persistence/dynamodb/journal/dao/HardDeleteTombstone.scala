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
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.RowKey
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }

/** A journal row together with the key of the base table that the journal rows index returned for it. */
private[dynamodb] final case class KeyedJournalRow(row: JournalRow, key: RowKey)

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

  private[dynamodb] def writeTombstone(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      keys: Seq[RowKey]
  ): Source[Unit, NotUsed]

  private[dynamodb] def deleteJournalRows(
      keys: Seq[PersistenceIdWithSeqNr]
  ): Source[Long, NotUsed]
}
