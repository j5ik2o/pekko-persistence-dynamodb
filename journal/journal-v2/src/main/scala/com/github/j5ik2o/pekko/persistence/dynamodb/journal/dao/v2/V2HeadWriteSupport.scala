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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.v2

import com.github.j5ik2o.pekko.persistence.dynamodb.client.Backoff
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.RowKey
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ JournalPluginContext, JournalRow }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.JournalHeadException
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.JournalRowStore
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.write.WriteRejection

import scala.concurrent.duration.FiniteDuration

/** The SDK-free support of the v2 write driver's transactional JournalHead write, kept apart from the driver so the
  * driver stays within its size bound: the row keys of a write, the retry bound and delay of the write backoff, and the
  * classification of a cancelled transaction.
  */
private[dynamodb] final class V2HeadWriteSupport(pluginContext: JournalPluginContext, store: JournalRowStore) {

  import pluginContext._

  val maxWriteAttempts: Int = math.max(0, pluginConfig.writeBackoffConfig.maxRestarts) + 1

  def backoffDelay(attempt: Int): FiniteDuration =
    Backoff.backoffDelay(pluginConfig.writeBackoffConfig, attempt)

  def keyOf(row: JournalRow): Either[WriteRejection, RowKey] =
    store.keyCodec
      .keyOf(row.persistenceId, row.sequenceNumber, partitionKeyResolver, sortKeyResolver)
      .left
      .map(error =>
        WriteRejection.UnkeyableRow(
          row.persistenceId.asString,
          s"cannot build the journal row key: $error"
        )
      )
}

private[dynamodb] object V2HeadWriteSupport {

  /** The cancellations DynamoDB can report for the head transaction, as the write acts on them. */
  sealed trait TransactionCancellation
  object TransactionCancellation {
    final case class Rejected(exception: JournalHeadException) extends TransactionCancellation
    final case class Retryable(reason: String) extends TransactionCancellation
    case object Unclassified extends TransactionCancellation
  }
}
