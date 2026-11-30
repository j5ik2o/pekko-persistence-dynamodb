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

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.{ Materializer, SystemMaterializer }
import org.apache.pekko.stream.scaladsl.{ Flow, Sink, Source }
import com.github.j5ik2o.pekko.persistence.dynamodb.client.Backoff
import com.github.j5ik2o.pekko.persistence.dynamodb.client.v2.StreamWriteClient
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb._
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.v2.{ V2ClientAdapter, V2OperationRenderer, V2RenderedOperation }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.ClientType
import com.github.j5ik2o.pekko.persistence.dynamodb.journal._
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ V2AsyncClientFactory, V2ClientUtils, V2SyncClientFactory }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.{
  HardDeleteTombstone,
  JournalRowWriteDriver,
  KeyedJournalRow,
  PersistenceIdWithSeqNr,
  StrongRowReads,
  StrongRowState
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head._
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.{ CancellationCodes, JournalRowStore }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.write.WriteRejection
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import software.amazon.awssdk.http.SdkHttpClient
import software.amazon.awssdk.http.async.SdkAsyncHttpClient
import software.amazon.awssdk.services.dynamodb.model.{ TransactWriteItemsRequest, TransactionCanceledException }
import software.amazon.awssdk.services.dynamodb.{
  DynamoDbAsyncClient => JavaDynamoDbAsyncClient,
  DynamoDbClient => JavaDynamoDbSyncClient
}

import scala.compat.java8.OptionConverters._
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ ExecutionContext, Future }
import scala.jdk.CollectionConverters._

import java.io.IOException

