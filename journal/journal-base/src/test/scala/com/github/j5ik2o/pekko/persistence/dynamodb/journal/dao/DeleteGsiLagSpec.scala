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
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.serialization.SerializationExtension
import org.apache.pekko.stream.scaladsl.{ Flow, Sink, Source }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.DynamoDBClientConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{
  AttributeMap,
  AttributeName,
  CapabilityProfile,
  DdbClientAdapter,
  DdbValue,
  Operation,
  OperationResult,
  RowKey,
  TableName
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{
  JournalPluginContext,
  JournalRow,
  JournalRowWriteDriverFactory,
  PartitionKey,
  PartitionKeyResolver,
  PartitionKeyResolverProvider,
  SortKeyResolver,
  SortKeyResolverProvider
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.{
  JournalColumnsDefConfig,
  JournalHeadColumnsDefConfig,
  JournalHeadConfig,
  JournalPluginConfig,
  QueueOverflowStrategy
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.JournalTestSupport
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization.ByteArrayJournalSerializer
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.{ InMemoryDdbAdapter, JournalRowStore }
import com.github.j5ik2o.pekko.persistence.dynamodb.metrics.MetricsReporterProvider
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.trace.TraceReporterProvider
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ PlugInLifecycleHandler, PlugInLifecycleHandlerFactory }
import com.typesafe.config.ConfigFactory
import org.scalacheck.Gen
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger, AtomicReference }
import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.duration._

object DeleteGsiLagSpec {

  sealed trait CellState
  case object LiveCell extends CellState
  case object SoftCell extends CellState
  case object TombstoneCell extends CellState
  case object AbsentCell extends CellState

  val Table: TableName = TableName("Journal")

  def keyFor(pid: PersistenceId, seqNr: Long): RowKey =
    RowKey(
      Table,
      AttributeMap(
        Vector(
          AttributeName("pkey") -> DdbValue.Str(pid.asString),
          AttributeName("skey") -> DdbValue.Str("%019d".format(seqNr))
        )
      )
    )

  def rowFor(pid: PersistenceId, seqNr: Long, cell: CellState): Option[JournalRow] =
    cell match {
      case LiveCell =>
        Some(
          JournalRow(pid, SequenceNumber(seqNr), deleted = false, s"ev-$seqNr".getBytes(StandardCharsets.UTF_8), 0L)
        )
      case SoftCell =>
        Some(
          JournalRow(pid, SequenceNumber(seqNr), deleted = true, s"ev-$seqNr".getBytes(StandardCharsets.UTF_8), 0L)
        )
      case TombstoneCell =>
        Some(JournalRow(pid, SequenceNumber(seqNr), deleted = true, Array.emptyByteArray, 0L))
      case AbsentCell =>
        None
    }

  private val currentDriverRef = new AtomicReference[JournalRowWriteDriver]()

  final class TestDriverFactory(@scala.annotation.unused pluginContext: JournalPluginContext)
      extends JournalRowWriteDriverFactory {
    override def create: JournalRowWriteDriver = {
      val d = currentDriverRef.get()
      require(d != null, "currentDriverRef must be set before creating JournalPluginContext")
      d
    }
  }

  final class DummyClientFactory

  class LaggingInMemoryJournalDriver(
      val system: ActorSystem,
      initialState: Map[Long, CellState],
      visibleInGsi: Set[Long],
      headEnabled: Boolean,
      headReadFailure: Option[RuntimeException] = None,
      headPresent: Boolean = true,
      unknownBudgetBySeq: Map[Long, Int] = Map.empty,
      visibleInHighestQuery: Option[Set[Long]] = None,
      extraLiveCopyBySeq: Set[Long] = Set.empty,
      oneAttemptSupported: Boolean = true
  ) extends JournalRowWriteDriver
      with HardDeleteTombstone
      with DeleteStrongRowReads {

    private val table: mutable.Map[Long, CellState]       = mutable.Map.from(initialState)
    private val extraLiveCopies: mutable.Set[Long]        = mutable.Set.from(extraLiveCopyBySeq)
    private val remainingUnknowns: mutable.Map[Long, Int] = mutable.Map.from(unknownBudgetBySeq)
    private val strongReadCalls                           = new AtomicInteger(0)

    private val headSeqValue: Option[Long] = {
      val present = initialState.collect { case (seq, cell) if cell != AbsentCell => seq }
      if (headEnabled && headPresent) Some(if (present.isEmpty) 0L else present.max) else None
    }

    def snapshotTable: Map[Long, CellState] = table.toMap
    def snapshotExtraLiveCopies: Set[Long]  = extraLiveCopies.toSet
    def strongReadCount: Int                = strongReadCalls.get()

    override def dispose(): Unit = ()

    private def gsiEntries(toSeq: Long, vis: Set[Long] = visibleInGsi): Vector[(Long, CellState)] =
      table.toVector
        .filter { case (seq, cell) => seq <= toSeq && cell != AbsentCell && vis.contains(seq) }
        .sortBy(_._1)

    override def getJournalRows(
        persistenceId: PersistenceId,
        toSequenceNr: SequenceNumber,
        deleted: Boolean
    ): Source[Seq[JournalRow], NotUsed] = {
      val rows = gsiEntries(toSequenceNr.value).flatMap { case (seq, cell) =>
        rowFor(persistenceId, seq, cell).filter(_.deleted == deleted)
      }
      Source.single(rows)
    }

    override def getJournalRows(
        persistenceId: PersistenceId,
        fromSequenceNr: SequenceNumber,
        toSequenceNr: SequenceNumber,
        max: Long,
        deleted: Option[Boolean]
    ): Source[JournalRow, NotUsed] = {
      val rows = gsiEntries(toSequenceNr.value)
        .filter(_._1 >= fromSequenceNr.value)
        .flatMap { case (seq, cell) =>
          rowFor(persistenceId, seq, cell).filter(r => deleted.forall(_ == r.deleted))
        }
        .take(math.min(max, Int.MaxValue.toLong).toInt)
      Source(rows)
    }

    override def highestSequenceNr(
        persistenceId: PersistenceId,
        fromSequenceNr: Option[SequenceNumber],
        deleted: Option[Boolean]
    ): Source[Option[Long], NotUsed] = {
      val minSeq = fromSequenceNr.map(_.value).getOrElse(1L)
      val maxOpt = table.toVector
        .filter { case (seq, cell) =>
          seq >= minSeq && cell != AbsentCell && visibleInGsi.contains(seq) &&
          deleted.forall { wantDeleted =>
            val isDel = cell == SoftCell || cell == TombstoneCell
            isDel == wantDeleted
          }
        }
        .map(_._1)
        .maxOption
      Source.single(maxOpt)
    }

    override def headSequenceNr(persistenceId: PersistenceId): Source[Option[Long], NotUsed] =
      headReadFailure.fold(Source.single(headSeqValue))(Source.failed)

    override private[dynamodb] def readRowForDeleteStrongly(
        persistenceId: PersistenceId,
        sequenceNumber: SequenceNumber
    ): Source[DeleteStrongRowResult, NotUsed] = {
      strongReadCalls.incrementAndGet()
      val seq = sequenceNumber.value
      val rem = remainingUnknowns.getOrElse(seq, 0)
      if (rem > 0) {
        remainingUnknowns.update(seq, rem - 1)
        Source.single(DeleteStrongRowResult.Unknown(Some(new RuntimeException(s"throttled seq=$seq"))))
      } else {
        val primaryRows =
          table.get(seq).flatMap(rowFor(persistenceId, seq, _)).map(_ -> keyFor(persistenceId, seq)).toVector
        val extraRows =
          if (extraLiveCopies.contains(seq)) {
            val extraKey = RowKey(
              Table,
              AttributeMap(
                Vector(
                  AttributeName("pkey") -> DdbValue.Str(s"alt-${persistenceId.asString}"),
                  AttributeName("skey") -> DdbValue.Str("%019d".format(seq))
                )
              )
            )
            rowFor(persistenceId, seq, LiveCell).map(_ -> extraKey).toVector
          } else Vector.empty
        val allRows = primaryRows ++ extraRows
        val result: DeleteStrongRowResult =
          if (allRows.isEmpty) DeleteStrongRowResult.Absent
          else DeleteStrongRowResult.Present(allRows)
        Source.single(result)
      }
    }

    override private[dynamodb] def highestSequenceNrUpTo(
        persistenceId: PersistenceId,
        toSequenceNr: SequenceNumber
    ): Source[Option[Long], NotUsed] = {
      val maxOpt = gsiEntries(toSequenceNr.value, visibleInHighestQuery.getOrElse(visibleInGsi)).map(_._1).maxOption
      Source.single(maxOpt)
    }

    override private[dynamodb] def getDeletedSequenceNumbersInRange(
        persistenceId: PersistenceId,
        fromSequenceNr: SequenceNumber,
        toSequenceNr: SequenceNumber
    ): Source[Set[Long], NotUsed] = {
      val seqs = gsiEntries(toSequenceNr.value).collect {
        case (seq, cell) if seq >= fromSequenceNr.value && (cell == SoftCell || cell == TombstoneCell) =>
          seq
      }.toSet
      Source.single(seqs)
    }

    override def singlePutJournalRowFlow: Flow[JournalRow, Long, NotUsed] =
      Flow[JournalRow].map { row =>
        applyPut(row)
        1L
      }

    override def multiPutJournalRowsFlow: Flow[Seq[JournalRow], Long, NotUsed] =
      Flow[Seq[JournalRow]].map { rows =>
        rows.foreach(applyPut)
        rows.size.toLong
      }

    private def applyPut(row: JournalRow): Unit = {
      val cell: CellState =
        if (!row.deleted) LiveCell
        else if (row.message.nonEmpty) SoftCell
        else TombstoneCell
      table.update(row.sequenceNumber.value, cell)
    }

    override def updateMessage(journalRow: JournalRow): Source[Unit, NotUsed] = Source.single(())

    override def singleDeleteJournalRowFlow: Flow[PersistenceIdWithSeqNr, Long, NotUsed] =
      Flow[PersistenceIdWithSeqNr].map { entry =>
        table.update(entry.sequenceNumber.value, AbsentCell)
        1L
      }

    override def multiDeleteJournalRowsFlow: Flow[Seq[PersistenceIdWithSeqNr], Long, NotUsed] =
      Flow[Seq[PersistenceIdWithSeqNr]].map { entries =>
        entries.foreach(e => table.update(e.sequenceNumber.value, AbsentCell))
        entries.size.toLong
      }

    override private[dynamodb] def getJournalRowsWithKeys(
        persistenceId: PersistenceId,
        toSequenceNr: SequenceNumber,
        deleted: Boolean
    ): Source[Seq[KeyedJournalRow], NotUsed] = {
      val rows = gsiEntries(toSequenceNr.value).collect {
        case (seq, cell) if (cell == SoftCell || cell == TombstoneCell) == deleted =>
          KeyedJournalRow(
            keyFor(persistenceId, seq),
            SequenceNumber(seq),
            deleted = cell == SoftCell || cell == TombstoneCell,
            carriesBody = cell == LiveCell || cell == SoftCell
          )
      }
      Source.single(rows)
    }

    override private[dynamodb] def getJournalRowsWithKeys(
        persistenceId: PersistenceId,
        toSequenceNr: SequenceNumber
    ): Source[Seq[KeyedJournalRow], NotUsed] = {
      val rows = gsiEntries(toSequenceNr.value).map { case (seq, cell) =>
        KeyedJournalRow(
          keyFor(persistenceId, seq),
          SequenceNumber(seq),
          deleted = cell == SoftCell || cell == TombstoneCell,
          carriesBody = cell == LiveCell || cell == SoftCell
        )
      }
      Source.single(rows)
    }

    override private[dynamodb] def writeTombstone(
        persistenceId: PersistenceId,
        sequenceNumber: SequenceNumber,
        keys: Seq[RowKey]
    ): Source[Unit, NotUsed] = {
      extraLiveCopies.remove(sequenceNumber.value)
      table.get(sequenceNumber.value) match {
        case Some(SoftCell) => () // PR #1077: never overwrite body-carrying soft row
        case _              => table.update(sequenceNumber.value, TombstoneCell)
      }
      Source.single(())
    }

    override private[dynamodb] def deleteJournalRows(keys: Seq[PersistenceIdWithSeqNr]): Source[Long, NotUsed] = {
      keys.foreach(k => table.update(k.sequenceNumber.value, AbsentCell))
      Source.single(keys.size.toLong)
    }

    override private[dynamodb] def deleteJournalRowByKey(
        persistenceId: PersistenceId,
        sequenceNumber: SequenceNumber,
        key: RowKey
    ): Source[Long, NotUsed] = {
      table.get(sequenceNumber.value) match {
        case Some(LiveCell) | Some(TombstoneCell) =>
          table.update(sequenceNumber.value, AbsentCell)
          Source.single(1L)
        case _ =>
          Source.single(0L)
      }
    }

    override private[dynamodb] def oneAttemptLowerDeleteSupported: Boolean = oneAttemptSupported

    override private[dynamodb] def deleteLowerRow(
        persistenceId: PersistenceId,
        sequenceNumber: SequenceNumber,
        indexedKeys: Seq[RowKey]
    ): Source[Long, NotUsed] = {
      val removedExtra = extraLiveCopies.remove(sequenceNumber.value)
      table.get(sequenceNumber.value) match {
        case Some(LiveCell) | Some(TombstoneCell) =>
          table.update(sequenceNumber.value, AbsentCell)
          Source.single(if (removedExtra) 2L else 1L)
        case _ =>
          Source.single(if (removedExtra) 1L else 0L)
      }
    }
  }

  final class BatchLaggingInMemoryJournalDriver(
      actorSystem: ActorSystem,
      initial: Map[Long, CellState],
      gsiVisible: Set[Long],
      unknownBySeq: Map[Long, Int]
  ) extends LaggingInMemoryJournalDriver(
        actorSystem,
        initial,
        gsiVisible,
        headEnabled = false,
        unknownBudgetBySeq = unknownBySeq
      )
      with DeleteStrongRowBatchReads {

    private val batchCalls                  = new AtomicInteger(0)
    private val requestedBatches            = new AtomicReference(Vector.empty[Vector[Long]])
    def batchCallCount: Int                 = batchCalls.get()
    def batchRequests: Vector[Vector[Long]] = requestedBatches.get()

    override private[dynamodb] def readRowsForDeleteStrongly(
        persistenceId: PersistenceId,
        sequenceNumbers: Vector[SequenceNumber]
    ): Source[DeleteStrongRowBatchResult, NotUsed] = {
      batchCalls.incrementAndGet()
      requestedBatches.synchronized {
        requestedBatches.set(requestedBatches.get() :+ sequenceNumbers.map(_.value))
      }
      Source(sequenceNumbers)
        .flatMapConcat { sequenceNumber =>
          readRowForDeleteStrongly(persistenceId, sequenceNumber).map(sequenceNumber.value -> _)
        }
        .fold(Vector.empty[(Long, DeleteStrongRowResult)])(_ :+ _)
        .map(results =>
          DeleteStrongRowBatchResult(
            results,
            sequenceNumbers.map(sequenceNumber => keyFor(persistenceId, sequenceNumber.value)).toSet
          )
        )
    }
  }
}

final class DeleteGsiLagSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll with ScalaCheckPropertyChecks {

  import DeleteGsiLagSpec._

  private implicit val system: ActorSystem = ActorSystem("DeleteGsiLagSpec")
  private val pid: PersistenceId           = PersistenceId("pid-1070")

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 10.seconds)
    super.afterAll()
  }

  private def buildDao(
      driver: LaggingInMemoryJournalDriver,
      softDelete: Boolean,
      headEnabled: Boolean,
      queueEnable: Boolean = false,
      queryBatchSize: Int = 512
  ): WriteJournalDaoImpl = {
    currentDriverRef.set(driver)
    val factoryName = classOf[TestDriverFactory].getName
    val clientName  = classOf[DummyClientFactory].getName
    val pluginConfig = JournalPluginConfig(
      legacyConfigFormat = false,
      sourceConfig = ConfigFactory.empty(),
      plugInLifecycleHandlerFactoryClassName = classOf[PlugInLifecycleHandlerFactory.Default].getName,
      plugInLifecycleHandlerClassName = classOf[PlugInLifecycleHandler.Default].getName,
      v1AsyncClientFactoryClassName = clientName,
      v1SyncClientFactoryClassName = clientName,
      v1DaxAsyncClientFactoryClassName = clientName,
      v1DaxSyncClientFactoryClassName = clientName,
      v2AsyncClientFactoryClassName = clientName,
      v2SyncClientFactoryClassName = clientName,
      v2DaxAsyncClientFactoryClassName = clientName,
      v2DaxSyncClientFactoryClassName = clientName,
      v1JournalRowWriteDriverFactoryClassName = factoryName,
      v1DaxJournalRowWriteDriverFactoryClassName = factoryName,
      v2JournalRowWriteDriverFactoryClassName = factoryName,
      v2DaxJournalRowWriteDriverFactoryClassName = factoryName,
      tableName = "Journal",
      headConfig = JournalHeadConfig(
        enabled = headEnabled,
        tableName = "JournalHead",
        columnsDefConfig = JournalHeadColumnsDefConfig(
          persistenceIdColumnName = "persistence-id",
          sequenceNrColumnName = "sequence-nr",
          eventsColumnName = "events",
          eventSequenceNrColumnName = "sequence-nr",
          eventMessageColumnName = "message"
        )
      ),
      columnsDefConfig = JournalColumnsDefConfig(
        sourceConfig = ConfigFactory.empty(),
        partitionKeyColumnName = "pkey",
        sortKeyColumnName = "skey",
        persistenceIdColumnName = "persistence-id",
        sequenceNrColumnName = "sequence-nr",
        deletedColumnName = "deleted",
        messageColumnName = "message",
        orderingColumnName = "ordering",
        tagsColumnName = "tags"
      ),
      getJournalRowsIndexName = "GetJournalRowsIndex",
      tagSeparator = ",",
      partitionKeyResolverClassName = classOf[PartitionKeyResolver.PersistenceIdBased].getName,
      sortKeyResolverClassName = classOf[SortKeyResolver.PersistenceIdWithSeqNr].getName,
      partitionKeyResolverProviderClassName = classOf[PartitionKeyResolverProvider.Default].getName,
      sortKeyResolverProviderClassName = classOf[SortKeyResolverProvider.Default].getName,
      shardCount = 64,
      consistentRead = false,
      queueEnable = queueEnable,
      queueBufferSize = 512,
      queueOverflowStrategy = QueueOverflowStrategy.Fail,
      queueParallelism = 1,
      writeParallelism = 16,
      writeBackoffConfig = JournalTestSupport.disabledBackoff,
      queryBatchSize = queryBatchSize,
      replayBatchSize = 512,
      replayBatchRefreshInterval = None,
      readBackoffConfig = JournalTestSupport.disabledBackoff,
      softDeleted = softDelete,
      metricsReporterProviderClassName = classOf[MetricsReporterProvider.Default].getName,
      metricsReporterClassName = None,
      traceReporterProviderClassName = classOf[TraceReporterProvider.Default].getName,
      traceReporterClassName = None,
      clientConfig = DynamoDBClientConfig.fromConfig(
        ConfigFactory.load().getConfig("j5ik2o.dynamo-db-defaults.dynamo-db-client"),
        legacyConfigFormat = false
      ),
      journalRowDriverWrapperClassName = None
    )
    val pluginContext = JournalPluginContext(system, pluginConfig)
    val serializer    = new ByteArrayJournalSerializer(SerializationExtension(system), ",", None, None)
    new WriteJournalDaoImpl(pluginContext, driver, serializer)(pluginContext.pluginExecutor, system)
  }

  private def runDelete(
      initialState: Map[Long, CellState],
      visibleInGsi: Set[Long],
      toSeq: Long,
      softDelete: Boolean,
      headEnabled: Boolean,
      queueEnable: Boolean = false,
      failHeadRead: Boolean = false,
      unknownBudgetBySeq: Map[Long, Int] = Map.empty,
      queryBatchSize: Int = 512
  ): (Long, Map[Long, CellState], Int) = {
    val driver =
      new LaggingInMemoryJournalDriver(
        system,
        initialState,
        visibleInGsi,
        headEnabled = headEnabled,
        headReadFailure =
          if (failHeadRead) Some(new RuntimeException("simulated JournalHead strong read failure")) else None,
        unknownBudgetBySeq = unknownBudgetBySeq
      )
    val dao = buildDao(driver, softDelete, headEnabled, queueEnable, queryBatchSize)
    try {
      val count = Await.result(dao.deleteMessages(pid, SequenceNumber(toSeq)).runWith(Sink.head), 10.seconds)
      (count, driver.snapshotTable, driver.strongReadCount)
    } finally {
      dao.dispose()
      currentDriverRef.set(null)
    }
  }

  private def legacyStore(adapter: DdbClientAdapter, queryBatchSize: Int = 512): JournalRowStore = {
    val resolver = new PartitionKeyResolver with PartitionKeyResolver.LegacyKeys {
      override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
        PartitionKey(s"cur-${persistenceId.asString}")
      override def resolveLegacy(persistenceId: PersistenceId): Option[PartitionKey] =
        Some(PartitionKey(s"leg-${persistenceId.asString}"))
    }
    new JournalRowStore(
      schema = JournalTestSupport.schema,
      partitionKeyResolver = resolver,
      sortKeyResolver = JournalTestSupport.sortKeyResolver,
      adapter = adapter,
      queryBatchSize = queryBatchSize,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = JournalTestSupport.disabledBackoff,
      writeBackoffConfig = JournalTestSupport.disabledBackoff,
      headConfig = None
    )
  }

  private def currentOnlyStore(adapter: DdbClientAdapter, queryBatchSize: Int = 512): JournalRowStore = {
    val resolver = new PartitionKeyResolver {
      override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
        PartitionKey(s"cur-${persistenceId.asString}")
    }
    new JournalRowStore(
      schema = JournalTestSupport.schema,
      partitionKeyResolver = resolver,
      sortKeyResolver = JournalTestSupport.sortKeyResolver,
      adapter = adapter,
      queryBatchSize = queryBatchSize,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = JournalTestSupport.disabledBackoff,
      writeBackoffConfig = JournalTestSupport.disabledBackoff,
      headConfig = None
    )
  }

  private def legacyKey(persistenceId: PersistenceId, sequenceNumber: Long, legacy: Boolean): RowKey =
    RowKey(
      JournalTestSupport.schema.table,
      AttributeMap(
        Vector(
          JournalTestSupport.schema.partitionKey -> DdbValue.Str(
            s"${if (legacy) "leg" else "cur"}-${persistenceId.asString}"
          ),
          JournalTestSupport.schema.sortKey -> DdbValue.Str("%019d".format(sequenceNumber))
        )
      )
    )

  private def seedLegacyRow(
      adapter: InMemoryDdbAdapter,
      store: JournalRowStore,
      persistenceId: PersistenceId,
      sequenceNumber: Long,
      state: CellState,
      legacy: Boolean = false
  ): Unit = {
    rowFor(persistenceId, sequenceNumber, state).foreach { row =>
      val key = legacyKey(persistenceId, sequenceNumber, legacy)
      adapter.seed(JournalTestSupport.schema.table, store.rowCodec.encode(row, key))
    }
  }

  private def newJournalAdapter(): InMemoryDdbAdapter =
    new InMemoryDdbAdapter(
      Map(
        JournalTestSupport.schema.table -> Vector(
          JournalTestSupport.schema.partitionKey,
          JournalTestSupport.schema.sortKey
        )
      )
    )

  "WriteJournalDaoImpl.deleteMessages under GSI lag (#1070)" - {

    "returns 0 with zero strong reads when toSequenceNr <= 0" in {
      val init                  = (1L to 3L).map(_ -> (LiveCell: CellState)).toMap
      val (count, after, reads) = runDelete(init, Set.empty, toSeq = 0L, softDelete = true, headEnabled = false)
      count shouldBe 0L
      after shouldBe init
      reads shouldBe 0
    }

    "soft delete catches Shape A tail lag (1..5 live, GSI sees 1..3)" in {
      val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
      val (_, after, _) =
        runDelete(init, visibleInGsi = Set(1L, 2L, 3L), toSeq = 5L, softDelete = true, headEnabled = false)
      (1L to 5L).foreach { seq =>
        withClue(s"seq=$seq") { after(seq) shouldBe SoftCell }
      }
    }

    "soft delete catches live anchor when live GSI query is empty but highestSequenceNrUpTo observes it (split GSI read)" in {
      val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
      val driver = new LaggingInMemoryJournalDriver(
        system,
        init,
        visibleInGsi = Set.empty,
        headEnabled = false,
        visibleInHighestQuery = Some(Set(5L))
      )
      val dao = buildDao(driver, softDelete = true, headEnabled = false)
      try {
        Await.result(dao.deleteMessages(pid, SequenceNumber(5L)).runWith(Sink.head), 10.seconds)
        (1L to 5L).foreach { seq =>
          withClue(s"seq=$seq") { driver.snapshotTable(seq) shouldBe SoftCell }
        }
      } finally {
        dao.dispose()
        currentDriverRef.set(null)
      }
    }

    "soft delete confirms visible Live copies and skips fully deleted GSI rows in a wide interior gap" in {
      val init: Map[Long, CellState] =
        Map(1L -> LiveCell, 2051L -> LiveCell) ++ (2L to 2050L).map(_ -> (SoftCell: CellState)).toMap
      val (_, after, reads) = runDelete(
        init,
        visibleInGsi = (1L to 2051L).toSet,
        toSeq = 2051L,
        softDelete = true,
        headEnabled = false
      )
      after(1L) shouldBe SoftCell
      after(2051L) shouldBe SoftCell
      reads shouldBe 2
    }

    "soft delete confirms absent legacy keys of a large Soft history with bounded batch reads" in {
      import system.dispatcher
      val adapter    = newJournalAdapter()
      val pointReads = new AtomicInteger(0)
      val countingAdapter = new DdbClientAdapter {
        override def capabilities: CapabilityProfile                                 = adapter.capabilities
        override def close(): Unit                                                   = adapter.close()
        override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = adapter.queryAll(query)
        override def run(operation: Operation): Source[OperationResult, NotUsed] = {
          operation match {
            case _: Operation.Get => pointReads.incrementAndGet()
            case _                => ()
          }
          adapter.run(operation)
        }
      }
      val store = legacyStore(countingAdapter)
      val p     = PersistenceId("large-soft-without-legacy")
      (1L to 2051L).foreach { seq =>
        val state = if (seq == 1L || seq == 2051L) LiveCell else SoftCell
        seedLegacyRow(adapter, store, p, seq, state)
      }
      val liveRows = Vector(1L, 2051L).map(seq => rowFor(p, seq, LiveCell).get)

      val discovered = Await.result(
        DeleteDiscovery
          .discoverForSoftDelete(
            persistenceId = p,
            toSequenceNr = 2051L,
            gsiLiveRows = liveRows,
            strongReader = store.asDeleteStrongRowReads,
            headEnabled = false,
            headSequenceNr = _ => Source.single(None),
            limits = DeleteDiscovery.Limits.default(512)
          )
          .runWith(Sink.head),
        30.seconds
      )

      discovered.map(_.sequenceNumber.value) shouldBe Vector(1L, 2051L)
      pointReads.get() shouldBe 0
    }

    "hard delete confirms absent legacy keys of a large Soft history with bounded batch reads" in {
      import system.dispatcher
      val adapter    = newJournalAdapter()
      val pointReads = new AtomicInteger(0)
      val countingAdapter = new DdbClientAdapter {
        override def capabilities: CapabilityProfile                                 = adapter.capabilities
        override def close(): Unit                                                   = adapter.close()
        override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = adapter.queryAll(query)
        override def run(operation: Operation): Source[OperationResult, NotUsed] = {
          operation match {
            case _: Operation.Get => pointReads.incrementAndGet()
            case _                => ()
          }
          adapter.run(operation)
        }
      }
      val store = legacyStore(countingAdapter)
      val p     = PersistenceId("large-hard-without-legacy")
      (1L to 2050L).foreach { seq =>
        seedLegacyRow(adapter, store, p, seq, if (seq == 2050L) LiveCell else SoftCell)
      }
      val observed = Await.result(store.readAllRowsWithKeys(p, SequenceNumber(2050L)).runWith(Sink.head), 30.seconds)

      val discovered = Await.result(
        DeleteDiscovery
          .discoverForHardDelete(
            persistenceId = p,
            toSequenceNr = 2050L,
            gsiObserved = observed,
            strongReader = store.asDeleteStrongRowReads,
            headEnabled = false,
            headSequenceNr = _ => Source.single(None),
            limits = DeleteDiscovery.Limits.default(512)
          )
          .runWith(Sink.head),
        30.seconds
      )

      val eligible = discovered.filter(k => !k.deleted || !k.carriesBody)
      eligible.map(_.sequenceNumber.value) shouldBe Vector(2050L)
      discovered.filter(k => k.sequenceNumber.value < 2050L).foreach(k => k.carriesBody shouldBe true)
      pointReads.get() shouldBe 0
    }

    for {
      softDelete <- Seq(true, false)
      legacyCopy <- Seq(false, true)
    } {
      s"batch discovery confirms 1601 GSI-visible rows (softDelete=$softDelete, legacyCopy=$legacyCopy)" in {
        import system.dispatcher
        val baseAdapter = newJournalAdapter()
        val baseStore =
          if (legacyCopy) legacyStore(baseAdapter) else currentOnlyStore(baseAdapter)
        val p       = PersistenceId(s"visible-1601-$softDelete-$legacyCopy")
        val lastSeq = 1601L
        val expectedKeys = (1L to lastSeq).flatMap { seq =>
          legacyKey(p, seq, legacy = false) +:
          (if (legacyCopy) Vector(legacyKey(p, seq, legacy = true)) else Vector.empty)
        }.toSet
        (1L to lastSeq).foreach { seq =>
          seedLegacyRow(baseAdapter, baseStore, p, seq, LiveCell)
          if (legacyCopy) seedLegacyRow(baseAdapter, baseStore, p, seq, LiveCell, legacy = true)
        }
        val batchReads         = new AtomicInteger(0)
        val nonConsistentReads = new AtomicInteger(0)
        val mutations          = new AtomicInteger(0)
        val requestedKeys      = new AtomicReference(Vector.empty[RowKey])
        val adapter = new DdbClientAdapter {
          override def capabilities: CapabilityProfile                                 = baseAdapter.capabilities
          override def close(): Unit                                                   = baseAdapter.close()
          override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = baseAdapter.queryAll(query)
          override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
            case batch: Operation.BatchGet =>
              batchReads.incrementAndGet()
              if (!batch.consistentRead) nonConsistentReads.incrementAndGet()
              requestedKeys.synchronized {
                requestedKeys.set(requestedKeys.get ++ batch.keys)
              }
              baseAdapter.run(batch)
            case _: Operation.Query | _: Operation.Get => baseAdapter.run(operation)
            case _ =>
              mutations.incrementAndGet()
              baseAdapter.run(operation)
          }
        }
        val store = if (legacyCopy) legacyStore(adapter) else currentOnlyStore(adapter)
        if (softDelete) {
          val rows = Await.result(
            DeleteDiscovery
              .discoverForSoftDelete(
                persistenceId = p,
                toSequenceNr = lastSeq,
                gsiLiveRows = (1L to lastSeq).map(seq => rowFor(p, seq, LiveCell).get),
                strongReader = store.asDeleteStrongRowReads,
                headEnabled = false,
                headSequenceNr = _ => Source.single(None),
                limits = DeleteDiscovery.Limits.default(100)
              )
              .runWith(Sink.head),
            60.seconds
          )
          rows.map(_.sequenceNumber.value) shouldBe (1L to lastSeq).toVector
          rows.foreach(_.deleted shouldBe false)
        } else {
          val observed =
            Await.result(store.readAllRowsWithKeys(p, SequenceNumber(lastSeq)).runWith(Sink.head), 60.seconds)
          val rows = Await.result(
            DeleteDiscovery
              .discoverForHardDelete(
                persistenceId = p,
                toSequenceNr = lastSeq,
                gsiObserved = observed,
                strongReader = store.asDeleteStrongRowReads,
                headEnabled = false,
                headSequenceNr = _ => Source.single(None),
                limits = DeleteDiscovery.Limits.default(100)
              )
              .runWith(Sink.head),
            60.seconds
          )
          rows.map(_.key) should have size expectedKeys.size.toLong
          rows.map(_.key).toSet shouldBe expectedKeys
          rows.map(_.sequenceNumber.value).distinct shouldBe (1L to lastSeq).toVector
        }
        batchReads.get() shouldBe 33
        requestedKeys.get().size shouldBe (if (legacyCopy) 3202 else 1601)
        requestedKeys.get().toSet shouldBe expectedKeys
        nonConsistentReads.get() shouldBe 0
        mutations.get() shouldBe 0
      }
    }

    "batch discovery covers 100 physical keys and retries an unprocessed legacy key" in {
      import system.dispatcher
      val adapter          = newJournalAdapter()
      val store            = legacyStore(adapter)
      val p                = PersistenceId("batch-unprocessed-legacy")
      val pendingKey       = legacyKey(p, 25L, legacy = true)
      val canonicalPending = RowKey(pendingKey.table, pendingKey.values.sorted)
      val batchReads       = new AtomicInteger(0)
      val maxBatchKeys     = new AtomicInteger(0)
      val pointReads       = new AtomicInteger(0)
      val unprocessedSent  = new AtomicBoolean(false)
      val unprocessedAdapter = new DdbClientAdapter {
        override def capabilities: CapabilityProfile                                 = adapter.capabilities
        override def close(): Unit                                                   = adapter.close()
        override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = adapter.queryAll(query)
        override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
          case _: Operation.Get =>
            pointReads.incrementAndGet()
            adapter.run(operation)
          case batch: Operation.BatchGet =>
            batchReads.incrementAndGet()
            if (batch.keys.size > maxBatchKeys.get()) maxBatchKeys.set(batch.keys.size)
            val markUnprocessed = batch.keys.contains(canonicalPending) && unprocessedSent.compareAndSet(false, true)
            adapter.run(batch).map {
              case OperationResult.BatchItems(items, unprocessed) if markUnprocessed =>
                OperationResult.BatchItems(
                  items.filterNot { item =>
                    JournalTestSupport.schema.tableSpec
                      .keyOf(item).toOption
                      .map(key => RowKey(key.table, key.values.sorted))
                      .contains(canonicalPending)
                  },
                  unprocessed :+ canonicalPending
                )
              case other => other
            }
          case other => adapter.run(other)
        }
      }
      val batchedStore = legacyStore(unprocessedAdapter)
      (1L to 50L).foreach(seq => seedLegacyRow(adapter, store, p, seq, SoftCell))
      seedLegacyRow(adapter, store, p, 51L, LiveCell)
      val live51 = rowFor(p, 51L, LiveCell).get

      val discovered = Await.result(
        DeleteDiscovery
          .discoverForSoftDelete(
            persistenceId = p,
            toSequenceNr = 51L,
            gsiLiveRows = Vector(live51),
            strongReader = batchedStore.asDeleteStrongRowReads,
            headEnabled = false,
            headSequenceNr = _ => Source.single(None),
            limits = DeleteDiscovery.Limits.default(512)
          )
          .runWith(Sink.head),
        30.seconds
      )

      discovered.map(_.sequenceNumber.value) shouldBe Vector(51L)
      maxBatchKeys.get() shouldBe 100
      batchReads.get() shouldBe 3
      pointReads.get() shouldBe 0
    }

    "large Soft history still detects an unobserved Live legacy copy" in {
      import system.dispatcher
      val baseAdapter = newJournalAdapter()
      val baseStore   = legacyStore(baseAdapter)
      val p           = PersistenceId("large-soft-with-lagging-legacy")
      val hiddenKey   = legacyKey(p, 2049L, legacy = true)
      val laggingAdapter = new DdbClientAdapter {
        override def capabilities: CapabilityProfile = baseAdapter.capabilities
        override def close(): Unit                   = baseAdapter.close()
        override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] =
          baseAdapter
            .queryAll(query).filterNot(item => JournalTestSupport.schema.tableSpec.keyOf(item) == Right(hiddenKey))
        override def run(operation: Operation): Source[OperationResult, NotUsed] =
          operation match {
            case query: Operation.Query if query.index.isDefined =>
              baseAdapter.run(query).map {
                case OperationResult.Items(items, lastKey) =>
                  OperationResult.Items(
                    items.filterNot(item => JournalTestSupport.schema.tableSpec.keyOf(item) == Right(hiddenKey)),
                    lastKey
                  )
                case other => other
              }
            case other => baseAdapter.run(other)
          }
      }
      val store = legacyStore(laggingAdapter)
      (1L to 2051L).foreach { seq =>
        val state = if (seq == 1L || seq == 2051L) LiveCell else SoftCell
        seedLegacyRow(baseAdapter, baseStore, p, seq, state)
      }
      seedLegacyRow(baseAdapter, baseStore, p, 2049L, LiveCell, legacy = true)
      val liveRows = Vector(1L, 2051L).map(seq => rowFor(p, seq, LiveCell).get)

      val discovered = Await.result(
        DeleteDiscovery
          .discoverForSoftDelete(
            persistenceId = p,
            toSequenceNr = 2051L,
            gsiLiveRows = liveRows,
            strongReader = store.asDeleteStrongRowReads,
            headEnabled = false,
            headSequenceNr = _ => Source.single(None),
            limits = DeleteDiscovery.Limits.default(512)
          )
          .runWith(Sink.head),
        30.seconds
      )

      discovered.map(_.sequenceNumber.value) shouldBe Vector(1L, 2049L, 2051L)
      discovered.find(_.sequenceNumber.value == 2049L).map(_.deleted) shouldBe Some(false)
    }

    "soft and hard discovery confirm an unobserved legacy copy when the current Live copy is GSI-visible" in {
      import system.dispatcher
      for (softDelete <- Seq(true, false)) {
        val baseAdapter = newJournalAdapter()
        val baseStore   = legacyStore(baseAdapter)
        val p           = PersistenceId(s"visible-current-hidden-legacy-$softDelete")
        val hiddenKey   = legacyKey(p, 1L, legacy = true)
        seedLegacyRow(baseAdapter, baseStore, p, 1L, LiveCell)
        seedLegacyRow(baseAdapter, baseStore, p, 1L, LiveCell, legacy = true)
        val batchReads = new AtomicInteger(0)
        val batchKeys  = new AtomicInteger(0)
        val adapter = new DdbClientAdapter {
          override def capabilities: CapabilityProfile = baseAdapter.capabilities
          override def close(): Unit                   = baseAdapter.close()
          override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] =
            baseAdapter
              .queryAll(query).filterNot(item => JournalTestSupport.schema.tableSpec.keyOf(item) == Right(hiddenKey))
          override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
            case query: Operation.Query if query.index.isDefined =>
              baseAdapter.run(query).map {
                case OperationResult.Items(items, lastKey) =>
                  OperationResult.Items(
                    items.filterNot(item => JournalTestSupport.schema.tableSpec.keyOf(item) == Right(hiddenKey)),
                    lastKey
                  )
                case other => other
              }
            case batch: Operation.BatchGet =>
              batchReads.incrementAndGet()
              batchKeys.addAndGet(batch.keys.size)
              baseAdapter.run(batch)
            case other => baseAdapter.run(other)
          }
        }
        val store = legacyStore(adapter)
        if (softDelete) {
          val discovered = Await.result(
            DeleteDiscovery
              .discoverForSoftDelete(
                persistenceId = p,
                toSequenceNr = 1L,
                gsiLiveRows = Vector(rowFor(p, 1L, LiveCell).get),
                strongReader = store.asDeleteStrongRowReads,
                headEnabled = false,
                headSequenceNr = _ => Source.single(None),
                limits = DeleteDiscovery.Limits.default(512)
              )
              .runWith(Sink.head),
            5.seconds
          )
          discovered.map(_.sequenceNumber.value) shouldBe Vector(1L)
          discovered.map(_.deleted) shouldBe Vector(false)
        } else {
          val observed = Await.result(store.readAllRowsWithKeys(p, SequenceNumber(1L)).runWith(Sink.head), 5.seconds)
          observed.map(_.key) shouldBe Vector(legacyKey(p, 1L, legacy = false))
          val discovered = Await.result(
            DeleteDiscovery
              .discoverForHardDelete(
                persistenceId = p,
                toSequenceNr = 1L,
                gsiObserved = observed,
                strongReader = store.asDeleteStrongRowReads,
                headEnabled = false,
                headSequenceNr = _ => Source.single(None),
                limits = DeleteDiscovery.Limits.default(512)
              )
              .runWith(Sink.head),
            5.seconds
          )
          discovered.map(_.key).toSet shouldBe Set(legacyKey(p, 1L, legacy = false), hiddenKey)
        }
        withClue(s"softDelete=$softDelete") {
          batchReads.get() shouldBe 1
          batchKeys.get() shouldBe 2
        }
      }
    }

    "hard delete checks soft-only GSI sequence numbers strongly to catch lagging live copies (highest and lower)" in {
      // Highest position: 1 Live (GSI), 2 Soft (GSI) + lagging Live copy under another derivable key
      val initHigh = Map(1L -> LiveCell, 2L -> SoftCell)
      val driverHigh = new LaggingInMemoryJournalDriver(
        system,
        initHigh,
        visibleInGsi = Set(1L, 2L),
        headEnabled = false,
        extraLiveCopyBySeq = Set(2L)
      )
      val daoHigh = buildDao(driverHigh, softDelete = false, headEnabled = false)
      try {
        Await.result(daoHigh.deleteMessages(pid, SequenceNumber(2L)).runWith(Sink.head), 10.seconds)
        driverHigh.snapshotTable(1L) shouldBe AbsentCell
        driverHigh.snapshotTable(2L) shouldBe SoftCell // body-carrying soft copy preserved
        driverHigh.snapshotExtraLiveCopies should not contain 2L
      } finally {
        daoHigh.dispose()
        currentDriverRef.set(null)
      }

      // Lower position: 1 Live (GSI), 2 Soft (GSI) + lagging Live copy, 3 Live (GSI)
      val initMid = Map(1L -> LiveCell, 2L -> SoftCell, 3L -> LiveCell)
      val driverMid = new LaggingInMemoryJournalDriver(
        system,
        initMid,
        visibleInGsi = Set(1L, 2L, 3L),
        headEnabled = false,
        extraLiveCopyBySeq = Set(2L)
      )
      val daoMid = buildDao(driverMid, softDelete = false, headEnabled = false)
      try {
        Await.result(daoMid.deleteMessages(pid, SequenceNumber(3L)).runWith(Sink.head), 10.seconds)
        driverMid.snapshotTable(1L) shouldBe AbsentCell
        driverMid.snapshotTable(2L) shouldBe SoftCell
        driverMid.snapshotTable(3L) shouldBe TombstoneCell
        driverMid.snapshotExtraLiveCopies should not contain 2L
      } finally {
        daoMid.dispose()
        currentDriverRef.set(null)
      }
    }

    "prefix up to 64 exhaustively catches lagging live row 1 across absent gap 2..19 when only 20 is visible" in {
      val init: Map[Long, CellState] =
        Map(1L -> LiveCell, 20L -> LiveCell) ++ (2L to 19L).map(_ -> (AbsentCell: CellState)).toMap
      val (_, after, _) = runDelete(
        init,
        visibleInGsi = Set(20L),
        toSeq = 20L,
        softDelete = true,
        headEnabled = true
      )
      after(1L) shouldBe SoftCell
      after(20L) shouldBe SoftCell
    }

    "hard delete skips strong reads when oneAttemptLowerDeleteSupported=false and GSI already shows >= 2 eligible rows" in {
      val init = Map(5L -> LiveCell, 10L -> LiveCell)
      val driver = new LaggingInMemoryJournalDriver(
        system,
        init,
        visibleInGsi = Set(5L, 10L),
        headEnabled = false,
        oneAttemptSupported = false
      )
      val dao = buildDao(driver, softDelete = false, headEnabled = false)
      try {
        intercept[UnsupportedOperationException] {
          Await.result(dao.deleteMessages(pid, SequenceNumber(10L)).runWith(Sink.head), 10.seconds)
        }
        driver.strongReadCount shouldBe 0
        driver.snapshotTable shouldBe init
      } finally {
        dao.dispose()
        currentDriverRef.set(null)
      }
    }

    "DeleteStrongRowReads.startupWarning emits no warning when journal-row-driver-wrapper-class-name is configured" in {
      val driver = new LaggingInMemoryJournalDriver(system, Map.empty, Set.empty, headEnabled = false)
      val dao    = buildDao(driver, softDelete = true, headEnabled = false)
      try {
        val cfgWithWrapper = JournalPluginConfig(
          legacyConfigFormat = false,
          sourceConfig = ConfigFactory.empty(),
          plugInLifecycleHandlerFactoryClassName = classOf[PlugInLifecycleHandlerFactory.Default].getName,
          plugInLifecycleHandlerClassName = classOf[PlugInLifecycleHandler.Default].getName,
          v1AsyncClientFactoryClassName = classOf[DummyClientFactory].getName,
          v1SyncClientFactoryClassName = classOf[DummyClientFactory].getName,
          v1DaxAsyncClientFactoryClassName = classOf[DummyClientFactory].getName,
          v1DaxSyncClientFactoryClassName = classOf[DummyClientFactory].getName,
          v2AsyncClientFactoryClassName = classOf[DummyClientFactory].getName,
          v2SyncClientFactoryClassName = classOf[DummyClientFactory].getName,
          v2DaxAsyncClientFactoryClassName = classOf[DummyClientFactory].getName,
          v2DaxSyncClientFactoryClassName = classOf[DummyClientFactory].getName,
          v1JournalRowWriteDriverFactoryClassName = classOf[TestDriverFactory].getName,
          v1DaxJournalRowWriteDriverFactoryClassName = classOf[TestDriverFactory].getName,
          v2JournalRowWriteDriverFactoryClassName = classOf[TestDriverFactory].getName,
          v2DaxJournalRowWriteDriverFactoryClassName = classOf[TestDriverFactory].getName,
          tableName = "Journal",
          headConfig = JournalHeadConfig(
            enabled = false,
            tableName = "JournalHead",
            columnsDefConfig =
              JournalHeadColumnsDefConfig("persistence-id", "sequence-nr", "events", "sequence-nr", "message")
          ),
          columnsDefConfig = JournalColumnsDefConfig(
            ConfigFactory.empty(),
            "pkey",
            "skey",
            "persistence-id",
            "sequence-nr",
            "deleted",
            "message",
            "ordering",
            "tags"
          ),
          getJournalRowsIndexName = "GetJournalRowsIndex",
          tagSeparator = ",",
          partitionKeyResolverClassName = classOf[PartitionKeyResolver.PersistenceIdBased].getName,
          sortKeyResolverClassName = classOf[SortKeyResolver.PersistenceIdWithSeqNr].getName,
          partitionKeyResolverProviderClassName = classOf[PartitionKeyResolverProvider.Default].getName,
          sortKeyResolverProviderClassName = classOf[SortKeyResolverProvider.Default].getName,
          shardCount = 64,
          consistentRead = false,
          queueEnable = false,
          queueBufferSize = 512,
          queueOverflowStrategy = QueueOverflowStrategy.Fail,
          queueParallelism = 1,
          writeParallelism = 16,
          writeBackoffConfig = JournalTestSupport.disabledBackoff,
          queryBatchSize = 512,
          replayBatchSize = 512,
          replayBatchRefreshInterval = None,
          readBackoffConfig = JournalTestSupport.disabledBackoff,
          softDeleted = true,
          metricsReporterProviderClassName = classOf[MetricsReporterProvider.Default].getName,
          metricsReporterClassName = None,
          traceReporterProviderClassName = classOf[TraceReporterProvider.Default].getName,
          traceReporterClassName = None,
          clientConfig = DynamoDBClientConfig.fromConfig(
            ConfigFactory.load().getConfig("j5ik2o.dynamo-db-defaults.dynamo-db-client"),
            legacyConfigFormat = false
          ),
          journalRowDriverWrapperClassName = Some("com.example.Wrapper")
        )
        DeleteStrongRowReads.startupWarning(cfgWithWrapper, driver) shouldBe None
      } finally {
        dao.dispose()
        currentDriverRef.set(null)
      }
    }

    "soft delete catches Shape B interior hole lag (1..5 live, GSI sees 1,2,3,5)" in {
      val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
      val (_, after, _) =
        runDelete(init, visibleInGsi = Set(1L, 2L, 3L, 5L), toSeq = 5L, softDelete = true, headEnabled = false)
      (1L to 5L).foreach { seq =>
        withClue(s"seq=$seq") { after(seq) shouldBe SoftCell }
      }
    }

    "soft delete catches all lagging rows when GSI returns empty" in {
      val init          = (1L to 3L).map(_ -> (LiveCell: CellState)).toMap
      val (_, after, _) = runDelete(init, visibleInGsi = Set.empty, toSeq = 3L, softDelete = true, headEnabled = false)
      (1L to 3L).foreach { seq =>
        withClue(s"seq=$seq") { after(seq) shouldBe SoftCell }
      }
    }

    "hard delete catches Shape A tail lag and places tombstone at true highest (5, not 3)" in {
      val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
      val (_, after, _) =
        runDelete(init, visibleInGsi = Set(1L, 2L, 3L), toSeq = 5L, softDelete = false, headEnabled = false)
      after(5L) shouldBe TombstoneCell
      (1L to 4L).foreach { seq =>
        withClue(s"seq=$seq") { after(seq) shouldBe AbsentCell }
      }
    }

    "hard delete catches Shape B interior hole lag (4) below visible highest (5)" in {
      val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
      val (_, after, _) =
        runDelete(init, visibleInGsi = Set(1L, 2L, 3L, 5L), toSeq = 5L, softDelete = false, headEnabled = false)
      after(5L) shouldBe TombstoneCell
      (1L to 4L).foreach { seq =>
        withClue(s"seq=$seq") { after(seq) shouldBe AbsentCell }
      }
    }

    "hard delete preserves lagging body-carrying Soft row (PR #1077 H8 + #1070)" in {
      val init = Map(1L -> LiveCell, 2L -> LiveCell, 3L -> SoftCell, 4L -> LiveCell)
      val (_, after, _) =
        runDelete(init, visibleInGsi = Set(1L, 2L), toSeq = 4L, softDelete = false, headEnabled = false)
      after(1L) shouldBe AbsentCell
      after(2L) shouldBe AbsentCell
      after(3L) shouldBe SoftCell
      after(4L) shouldBe TombstoneCell
    }

    "soft and hard delete with Long.MaxValue and head.enabled=false catch lagging tail via forward probe" in {
      val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
      val (_, afterSoft, _) =
        runDelete(init, visibleInGsi = Set(1L, 2L, 3L), toSeq = Long.MaxValue, softDelete = true, headEnabled = false)
      (1L to 5L).foreach(seq => afterSoft(seq) shouldBe SoftCell)

      val (_, afterHard, _) =
        runDelete(init, visibleInGsi = Set(1L, 2L, 3L), toSeq = Long.MaxValue, softDelete = false, headEnabled = false)
      afterHard(5L) shouldBe TombstoneCell
      (1L to 4L).foreach(seq => afterHard(seq) shouldBe AbsentCell)
    }

    "finite toSeq with toSeq - gsiMax > 64 uses forward probe and stops after consecutive Absent limit" in {
      val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
      val (_, after, reads) =
        runDelete(init, visibleInGsi = Set(1L, 2L, 3L), toSeq = 1000L, softDelete = true, headEnabled = false)
      (1L to 5L).foreach(seq => after(seq) shouldBe SoftCell)
      // Confirm visible 1..3, then probe 4 (Live), 5 (Live), 6 (Absent), 7 (Absent); never scan up to 1000.
      reads shouldBe 7
    }

    "large soft-deleted prefix stops backward probe after one backward read" in {
      val init =
        (1L to 1000L).map(_ -> (SoftCell: CellState)).toMap ++
        (1001L to 1005L).map(_ -> (LiveCell: CellState)).toMap
      val (_, after, reads) =
        runDelete(
          init,
          visibleInGsi = (1L to 1000L).toSet ++ Set(1001L, 1002L, 1003L, 1004L, 1005L),
          toSeq = 1005L,
          softDelete = true,
          headEnabled = false
        )
      (1001L to 1005L).foreach(seq => after(seq) shouldBe SoftCell)
      // Confirm visible 1001..1005, then check only 1000 backward -> Soft -> stops immediately.
      reads shouldBe 6
    }

    "head.enabled=true with Long.MaxValue catches all lagging rows even when GSI is empty across gaps" in {
      val init = Map(1L -> LiveCell, 2L -> AbsentCell, 3L -> AbsentCell, 4L -> LiveCell)
      val (_, afterSoft, _) =
        runDelete(init, visibleInGsi = Set.empty, toSeq = Long.MaxValue, softDelete = true, headEnabled = true)
      afterSoft(1L) shouldBe SoftCell
      afterSoft(4L) shouldBe SoftCell

      val (_, afterHard, _) =
        runDelete(init, visibleInGsi = Set.empty, toSeq = Long.MaxValue, softDelete = false, headEnabled = true)
      afterHard(1L) shouldBe AbsentCell
      afterHard(4L) shouldBe TombstoneCell
    }

    "retries transient Unknown strong reads and succeeds when resolved within limit" in {
      val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
      val (_, after, _) = runDelete(
        init,
        visibleInGsi = Set(1L, 2L, 3L),
        toSeq = 5L,
        softDelete = true,
        headEnabled = false,
        unknownBudgetBySeq = Map(4L -> 2)
      )
      (1L to 5L).foreach(seq => after(seq) shouldBe SoftCell)
    }

    "fails closed with zero base-table mutations when Unknown persists past retry cap" in {
      val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
      for (softDelete <- Seq(true, false)) {
        val driver = new LaggingInMemoryJournalDriver(
          system,
          init,
          visibleInGsi = Set(1L, 2L, 3L),
          headEnabled = false,
          unknownBudgetBySeq = Map(4L -> 10)
        )
        val dao = buildDao(driver, softDelete = softDelete, headEnabled = false)
        try {
          val ex = intercept[IllegalStateException] {
            Await.result(dao.deleteMessages(pid, SequenceNumber(5L)).runWith(Sink.head), 10.seconds)
          }
          ex.getMessage should include("Unknown")
          driver.snapshotTable shouldBe init
        } finally {
          dao.dispose()
          currentDriverRef.set(null)
        }
      }
    }

    "batch discovery fails without mutation when a physical-key Unknown persists" in {
      val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
      for {
        softDelete <- Seq(true, false)
        unknownSeq <- Seq(1L, 4L)
      } {
        val driver = new BatchLaggingInMemoryJournalDriver(
          system,
          init,
          gsiVisible = Set(1L, 2L, 3L),
          unknownBySeq = Map(unknownSeq -> 10)
        )
        val dao = buildDao(driver, softDelete = softDelete, headEnabled = false)
        try {
          val ex = intercept[IllegalStateException] {
            Await.result(dao.deleteMessages(pid, SequenceNumber(5L)).runWith(Sink.head), 10.seconds)
          }
          ex.getMessage should include("batch")
          ex.getMessage should include("Unknown")
          driver.snapshotTable shouldBe init
          driver.batchCallCount shouldBe (if (unknownSeq == 1L) 4 else 5)
        } finally {
          dao.dispose()
          currentDriverRef.set(null)
        }
      }
    }

    "batch discovery exhausts its own budget without mutation" in {
      val init = (1L to 302L).map(_ -> (LiveCell: CellState)).toMap
      for (softDelete <- Seq(true, false)) {
        val driver = new BatchLaggingInMemoryJournalDriver(
          system,
          init,
          gsiVisible = Set(1L, 302L),
          unknownBySeq = Map.empty
        )
        val dao = buildDao(driver, softDelete = softDelete, headEnabled = false, queryBatchSize = 1)
        try {
          val ex = intercept[IllegalStateException] {
            Await.result(dao.deleteMessages(pid, SequenceNumber(302L)).runWith(Sink.head), 10.seconds)
          }
          ex.getMessage should include("batch sequence-attempt budget")
          driver.snapshotTable shouldBe init
          driver.batchCallCount shouldBe 6
        } finally {
          dao.dispose()
          currentDriverRef.set(null)
        }
      }
    }

    for (softDelete <- Seq(true, false)) {
      s"batch discovery directly enumerates sparse visible sequence numbers without mutation (softDelete=$softDelete)" in {
        val init = Map(1L -> (LiveCell: CellState), Long.MaxValue -> (LiveCell: CellState))
        val driver = new BatchLaggingInMemoryJournalDriver(
          system,
          init,
          gsiVisible = Set(1L, Long.MaxValue),
          unknownBySeq = Map.empty
        )
        val dao = buildDao(driver, softDelete = softDelete, headEnabled = false, queryBatchSize = 1)
        try {
          val ex = intercept[IllegalStateException] {
            Await.result(dao.deleteMessages(pid, SequenceNumber(Long.MaxValue)).runWith(Sink.head), 10.seconds)
          }
          ex.getMessage should include("exceeded batch sequence-attempt budget of 256")
          ex.getMessage should include("batchAttempts=250")
          ex.getMessage should include("visibleRangeAttempts=2")
          ex.getMessage should include("batchPhysicalReads=6")
          driver.batchRequests shouldBe Vector(
            Vector(1L, Long.MaxValue),
            (2L to 51L).toVector,
            (52L to 101L).toVector,
            (102L to 151L).toVector,
            (152L to 201L).toVector,
            (202L to 251L).toVector
          )
          driver.batchCallCount shouldBe 6
          driver.strongReadCount shouldBe 252
          driver.snapshotTable shouldBe init
        } finally {
          dao.dispose()
          currentDriverRef.set(null)
        }
      }
    }

    "missing JournalHead exhaustively completes a tail within 64 in soft and hard modes" in {
      for (softDelete <- Seq(true, false)) {
        val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
        val driver = new LaggingInMemoryJournalDriver(
          system,
          init,
          visibleInGsi = Set(1L, 2L, 3L),
          headEnabled = true,
          headPresent = false
        )
        val dao = buildDao(driver, softDelete = softDelete, headEnabled = true)
        try {
          Await.result(dao.deleteMessages(pid, SequenceNumber(5L)).runWith(Sink.head), 10.seconds)
          if (softDelete) {
            (1L to 5L).foreach(seq => driver.snapshotTable(seq) shouldBe SoftCell)
          } else {
            (1L to 4L).foreach(seq => driver.snapshotTable(seq) shouldBe AbsentCell)
            driver.snapshotTable(5L) shouldBe TombstoneCell
          }
          driver.strongReadCount shouldBe 5
        } finally {
          dao.dispose()
          currentDriverRef.set(null)
        }
      }
    }

    "missing JournalHead exhaustively completes the 64-row tail above a visible GSI maximum" in {
      for (softDelete <- Seq(true, false)) {
        val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
        val driver = new LaggingInMemoryJournalDriver(
          system,
          init,
          visibleInGsi = Set(1L, 2L, 3L),
          headEnabled = true,
          headPresent = false
        )
        val dao = buildDao(driver, softDelete = softDelete, headEnabled = true)
        try {
          Await.result(dao.deleteMessages(pid, SequenceNumber(67L)).runWith(Sink.head), 10.seconds)
          if (softDelete) {
            (1L to 5L).foreach(seq => driver.snapshotTable(seq) shouldBe SoftCell)
          } else {
            (1L to 4L).foreach(seq => driver.snapshotTable(seq) shouldBe AbsentCell)
            driver.snapshotTable(5L) shouldBe TombstoneCell
          }
          driver.strongReadCount shouldBe 67
        } finally {
          dao.dispose()
          currentDriverRef.set(null)
        }
      }
    }

    "missing JournalHead fails before mutation when the tail above a visible GSI maximum exceeds 64" in {
      for (softDelete <- Seq(true, false)) {
        val init = (1L to 5L).map(_ -> (LiveCell: CellState)).toMap
        val driver = new LaggingInMemoryJournalDriver(
          system,
          init,
          visibleInGsi = Set(1L, 2L, 3L),
          headEnabled = true,
          headPresent = false
        )
        val dao = buildDao(driver, softDelete = softDelete, headEnabled = true)
        try {
          val ex = intercept[IllegalStateException] {
            Await.result(dao.deleteMessages(pid, SequenceNumber(68L)).runWith(Sink.head), 10.seconds)
          }
          ex.getMessage should include("tail gap 65 exceeds the exhaustive limit of 64")
          driver.snapshotTable shouldBe init
          driver.strongReadCount shouldBe 3
        } finally {
          dao.dispose()
          currentDriverRef.set(null)
        }
      }
    }

    "missing JournalHead exhaustively completes an empty GSI at the 64 boundary" in {
      for (softDelete <- Seq(true, false)) {
        val init = Map(1L -> (LiveCell: CellState), 64L -> (LiveCell: CellState))
        val driver = new LaggingInMemoryJournalDriver(
          system,
          init,
          visibleInGsi = Set.empty,
          headEnabled = true,
          headPresent = false
        )
        val dao = buildDao(driver, softDelete = softDelete, headEnabled = true)
        try {
          Await.result(dao.deleteMessages(pid, SequenceNumber(64L)).runWith(Sink.head), 10.seconds)
          if (softDelete) {
            driver.snapshotTable(1L) shouldBe SoftCell
            driver.snapshotTable(64L) shouldBe SoftCell
          } else {
            driver.snapshotTable(1L) shouldBe AbsentCell
            driver.snapshotTable(64L) shouldBe TombstoneCell
          }
          driver.strongReadCount shouldBe 64
        } finally {
          dao.dispose()
          currentDriverRef.set(null)
        }
      }
    }

    "missing JournalHead preserves the empty-id no-op within the bounded fallback" in {
      val driver = new LaggingInMemoryJournalDriver(
        system,
        Map.empty,
        visibleInGsi = Set.empty,
        headEnabled = true,
        headPresent = false
      )
      val dao = buildDao(driver, softDelete = true, headEnabled = true)
      try {
        Await.result(dao.deleteMessages(pid, SequenceNumber(64L)).runWith(Sink.head), 10.seconds) shouldBe 0L
        driver.snapshotTable shouldBe empty
      } finally {
        dao.dispose()
        currentDriverRef.set(null)
      }
    }

    "missing JournalHead fails before mutation outside the bounded fallback, including Long.MaxValue" in {
      for {
        toSeq <- Seq(65L, Long.MaxValue)
        softDelete <- Seq(true, false)
      } {
        val init = Map(1L -> (LiveCell: CellState))
        val driver = new LaggingInMemoryJournalDriver(
          system,
          init,
          visibleInGsi = Set.empty,
          headEnabled = true,
          headPresent = false
        )
        val dao = buildDao(driver, softDelete = softDelete, headEnabled = true)
        try {
          val ex = intercept[IllegalStateException] {
            Await.result(dao.deleteMessages(pid, SequenceNumber(toSeq)).runWith(Sink.head), 10.seconds)
          }
          ex.getMessage should include("JournalHead")
          ex.getMessage should include("missing")
          driver.snapshotTable shouldBe init
        } finally {
          dao.dispose()
          currentDriverRef.set(null)
        }
      }
    }

    "missing JournalHead rejects an empty out-of-range id that previously returned success" in {
      for {
        toSeq <- Seq(65L, Long.MaxValue)
        softDelete <- Seq(true, false)
      } {
        val driver = new LaggingInMemoryJournalDriver(
          system,
          Map.empty,
          visibleInGsi = Set.empty,
          headEnabled = true,
          headPresent = false
        )
        val dao = buildDao(driver, softDelete = softDelete, headEnabled = true)
        try {
          val ex = intercept[IllegalStateException] {
            Await.result(dao.deleteMessages(pid, SequenceNumber(toSeq)).runWith(Sink.head), 10.seconds)
          }
          ex.getMessage should include("JournalHead is missing")
          driver.snapshotTable shouldBe empty
        } finally {
          dao.dispose()
          currentDriverRef.set(null)
        }
      }
    }

    "fails closed with the identical injected JournalHead failure and zero base-table mutations" in {
      val init     = (1L to 4L).map(_ -> (LiveCell: CellState)).toMap
      val sentinel = new RuntimeException("caller-supplied JournalHead failure")
      val driver = new LaggingInMemoryJournalDriver(
        system,
        init,
        visibleInGsi = Set(1L, 2L),
        headEnabled = true,
        headReadFailure = Some(sentinel)
      )
      val dao = buildDao(driver, softDelete = false, headEnabled = true)
      try {
        val ex = intercept[RuntimeException] {
          Await.result(dao.deleteMessages(pid, SequenceNumber(Long.MaxValue)).runWith(Sink.head), 10.seconds)
        }
        Iterator.iterate(ex: Throwable)(_.getCause).takeWhile(_ != null).exists(_ eq sentinel) shouldBe true
        driver.snapshotTable shouldBe init
      } finally {
        dao.dispose()
        currentDriverRef.set(null)
      }
    }

    "fails closed with zero base-table mutations when strong read budget is exhausted" in {
      // queryBatchSize = 1 -> maxStrongReads = 64; create 70 lagging interior holes
      val init = Map(1L -> LiveCell, 75L -> LiveCell) ++ (2L to 74L).map(_ -> (LiveCell: CellState)).toMap
      val driver = new LaggingInMemoryJournalDriver(
        system,
        init,
        visibleInGsi = Set(1L, 75L),
        headEnabled = false
      )
      val dao = buildDao(driver, softDelete = true, headEnabled = false, queryBatchSize = 1)
      try {
        val ex = intercept[IllegalStateException] {
          Await.result(dao.deleteMessages(pid, SequenceNumber(75L)).runWith(Sink.head), 10.seconds)
        }
        ex.getMessage should include("budget")
        driver.snapshotTable shouldBe init
        driver.strongReadCount should be <= 64
      } finally {
        dao.dispose()
        currentDriverRef.set(null)
      }
    }

    "JournalRowStore.readRowForDeleteStrongly classifies Live, Soft, Tombstone, Absent, legacy copies, and Unknown" in {
      val adapter = new InMemoryDdbAdapter(
        Map(
          JournalTestSupport.schema.table -> Vector(
            JournalTestSupport.schema.partitionKey,
            JournalTestSupport.schema.sortKey
          )
        )
      )
      val legacyResolver = new PartitionKeyResolver with PartitionKeyResolver.LegacyKeys {
        override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
          PartitionKey(s"cur-${persistenceId.asString}")
        override def resolveLegacy(persistenceId: PersistenceId): Option[PartitionKey] =
          Some(PartitionKey(s"leg-${persistenceId.asString}"))
      }
      val store = new JournalRowStore(
        schema = JournalTestSupport.schema,
        partitionKeyResolver = legacyResolver,
        sortKeyResolver = JournalTestSupport.sortKeyResolver,
        adapter = adapter,
        queryBatchSize = 16,
        consistentRead = false,
        batchWriteLimit = 25,
        readBackoffConfig = JournalTestSupport.disabledBackoff,
        writeBackoffConfig = JournalTestSupport.disabledBackoff,
        headConfig = None
      )

      def makeKey(pkey: String, seq: Long): RowKey =
        RowKey(
          JournalTestSupport.schema.table,
          AttributeMap(
            Vector(
              JournalTestSupport.schema.partitionKey -> DdbValue.Str(pkey),
              JournalTestSupport.schema.sortKey      -> DdbValue.Str("%019d".format(seq))
            )
          )
        )

      def putDirect(key: RowKey, row: JournalRow): Unit = {
        val item = store.rowCodec.encode(row, key)
        Await.result(
          adapter.run(Operation.Put(JournalTestSupport.schema.table, item, None)).runWith(Sink.head),
          5.seconds
        )
      }

      val p   = PersistenceId("store-pid-1")
      val k1c = makeKey(s"cur-${p.asString}", 1L)
      val k1l = makeKey(s"leg-${p.asString}", 1L)
      val k2c = makeKey(s"cur-${p.asString}", 2L)
      val k3c = makeKey(s"cur-${p.asString}", 3L)

      putDirect(k1c, JournalTestSupport.row(p, 1L, "ev-1", deleted = false))
      putDirect(k1l, JournalTestSupport.row(p, 1L, "ev-1-leg", deleted = true))
      putDirect(k2c, JournalRow(p, SequenceNumber(2L), deleted = true, Array.emptyByteArray, 0L))
      // Foreign pid under key 3
      putDirect(k3c, JournalTestSupport.row(PersistenceId("other-pid"), 3L, "foreign", deleted = false))

      val r1 = Await.result(store.readRowForDeleteStrongly(p, SequenceNumber(1L)).runWith(Sink.head), 5.seconds)
      r1 match {
        case DeleteStrongRowResult.Present(rows) =>
          rows.size shouldBe 2
          rows.exists { case (row, _) => !row.deleted && row.message.nonEmpty } shouldBe true
          rows.exists { case (row, _) => row.deleted && row.message.nonEmpty } shouldBe true
        case other => fail(s"expected Present with 2 rows, got $other")
      }

      val r2 = Await.result(store.readRowForDeleteStrongly(p, SequenceNumber(2L)).runWith(Sink.head), 5.seconds)
      r2 match {
        case DeleteStrongRowResult.Present(rows) =>
          rows.size shouldBe 1
          rows.head._1.deleted shouldBe true
          rows.head._1.message shouldBe empty
        case other => fail(s"expected Present tombstone, got $other")
      }

      val r3 = Await.result(store.readRowForDeleteStrongly(p, SequenceNumber(3L)).runWith(Sink.head), 5.seconds)
      r3 shouldBe DeleteStrongRowResult.Absent

      val r4 = Await.result(store.readRowForDeleteStrongly(p, SequenceNumber(4L)).runWith(Sink.head), 5.seconds)
      r4 shouldBe DeleteStrongRowResult.Absent

      // If one key fails while the other succeeds, combined result MUST be Unknown (never Present or Absent).
      val flakyAdapter = new DdbClientAdapter {
        override def capabilities: CapabilityProfile = adapter.capabilities
        override def close(): Unit                   = adapter.close()
        override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] =
          adapter.queryAll(query)
        override def run(operation: Operation): Source[OperationResult, NotUsed] =
          operation match {
            case Operation.Get(_, key, _) if key == k1l =>
              Source.failed(new RuntimeException("legacy key read throttled"))
            case other =>
              adapter.run(other)
          }
      }
      val flakyStore = new JournalRowStore(
        schema = JournalTestSupport.schema,
        partitionKeyResolver = legacyResolver,
        sortKeyResolver = JournalTestSupport.sortKeyResolver,
        adapter = flakyAdapter,
        queryBatchSize = 16,
        consistentRead = false,
        batchWriteLimit = 25,
        readBackoffConfig = JournalTestSupport.disabledBackoff,
        writeBackoffConfig = JournalTestSupport.disabledBackoff,
        headConfig = None
      )
      val r1Flaky =
        Await.result(flakyStore.readRowForDeleteStrongly(p, SequenceNumber(1L)).runWith(Sink.head), 5.seconds)
      r1Flaky shouldBe a[DeleteStrongRowResult.Unknown]
    }

    "dual-copy soft delete does not skip a sequence number whose only GSI-deleted copy is on a legacy key (#1070 review)" in {
      import system.dispatcher
      val adapter = new InMemoryDdbAdapter(
        Map(
          JournalTestSupport.schema.table -> Vector(
            JournalTestSupport.schema.partitionKey,
            JournalTestSupport.schema.sortKey
          )
        )
      )
      val legacyResolver = new PartitionKeyResolver with PartitionKeyResolver.LegacyKeys {
        override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
          PartitionKey(s"cur-${persistenceId.asString}")
        override def resolveLegacy(persistenceId: PersistenceId): Option[PartitionKey] =
          Some(PartitionKey(s"leg-${persistenceId.asString}"))
      }

      def makeKey(pkey: String, seq: Long): RowKey =
        RowKey(
          JournalTestSupport.schema.table,
          AttributeMap(
            Vector(
              JournalTestSupport.schema.partitionKey -> DdbValue.Str(pkey),
              JournalTestSupport.schema.sortKey      -> DdbValue.Str("%019d".format(seq))
            )
          )
        )

      val p   = PersistenceId("dual-copy-soft-pid")
      val k1c = makeKey(s"cur-${p.asString}", 1L)
      val k2c = makeKey(s"cur-${p.asString}", 2L)
      val k2l = makeKey(s"leg-${p.asString}", 2L)
      val k3c = makeKey(s"cur-${p.asString}", 3L)

      // Hide k2c from GSI queries to simulate GSI lag on the current-key Live copy of seq 2.
      val laggingGsiAdapter = new DdbClientAdapter {
        override def capabilities: CapabilityProfile = adapter.capabilities
        override def close(): Unit                   = adapter.close()
        override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] =
          adapter.queryAll(query).filterNot(item => JournalTestSupport.schema.tableSpec.keyOf(item) == Right(k2c))
        override def run(operation: Operation): Source[OperationResult, NotUsed] =
          operation match {
            case q: Operation.Query if q.index.isDefined =>
              adapter.run(q).map {
                case OperationResult.Items(items, lastKey) =>
                  OperationResult.Items(
                    items.filterNot(item => JournalTestSupport.schema.tableSpec.keyOf(item) == Right(k2c)),
                    lastKey
                  )
                case other => other
              }
            case other => adapter.run(other)
          }
      }

      val store = new JournalRowStore(
        schema = JournalTestSupport.schema,
        partitionKeyResolver = legacyResolver,
        sortKeyResolver = JournalTestSupport.sortKeyResolver,
        adapter = laggingGsiAdapter,
        queryBatchSize = 16,
        consistentRead = false,
        batchWriteLimit = 25,
        readBackoffConfig = JournalTestSupport.disabledBackoff,
        writeBackoffConfig = JournalTestSupport.disabledBackoff,
        headConfig = None
      )

      def putDirect(key: RowKey, row: JournalRow): Unit = {
        val item = store.rowCodec.encode(row, key)
        Await.result(
          adapter.run(Operation.Put(JournalTestSupport.schema.table, item, None)).runWith(Sink.head),
          5.seconds
        )
      }

      val row1 = JournalTestSupport.row(p, 1L, "ev-1", deleted = false)
      val row2 = JournalTestSupport.row(p, 2L, "ev-2-cur-live", deleted = false)
      val row3 = JournalTestSupport.row(p, 3L, "ev-3", deleted = false)
      putDirect(k1c, row1)
      putDirect(k2l, JournalTestSupport.row(p, 2L, "ev-2-leg-soft", deleted = true))
      putDirect(k2c, row2)
      putDirect(k3c, row3)

      // Only the legacy key of seq 2 is deleted in GSI; current key is lagging Live.
      // getDeletedSequenceNumbersInRange MUST NOT mark seq 2 as fully deleted.
      val deletedInGap = Await.result(
        store.getDeletedSequenceNumbersInRange(p, SequenceNumber(1L), SequenceNumber(3L)).runWith(Sink.head),
        5.seconds
      )
      deletedInGap should not contain 2L

      // discoverForSoftDelete must strongly read seq 2 and discover the lagging current-key Live copy.
      val discovered = Await.result(
        DeleteDiscovery
          .discoverForSoftDelete(
            persistenceId = p,
            toSequenceNr = 3L,
            gsiLiveRows = Seq(row1, row3),
            strongReader = store.asDeleteStrongRowReads,
            headEnabled = false,
            headSequenceNr = _ => Source.single(None),
            limits = DeleteDiscovery.Limits.default(16)
          )
          .runWith(Sink.head),
        5.seconds
      )
      discovered.map(_.sequenceNumber.value) shouldBe Vector(1L, 2L, 3L)

      // Once BOTH derivable keys (current + legacy) are deleted in GSI, seq 2 IS confirmed deleted.
      putDirect(k2c, row2.withDeleted)
      val fullGsiStore = new JournalRowStore(
        schema = JournalTestSupport.schema,
        partitionKeyResolver = legacyResolver,
        sortKeyResolver = JournalTestSupport.sortKeyResolver,
        adapter = adapter,
        queryBatchSize = 16,
        consistentRead = false,
        batchWriteLimit = 25,
        readBackoffConfig = JournalTestSupport.disabledBackoff,
        writeBackoffConfig = JournalTestSupport.disabledBackoff,
        headConfig = None
      )
      val bothDeleted = Await.result(
        fullGsiStore.getDeletedSequenceNumbersInRange(p, SequenceNumber(1L), SequenceNumber(3L)).runWith(Sink.head),
        5.seconds
      )
      bothDeleted should contain(2L)

      // Single derivable key (no legacy key): one GSI-deleted copy at currentKey confirms seq 2 is deleted.
      val singleKeyResolver = new PartitionKeyResolver {
        override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
          PartitionKey(s"cur-${persistenceId.asString}")
      }
      val singleKeyStore = new JournalRowStore(
        schema = JournalTestSupport.schema,
        partitionKeyResolver = singleKeyResolver,
        sortKeyResolver = JournalTestSupport.sortKeyResolver,
        adapter = adapter,
        queryBatchSize = 16,
        consistentRead = false,
        batchWriteLimit = 25,
        readBackoffConfig = JournalTestSupport.disabledBackoff,
        writeBackoffConfig = JournalTestSupport.disabledBackoff,
        headConfig = None
      )
      val singleKeyDeleted = Await.result(
        singleKeyStore.getDeletedSequenceNumbersInRange(p, SequenceNumber(1L), SequenceNumber(3L)).runWith(Sink.head),
        5.seconds
      )
      singleKeyDeleted should contain(2L)
    }

    "interior hole discovery handles gsiMin == gsiMax == Long.MaxValue without Long overflow (#1070 review)" in {
      import system.dispatcher
      val p      = PersistenceId("max-long-pid")
      val maxSeq = Long.MaxValue
      val maxRow = JournalTestSupport.row(p, maxSeq, "ev-max", deleted = false)
      val maxKey = RowKey(
        JournalTestSupport.schema.table,
        AttributeMap(
          Vector(
            JournalTestSupport.schema.partitionKey -> DdbValue.Str(p.asString),
            JournalTestSupport.schema.sortKey      -> DdbValue.Str("%019d".format(maxSeq))
          )
        )
      )

      val strongReads = new java.util.concurrent.atomic.AtomicInteger(0)
      val reader = new DeleteStrongRowReads {
        override private[dynamodb] def readRowForDeleteStrongly(
            persistenceId: PersistenceId,
            sequenceNumber: SequenceNumber
        ): Source[DeleteStrongRowResult, NotUsed] = {
          strongReads.incrementAndGet()
          if (sequenceNumber.value == maxSeq) Source.single(DeleteStrongRowResult.Present(Vector(maxRow -> maxKey)))
          else Source.single(DeleteStrongRowResult.Absent)
        }
        override private[dynamodb] def highestSequenceNrUpTo(
            persistenceId: PersistenceId,
            toSequenceNr: SequenceNumber
        ): Source[Option[Long], NotUsed] = Source.single(Some(maxSeq))
        override private[dynamodb] def getDeletedSequenceNumbersInRange(
            persistenceId: PersistenceId,
            fromSequenceNr: SequenceNumber,
            toSequenceNr: SequenceNumber
        ): Source[Set[Long], NotUsed] = Source.single(Set.empty)
      }

      // Case 1: Long.MaxValue is visible in the GSI and still receives a physical-copy confirmation.
      val resObserved = Await.result(
        DeleteDiscovery
          .discoverForSoftDelete(
            persistenceId = p,
            toSequenceNr = maxSeq,
            gsiLiveRows = Seq(maxRow),
            strongReader = reader,
            headEnabled = false,
            headSequenceNr = _ => Source.single(None),
            limits = DeleteDiscovery.Limits.default(16)
          )
          .runWith(Sink.head),
        5.seconds
      )
      resObserved.map(_.sequenceNumber.value) shouldBe Vector(maxSeq)
      // Confirm Long.MaxValue, then probe two Absents below it; never overflow or produce negative sequence numbers.
      strongReads.get() shouldBe 3

      // Case 2: Long.MaxValue is an unconfirmed anchor (empty gsiLiveRows, highestSequenceNrUpTo = Some(Long.MaxValue)).
      strongReads.set(0)
      val resAnchor = Await.result(
        DeleteDiscovery
          .discoverForSoftDelete(
            persistenceId = p,
            toSequenceNr = maxSeq,
            gsiLiveRows = Seq.empty,
            strongReader = reader,
            headEnabled = false,
            headSequenceNr = _ => Source.single(None),
            limits = DeleteDiscovery.Limits.default(16)
          )
          .runWith(Sink.head),
        5.seconds
      )
      resAnchor.map(_.sequenceNumber.value) shouldBe Vector(maxSeq)
      // 1 strong read on Long.MaxValue anchor + 2 Absents below Long.MaxValue.
      strongReads.get() shouldBe 3
    }

    "PBT (P1/P3/P5): guaranteed regime (head.enabled=true or toSeq - gsiMax <= 64) satisfies I1, I2, I3, idempotency" in {
      val cellGen: Gen[CellState] = Gen.oneOf(LiveCell, SoftCell, TombstoneCell, AbsentCell)
      val caseGen = for {
        n <- Gen.choose(1, 6)
        cells <- Gen.listOfN(n, cellGen)
        visFlags <- Gen.listOfN(n, Gen.oneOf(true, false))
        softDelete <- Gen.oneOf(true, false)
        headEnabled <- Gen.oneOf(true, false)
        toSeq <-
          if (headEnabled) Gen.oneOf(Gen.choose(1L, n.toLong), Gen.const(Long.MaxValue)) else Gen.choose(1L, n.toLong)
      } yield (cells, visFlags, softDelete, headEnabled, toSeq)

      val _ = org.scalacheck.Shrink.shrinkAny
      forAll(caseGen, minSuccessful(60)) { case (cells, visFlags, softDelete, headEnabled, toSeq) =>
        val init: Map[Long, CellState] =
          cells.zipWithIndex.map { case (c, idx) => (idx + 1).toLong -> c }.toMap
        val vis: Set[Long] =
          visFlags.zipWithIndex.collect { case (true, idx) => (idx + 1).toLong }.toSet
        val (_, after, _) = runDelete(init, vis, toSeq, softDelete, headEnabled)

        // I1 & I3
        after.foreach { case (seq, cell) =>
          if (seq <= toSeq) cell should not be LiveCell
          if (seq > toSeq) cell shouldBe init(seq)
          if (init(seq) == SoftCell) cell shouldBe SoftCell
        }
        // I2
        if (!softDelete) {
          val eligible = init.collect {
            case (seq, c) if seq <= toSeq && (c == LiveCell || c == TombstoneCell) => seq
          }
          if (eligible.isEmpty) {
            after shouldBe init
          } else {
            val h = eligible.max
            after(h) shouldBe TombstoneCell
            eligible.filter(_ < h).foreach(s => after(s) shouldBe AbsentCell)
          }
        }
        // P5: idempotency on second deleteMessages
        val (_, afterSecond, _) = runDelete(after, vis, toSeq, softDelete, headEnabled)
        afterSecond shouldBe after
      }
    }

    "PBT (P2): head.enabled=false with toSeq - gsiMax > 64 (finite 1000 and Long.MaxValue) satisfies I1-dense, I2-dense, I3, I6" in {
      val cellGen: Gen[CellState] = Gen.oneOf(LiveCell, SoftCell, TombstoneCell, AbsentCell)
      val caseGen = for {
        n <- Gen.choose(1, 6)
        cells <- Gen.listOfN(n, cellGen)
        visFlags <- Gen.listOfN(n, Gen.oneOf(true, false))
        softDelete <- Gen.oneOf(true, false)
        toSeq <- Gen.oneOf(Gen.const(1000L), Gen.const(Long.MaxValue))
      } yield (cells, visFlags, softDelete, toSeq)

      forAll(caseGen, minSuccessful(60)) { case (cells, visFlags, softDelete, toSeq) =>
        val init: Map[Long, CellState] =
          cells.zipWithIndex.map { case (c, idx) => (idx + 1).toLong -> c }.toMap
        val vis: Set[Long] =
          visFlags.zipWithIndex.collect { case (true, idx) => (idx + 1).toLong }.toSet
        val gsiMax = init
          .collect { case (seq, c) if c != AbsentCell && vis.contains(seq) => seq }
          .maxOption
          .getOrElse(0L)
        val n = cells.size.toLong
        val hasWideGapForLive = (gsiMax + 1L to n - 1L).exists { a =>
          init.getOrElse(a, AbsentCell) == AbsentCell &&
          init.getOrElse(a + 1L, AbsentCell) == AbsentCell &&
          (a + 2L to n).exists(b => init.getOrElse(b, AbsentCell) == LiveCell)
        }
        val hasWideGapForHard = (gsiMax + 1L to n - 1L).exists { a =>
          init.getOrElse(a, AbsentCell) == AbsentCell &&
          init.getOrElse(a + 1L, AbsentCell) == AbsentCell &&
          (a + 2L to n).exists { b =>
            val c = init.getOrElse(b, AbsentCell)
            c == LiveCell || c == TombstoneCell
          }
        }

        val (_, after, reads) = runDelete(init, vis, toSeq, softDelete, headEnabled = false)
        // I6: bounded strong reads
        reads should be <= (4 * 512)
        // I3: soft body preserved
        after.foreach { case (seq, cell) =>
          if (init(seq) == SoftCell) cell shouldBe SoftCell
        }
        // I1-dense
        if (!hasWideGapForLive) {
          after.values.foreach(_ should not be LiveCell)
        }
        // I2-dense
        if (!softDelete && !hasWideGapForHard) {
          val eligible = init.collect {
            case (seq, c) if c == LiveCell || c == TombstoneCell => seq
          }
          if (eligible.isEmpty) {
            after shouldBe init
          } else {
            val h = eligible.max
            after(h) shouldBe TombstoneCell
            eligible.filter(_ < h).foreach(s => after(s) shouldBe AbsentCell)
          }
        }
      }
    }
  }
}
