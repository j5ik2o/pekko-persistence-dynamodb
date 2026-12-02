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

import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.TableName

/** A journal row store failure that a caller can tell apart from a failure of DynamoDB. */
sealed abstract class JournalRowStoreException(message: String, cause: Throwable)
    extends RuntimeException(message, cause)

object JournalRowStoreException {

  /** A batch write still had unprocessed items after the configured attempts. The write is idempotent, so the caller
    * can retry it.
    */
  final class BatchWriteRetriesExhausted(val table: TableName, val attempts: Int, cause: Throwable)
      extends JournalRowStoreException(
        s"the batch write to ${table.value} failed after $attempts attempt(s)",
        cause
      )

  /** A write was refused because the key of the row already holds an event of another persistence id, or an event of
    * the same persistence id at another sequence number.
    *
    * The default key resolvers give two persistence ids the same key when they differ only after the second separator
    * (issue #1009). A custom `SortKeyResolver` or `PartitionKeyResolver` can also map two sequence numbers of the same
    * persistence id to the same key (issue #1063). Earlier releases overwrote the other event; the write now fails and
    * leaves it as it is. Retrying does not help: give the persistence id at most one separator (or see the
    * compatibility note on the persistence id separator in the documentation), or fix the key resolvers so distinct
    * sequence numbers map to distinct keys.
    */
  final class KeyConflict(
      val persistenceId: String,
      val sequenceNr: Long,
      val conflictingPersistenceId: Option[String],
      val key: String
  ) extends JournalRowStoreException(
        conflictingPersistenceId match {
          case Some(id) if id == persistenceId =>
            s"persistenceId=[$persistenceId]: the journal row for sequence number $sequenceNr was not written because its key ($key) already holds an event of the same persistenceId at another sequence number. Check the configured SortKeyResolver and PartitionKeyResolver, which mapped different sequence numbers of the same persistenceId to the same key."
          case Some(id) =>
            s"persistenceId=[$persistenceId]: the journal row for sequence number $sequenceNr was not written because its key ($key) already holds an event of persistenceId=[$id]. The two ids resolve to the same key; see https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1009 for the workaround."
          case None =>
            s"persistenceId=[$persistenceId]: the journal row for sequence number $sequenceNr was not written because its key ($key) refused the write, and the read of that key after the refusal could not confirm which event it holds."
        },
        null
      )
}
