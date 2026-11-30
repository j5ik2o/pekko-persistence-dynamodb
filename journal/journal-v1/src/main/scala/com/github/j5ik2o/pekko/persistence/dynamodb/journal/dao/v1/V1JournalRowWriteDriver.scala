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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.v1

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.{ Flow, Source }
import com.amazonaws.services.dynamodbv2.{ AmazonDynamoDB, AmazonDynamoDBAsync }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.ClientType
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.ClientVariant
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ V1AsyncClientFactory, V1ClientUtils, V1SyncClientFactory }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.v1.V1ClientAdapter
import com.github.j5ik2o.pekko.persistence.dynamodb.journal._
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.RowKey
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.{
  HardDeleteTombstone,
  JournalRowWriteDriver,
  KeyedJournalRow,
  PersistenceIdWithSeqNr,
  StrongRowReads,
  StrongRowState
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.JournalRowStore
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }

@deprecated(
  "Use com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.JournalRowStore; this driver delegates to it.",
  since = "1.2.0"
)
final class V1JournalRowWriteDriver(
    val pluginContext: JournalPluginContext,
    val asyncClient: Option[AmazonDynamoDBAsync],
    val syncClient: Option[AmazonDynamoDB]
) extends JournalRowWriteDriver
    with StrongRowReads
    with HardDeleteTombstone {

  override def system: ActorSystem = pluginContext.system

  import pluginContext._

  (asyncClient, syncClient) match {
    case (None, None) =>
      throw new IllegalArgumentException("aws clients is both None")
    case _ =>
  }

  private def clientVariant: ClientVariant =
    ClientVariant
      .fromClientVersion(pluginConfig.clientConfig.clientVersion)
      .getOrElse(
        throw new IllegalArgumentException(
          s"unsupported client version: ${pluginConfig.clientConfig.clientVersion}"
        )
      )

  // The dedicated one-attempt client of the lower deletes is owned by the standard binding: it is created
  // here, from the same configuration as the ordinary client, only when the configured client factory is the
  // default one. A client that a custom factory supplied is never replaced; without the dedicated client the
  // lower deletes of a hard delete are refused before any mutation (the lower-delete decision of PR #1077).
  private val oneAttemptClients: (Option[AmazonDynamoDBAsync], Option[AmazonDynamoDB]) =
    pluginConfig.clientConfig.clientType match {
      case ClientType.Sync
          if pluginConfig.v1SyncClientFactoryClassName == classOf[V1SyncClientFactory.Default].getName =>
        (
          None,
          Some(V1ClientUtils.createV1SyncClientOneAttempt(pluginContext, pluginConfig.configRootPath))
        )
      case ClientType.Async
          if pluginConfig.v1AsyncClientFactoryClassName == classOf[V1AsyncClientFactory.Default].getName =>
        (Some(V1ClientUtils.createV1AsyncClientOneAttempt(pluginContext)), None)
      case _ => (None, None)
    }

  private val store = JournalRowStore.fromPluginContext(
    pluginContext,
    new V1ClientAdapter(clientVariant, asyncClient, syncClient, pluginExecutor).forHardDelete
  )

  store.lowerDeleteAdapter =
    if (oneAttemptClients._1.isDefined || oneAttemptClients._2.isDefined)
      Some(new V1ClientAdapter(clientVariant, oneAttemptClients._1, oneAttemptClients._2, pluginExecutor))
    else None

  private val readDriver = new V1JournalRowReadDriver(
    pluginContext,
    asyncClient,
    syncClient
  )

  override private[dynamodb] def readRowStrongly(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber
  ): Source[StrongRowState, NotUsed] = store.readRowStrongly(persistenceId, sequenceNumber)

  override private[dynamodb] def getJournalRowsWithKeys(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber,
      deleted: Boolean
  ): Source[Seq[KeyedJournalRow], NotUsed] =
    store
      .readRowsWithKeys(persistenceId, toSequenceNr, deleted).map(_.map { case (row, key) =>
        KeyedJournalRow(row, key)
      })

  override private[dynamodb] def getJournalRowsWithKeys(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber
  ): Source[Seq[KeyedJournalRow], NotUsed] =
    store
      .readAllRowsWithKeys(persistenceId, toSequenceNr).map(_.map { case (row, key) =>
        KeyedJournalRow(row, key)
      })

  override private[dynamodb] def writeTombstone(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      keys: Seq[RowKey]
  ): Source[Unit, NotUsed] = store.writeTombstone(persistenceId, sequenceNumber, keys)

  override private[dynamodb] def deleteJournalRows(
      keys: Seq[PersistenceIdWithSeqNr]
  ): Source[Long, NotUsed] = store.delete(keys)

  override private[dynamodb] def deleteJournalRowByKey(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      key: RowKey
  ): Source[Long, NotUsed] = store.deleteRowByKey(persistenceId, sequenceNumber, key)

  override private[dynamodb] def oneAttemptLowerDeleteSupported: Boolean = store.oneAttemptLowerDeleteSupported

  override private[dynamodb] def deleteLowerRow(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber,
      indexedKeys: Seq[RowKey]
  ): Source[Long, NotUsed] = store.deleteLowerRow(persistenceId, sequenceNumber, indexedKeys)

  override def dispose(): Unit = {
    (oneAttemptClients._1, oneAttemptClients._2) match {
      case (Some(a), _) => a.shutdown()
      case (_, Some(s)) => s.shutdown()
      case _            =>
    }
    (asyncClient, syncClient) match {
      case (Some(a), _) => a.shutdown()
      case (_, Some(s)) => s.shutdown()
      case _            =>
    }
  }

  override def getJournalRows(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber,
      deleted: Boolean
  ): Source[Seq[JournalRow], NotUsed] = readDriver.getJournalRows(persistenceId, toSequenceNr, deleted)

  override def getJournalRows(
      persistenceId: PersistenceId,
      fromSequenceNr: SequenceNumber,
      toSequenceNr: SequenceNumber,
      max: Long,
      deleted: Option[Boolean] = Some(false)
  ): Source[JournalRow, NotUsed] =
    readDriver.getJournalRows(persistenceId, fromSequenceNr, toSequenceNr, max, deleted)

  override def highestSequenceNr(
      persistenceId: PersistenceId,
      fromSequenceNr: Option[SequenceNumber],
      deleted: Option[Boolean]
  ): Source[Option[Long], NotUsed] = readDriver.highestSequenceNr(persistenceId, fromSequenceNr, deleted)

  override def singlePutJournalRowFlow: Flow[JournalRow, Long, NotUsed] =
    Flow[JournalRow]
      .flatMapConcat(journalRow => store.write(Seq(journalRow)))
      .withAttributes(logLevels)

  override def multiPutJournalRowsFlow: Flow[Seq[JournalRow], Long, NotUsed] =
    Flow[Seq[JournalRow]]
      .flatMapConcat(journalRows => store.write(journalRows))
      .withAttributes(logLevels)

  override def multiDeleteJournalRowsFlow: Flow[Seq[PersistenceIdWithSeqNr], Long, NotUsed] =
    Flow[Seq[PersistenceIdWithSeqNr]]
      .flatMapConcat(persistenceIdWithSeqNrs => store.delete(persistenceIdWithSeqNrs))
      .withAttributes(logLevels)

  override def singleDeleteJournalRowFlow: Flow[PersistenceIdWithSeqNr, Long, NotUsed] =
    Flow[PersistenceIdWithSeqNr]
      .flatMapConcat(persistenceIdWithSeqNr => store.delete(Seq(persistenceIdWithSeqNr)))
      .withAttributes(logLevels)

  override def updateMessage(journalRow: JournalRow): Source[Unit, NotUsed] =
    store.update(journalRow).withAttributes(logLevels)
}