@deprecated(
  "Use com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.JournalRowStore; this driver delegates to it.",
  since = "1.2.0"
)
final class V2JournalRowWriteDriver(
    val pluginContext: JournalPluginContext,
    val asyncClient: Option[JavaDynamoDbAsyncClient],
    val syncClient: Option[JavaDynamoDbSyncClient]
) extends JournalRowWriteDriver
    with StrongRowReads
    with HardDeleteTombstone {
  override def system: ActorSystem = pluginContext.system

  private implicit val mat: Materializer = SystemMaterializer(system).materializer

  import pluginContext._
  (asyncClient, syncClient) match {
    case (None, None) =>
      throw new IllegalArgumentException("aws clients is both None")
    case _ =>
  }

  private val streamClient =
    new StreamWriteClient(pluginContext, asyncClient, syncClient, pluginConfig.writeBackoffConfig)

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
  // The SDK does not close a supplied HTTP client, so the driver keeps the HTTP clients the dedicated
  // clients were built with and closes them on dispose.
  private val oneAttemptClients: (
      Option[JavaDynamoDbAsyncClient],
      Option[JavaDynamoDbSyncClient],
      Option[SdkAsyncHttpClient],
      Option[SdkHttpClient]
  ) =
    pluginConfig.clientConfig.clientType match {
      case ClientType.Sync
          if pluginConfig.v2SyncClientFactoryClassName == classOf[V2SyncClientFactory.Default].getName =>
        val (client, httpClient) =
          V2ClientUtils.createV2SyncClientOneAttempt(pluginContext, pluginConfig.configRootPath)
        (None, Some(client), None, Some(httpClient))
      case ClientType.Async
          if pluginConfig.v2AsyncClientFactoryClassName == classOf[V2AsyncClientFactory.Default].getName =>
        val (client, httpClient) = V2ClientUtils.createV2AsyncClientOneAttempt(pluginContext)
        (Some(client), None, Some(httpClient), None)
      case _ => (None, None, None, None)
    }

  private val store = JournalRowStore.fromPluginContext(
    pluginContext,
    new V2ClientAdapter(clientVariant, asyncClient, syncClient, pluginExecutor).forHardDelete
  )

  store.lowerDeleteAdapter =
    if (oneAttemptClients._1.isDefined || oneAttemptClients._2.isDefined)
      Some(new V2ClientAdapter(clientVariant, oneAttemptClients._1, oneAttemptClients._2, pluginExecutor))
    else None

  private val readDriver: V2JournalRowReadDriver = new V2JournalRowReadDriver(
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
      keys: Seq[com.github.j5ik2o.pekko.persistence.dynamodb.ddb.RowKey]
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
      case (Some(a), _) => a.close()
      case (_, Some(s)) => s.close()
      case _            =>
    }
    oneAttemptClients._3.foreach(_.close())
    oneAttemptClients._4.foreach(_.close())
    (asyncClient, syncClient) match {
      case (Some(a), _) => a.close()
      case (_, Some(s)) => s.close()
      case _            =>
    }
  }

  override def getJournalRows(
      persistenceId: PersistenceId,
      fromSequenceNr: SequenceNumber,
      toSequenceNr: SequenceNumber,
      max: Long,
      deleted: Option[Boolean] = Some(false)
  ): Source[JournalRow, NotUsed] = {
    readDriver.getJournalRows(persistenceId, fromSequenceNr, toSequenceNr, max, deleted)
  }

  override def getJournalRows(
      persistenceId: PersistenceId,
      toSequenceNr: SequenceNumber,
      deleted: Boolean
  ): Source[Seq[JournalRow], NotUsed] =
    readDriver.getJournalRows(persistenceId, toSequenceNr, deleted)

  override def highestSequenceNr(
      persistenceId: PersistenceId,
      fromSequenceNr: Option[SequenceNumber],
      deleted: Option[Boolean]
  ): Source[Option[Long], NotUsed] =
    readDriver.highestSequenceNr(persistenceId, fromSequenceNr, deleted)

  override def singleDeleteJournalRowFlow: Flow[PersistenceIdWithSeqNr, Long, NotUsed] =
    Flow[PersistenceIdWithSeqNr]
      .flatMapConcat(persistenceIdWithSeqNr => store.delete(Seq(persistenceIdWithSeqNr)))
      .withAttributes(logLevels)

  override def updateMessage(journalRow: JournalRow): Source[Unit, NotUsed] =
    store.update(journalRow).withAttributes(logLevels)

  override def putJournalRowsWithHeadFlow: Flow[JournalHeadWriteRequest, Long, NotUsed] =
    Flow[JournalHeadWriteRequest]
      .flatMapConcat { request =>
        // A failure to build the transaction is a rejected write, not a thrown exception: a throw here runs inside a
        // stream stage and aborts every later write on the queue.
        createTransactWriteItemsRequest(request) match {
          case Left(rejection) =>
            Source.failed(rejection.toJournalHeadException)
          case Right(transactWriteItemsRequest) =>
            executeTransaction(request, transactWriteItemsRequest, attempt = 1)
        }
      }.withAttributes(logLevels)

  /** Sends the transaction and retries the cancellations DynamoDB reports as transient.
    *
    * A transaction that DynamoDB cancelled wrote nothing, so sending the same request again is safe. `write-backoff`
    * bounds the retries; its `enabled` flag decides whether they wait between attempts, as on the update path. A
    * cancellation this code cannot recover from fails immediately with a typed `JournalHeadException`, so the caller
    * never sees the SDK exception for a reason it is expected to handle.
    */
  private def executeTransaction(
      request: JournalHeadWriteRequest,
      transactWriteItemsRequest: TransactWriteItemsRequest,
      attempt: Int
  ): Source[Long, NotUsed] =
    Source
      .single(transactWriteItemsRequest)
      .via(streamClient.transactWriteItemsFlow)
      .flatMapConcat { response =>
        if (response.sdkHttpResponse().isSuccessful) {
          Source.single(request.rows.size.toLong)
        } else {
          val statusCode = response.sdkHttpResponse().statusCode()
          val statusText = response.sdkHttpResponse().statusText()
          Source.failed(new IOException(s"statusCode: $statusCode" + statusText.asScala.fold("")(s => s", $s")))
        }
      }.recoverWithRetries(
        1,
        {
          case ex if findTransactionCanceledException(ex).isDefined =>
            val canceled = findTransactionCanceledException(ex).get
            Source.future(classifyTransactionCancellation(request, canceled)).flatMapConcat {
              case TransactionCancellation.Rejected(journalHeadException) =>
                Source.failed(journalHeadException)
              case TransactionCancellation.Retryable(_) if attempt < maxWriteAttempts =>
                val next = executeTransaction(request, transactWriteItemsRequest, attempt + 1)
                if (pluginConfig.writeBackoffConfig.enabled)
                  Source.single(()).initialDelay(backoffDelay(attempt)).flatMapConcat(_ => next)
                else next
              case TransactionCancellation.Retryable(reason) =>
                Source.failed(
                  new JournalHeadConcurrentWriteException(
                    request.head.persistenceId.asString,
                    maxWriteAttempts,
                    reason
                  )
                )
              case TransactionCancellation.Unclassified =>
                Source.failed(ex)
            }
        }
      )

  /** The cancellations DynamoDB can report for this transaction, as the write acts on them. */
  private sealed trait TransactionCancellation
  private object TransactionCancellation {
    final case class Rejected(exception: JournalHeadException) extends TransactionCancellation
    final case class Retryable(reason: String) extends TransactionCancellation
    case object Unclassified extends TransactionCancellation
  }

  private val maxWriteAttempts: Int = math.max(0, pluginConfig.writeBackoffConfig.maxRestarts) + 1

  private def backoffDelay(attempt: Int): FiniteDuration =
    Backoff.backoffDelay(pluginConfig.writeBackoffConfig, attempt)

  /** The async client fails the future with the SDK exception, sometimes wrapped in another exception. */
  @scala.annotation.tailrec
  private def findTransactionCanceledException(ex: Throwable): Option[TransactionCanceledException] =
    ex match {
      case e: TransactionCanceledException              => Some(e)
      case e if e.getCause != null && (e.getCause ne e) => findTransactionCanceledException(e.getCause)
      case _                                            => None
    }

  private def createTransactWriteItemsRequest(
      request: JournalHeadWriteRequest
  ): Either[WriteRejection, TransactWriteItemsRequest] = {
    val headConfig    = pluginConfig.headConfig
    val headColumns   = headConfig.columnsDefConfig
    val persistenceId = request.head.persistenceId.asString
    val keyedRows: Either[WriteRejection, Vector[(JournalRow, RowKey)]] =
      request.rows.foldLeft[Either[WriteRejection, Vector[(JournalRow, RowKey)]]](Right(Vector.empty)) {
        case (Right(acc), row) =>
          keyOf(row).map(key => acc :+ (row -> key))
        case (left @ Left(_), _) =>
          left
      }
    keyedRows.flatMap { rows =>
      val journalWrites = rows.map { case (row, key) =>
        TransactItem.Put(
          store.schema.table,
          store.rowCodec.encode(row, key),
          Some(
            Condition.And(
              Condition.AttributeNotExists(store.schema.partitionKey),
              Condition.AttributeNotExists(store.schema.sortKey)
            )
          )
        )
      }
      val headItem = AttributeMap.of(
        AttributeName(headColumns.persistenceIdColumnName) -> DdbValue.Str(request.head.persistenceId.asString),
        AttributeName(headColumns.sequenceNrColumnName) -> DdbValue.Num(BigDecimal(request.head.sequenceNumber.value)),
        AttributeName(headColumns.eventsColumnName) -> DdbValue.L(
          request.head.events.map { event =>
            DdbValue.M(
              Vector(
                headColumns.eventSequenceNrColumnName -> DdbValue.Num(BigDecimal(event.sequenceNumber.value)),
                headColumns.eventMessageColumnName    -> DdbValue.Bin(event.message.toVector)
              )
            )
          }.toVector
        )
      )
      // The head is written only if it is behind the first sequence number of this write, or if it does not exist
      // and this write starts at sequence number 1. A head that is ahead (a rewind, or another writer that already
      // wrote these sequence numbers) fails. The gap is allowed on purpose: Pekko does not rewind the sequence
      // number of a write that it rejects itself (an event that cannot be serialized), so the write after that
      // rejection starts above the head by more than one.
      //
      // This is not optimistic locking. It checks that the assumption "there is only one writer per aggregate"
      // (kept by Cluster Sharding and Split Brain Resolver) still holds.
      val firstSequenceNr = request.rows.head.sequenceNumber.value
      val first           = DdbValue.Num(BigDecimal(firstSequenceNr))
      val sequenceNr      = AttributeName(headColumns.sequenceNrColumnName)
      val headWrite = TransactItem.Put(
        TableName(headConfig.tableName),
        headItem,
        Some(
          Condition.Or(
            Condition.And(
              Condition.AttributeNotExists(sequenceNr),
              Condition.Compare(
                Operand.Literal(first),
                CompareOp.Eq,
                Operand.Literal(DdbValue.Num(BigDecimal(1)))
              )
            ),
            Condition.Compare(Operand.Column(sequenceNr), CompareOp.Lt, Operand.Literal(first))
          )
        )
      )
      V2OperationRenderer.render(Operation.TransactWrite(journalWrites.toVector :+ headWrite)) match {
        case Right(V2RenderedOperation.TransactWrite(transactWriteItemsRequest)) =>
          Right(transactWriteItemsRequest)
        case Right(other) =>
          Left(WriteRejection.UnrenderableWrite(persistenceId, s"unexpected rendered operation: $other"))
        case Left(error) =>
          Left(WriteRejection.UnrenderableWrite(persistenceId, s"cannot render the JournalHead write: ${error.detail}"))
      }
    }
  }

  private def keyOf(row: JournalRow): Either[WriteRejection, RowKey] =
    store.keyCodec
      .keyOf(row.persistenceId, row.sequenceNumber, partitionKeyResolver, sortKeyResolver)
      .left
      .map(error =>
        WriteRejection.UnkeyableRow(
          row.persistenceId.asString,
          s"cannot build the journal row key: $error"
        )
      )

  /** Maps a cancelled transaction to what the write does next. The JournalHead table is read back so that "the head has
    * not been migrated yet" can be told apart from "the head did not continue from this write".
    *
    * A cancellation the write cannot recover from stops the transaction. A transaction conflict and throttling are
    * transient, so the write is retried against the new state of the items. A head that reads as behind the first
    * sequence number changed after the transaction was checked, so that cancellation is retried too.
    */
  private def classifyTransactionCancellation(
      request: JournalHeadWriteRequest,
      ex: TransactionCanceledException
  ): Future[TransactionCancellation] = {
    implicit val ec: ExecutionContext = pluginExecutor
    val reasons = Option(ex.cancellationReasons)
      .map(_.asScala.toIndexedSeq)
      .getOrElse(IndexedSeq.empty)
    val rowCount = request.rows.size
    def codeAt(index: Int): Option[String] =
      reasons.lift(index).flatMap(reason => Option(reason)).flatMap(reason => Option(reason.code))
    def failedAt(index: Int): Boolean = codeAt(index).contains(CancellationCodes.ConditionalCheckFailed)
    val failedJournalRowIndexes       = request.rows.indices.filter(failedAt).toVector
    if (failedJournalRowIndexes.nonEmpty) {
      val sequenceNrs = failedJournalRowIndexes.map(index => request.rows(index).sequenceNumber.value)
      Future.successful(
        TransactionCancellation.Rejected(
          new DuplicateJournalEventsException(request.head.persistenceId.asString, sequenceNrs)
        )
      )
    } else if (failedAt(rowCount)) {
      val firstSequenceNr = request.rows.head.sequenceNumber.value
      store.headSequenceNr(request.head.persistenceId).runWith(Sink.head).map {
        case None =>
          TransactionCancellation.Rejected(
            new JournalHeadMissingException(request.head.persistenceId.asString, firstSequenceNr)
          )
        case Some(actualSequenceNr) if actualSequenceNr >= firstSequenceNr =>
          TransactionCancellation.Rejected(
            new JournalHeadSequenceMismatchException(
              request.head.persistenceId.asString,
              firstSequenceNr - 1,
              actualSequenceNr
            )
          )
        case Some(_) =>
          TransactionCancellation.Retryable("the JournalHead item changed while the write was checked")
      }
    } else {
      val cancellation = reasons.iterator
        .flatMap(reason => Option(reason))
        .flatMap(reason => Option(reason.code))
        .collectFirst {
          case code if CancellationCodes.Contention.contains(code) => TransactionCancellation.Retryable(code)
        }
        .getOrElse(TransactionCancellation.Unclassified)
      Future.successful(cancellation)
    }
  }

  override def headSequenceNr(persistenceId: PersistenceId): Source[Option[Long], NotUsed] =
    store.headSequenceNr(persistenceId)

  override def singlePutJournalRowFlow: Flow[JournalRow, Long, NotUsed] =
    Flow[JournalRow]
      .flatMapConcat(journalRow => store.write(Seq(journalRow)))
      .withAttributes(logLevels)

  override def multiDeleteJournalRowsFlow: Flow[Seq[PersistenceIdWithSeqNr], Long, NotUsed] =
    Flow[Seq[PersistenceIdWithSeqNr]]
      .flatMapConcat(persistenceIdWithSeqNrs => store.delete(persistenceIdWithSeqNrs))
      .withAttributes(logLevels)

  override def multiPutJournalRowsFlow: Flow[Seq[JournalRow], Long, NotUsed] =
    Flow[Seq[JournalRow]]
      .flatMapConcat(journalRows => store.write(journalRows))
      .withAttributes(logLevels)
}
