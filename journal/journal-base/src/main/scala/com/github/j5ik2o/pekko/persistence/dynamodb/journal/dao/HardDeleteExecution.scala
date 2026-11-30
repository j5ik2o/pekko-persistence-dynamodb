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
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }

/** The execution of one hard delete through the tombstone capability, kept apart from the write journal DAO so the DAO
  * stays within its size bound.
  */
private[dynamodb] object HardDeleteExecution {

  /** The hard delete capability of the driver that the factory made, when a hard delete may use it: no wrapper is
    * configured (the DAO then holds the very driver that the factory made) and that driver implements
    * `HardDeleteTombstone`. With a wrapper, or with a driver without the capability, a hard delete keeps the current
    * path through the DAO's driver and `DynamoDBJournal` warns at startup (design 5.8 of PPD 2.0.0, M14).
    */
  def capability(
      wrapperConfigured: Boolean,
      contextDriver: JournalRowWriteDriver,
      daoDriver: JournalRowWriteDriver
  ): Option[HardDeleteTombstone] =
    if (wrapperConfigured) {
      None
    } else {
      contextDriver match {
        case capability: HardDeleteTombstone if daoDriver eq contextDriver => Some(capability)
        case _                                                             => None
      }
    }

  /** The stream of one hard delete: it first keeps the tombstone at the highest sequence number through the capability,
    * and only then deletes the rows below it, number by number in ascending sequence order, each under every known key
    * (design 5.8 of PPD 2.0.0, M11 and M13; the lower-delete decision of PR #1077).
    */
  def stream(
      capability: HardDeleteTombstone,
      persistenceId: PersistenceId,
      rows: Seq[KeyedJournalRow],
      highestRows: Seq[KeyedJournalRow],
      clientVersion: String
  ): Source[Long, NotUsed] = {
    val highest = rows.map(_.row.sequenceNumber.value).max
    // The highest key set collects every key the traversal returned for the highest eligible number,
    // including the keys of body-carrying soft rows; the store adds the current and the derivable legacy
    // key of the number and deduplicates by physical identity (the indexed-soft decision of PR #1077).
    val highestKeys = (rows
      .filter(_.row.sequenceNumber.value == highest)
      .map(_.key) ++ highestRows.map(_.key)).distinct
    // The lower numbers keep every key the traversal returned for them; the store adds the current and the
    // derivable legacy key of each number and deduplicates by physical identity (the lower-delete decision of
    // PR #1077).
    val lowerGroups = rows
      .filter(_.row.sequenceNumber.value < highest)
      .groupBy(_.row.sequenceNumber.value)
      .toVector
      .sortBy(_._1)
      .map { case (number, keyedRows) =>
        SequenceNumber(number) -> keyedRows.map(_.key).distinct
      }
    // A binding that cannot suppress the automatic resends of a lower delete (a custom client factory) refuses
    // the request before its first mutation when lower rows are known.
    val preflight: Source[Unit, NotUsed] =
      if (lowerGroups.nonEmpty && !capability.oneAttemptLowerDeleteSupported)
        Source.failed(
          new UnsupportedOperationException(
            s"the $clientVersion journal client cannot suppress automatic resends of the lower deletes of " +
            s"$persistenceId; refusing the hard delete before any mutation"
          )
        )
      else Source.single(())
    preflight
      .flatMapConcat { _ =>
        capability.writeTombstone(persistenceId, SequenceNumber(highest), highestKeys)
      }
      .flatMapConcat { _ =>
        Source(lowerGroups)
          .flatMapConcat { case (sequenceNumber, keys) =>
            capability.deleteLowerRow(persistenceId, sequenceNumber, keys)
          }
          .fold(0L)(_ + _)
      }
  }
}
