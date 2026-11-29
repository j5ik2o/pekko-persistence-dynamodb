/*
 * Copyright 2017 Dennis Vriend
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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal

import org.apache.pekko.Done
import org.apache.pekko.actor.{ ActorLogging, ActorSystem }
import org.apache.pekko.event.LoggingAdapter
import org.apache.pekko.pattern.pipe
import org.apache.pekko.persistence.journal.AsyncWriteJournal
import org.apache.pekko.persistence.{ AtomicWrite, PersistentRepr }
import org.apache.pekko.serialization.{ Serialization, SerializationExtension }
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.{ Materializer, SystemMaterializer }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.aggregate.JournalAggregateStore
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao._
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.JournalHeadWriteRequest
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization.{
  ByteArrayJournalSerializer,
  FlowPersistentReprSerializer
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.write.JournalWritePlan
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.ClientVariant
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ Context, PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ PlugInLifecycleHandler, PlugInLifecycleHandlerFactory }
import com.typesafe.config.Config

import java.util.UUID
import scala.collection.immutable._
import scala.collection.{ immutable, mutable }
import scala.concurrent.{ ExecutionContext, Future }
import scala.util.{ Failure, Success, Try }

object DynamoDBJournal {

  final case class InPlaceUpdateEvent(persistenceId: String, sequenceNumber: Long, message: AnyRef)

  final case class WriteFinished(pid: String, f: Future[_])

}

final class DynamoDBJournal(config: Config) extends AsyncWriteJournal with ActorLogging {

  import DynamoDBJournal._

  private val id = UUID.randomUUID()

  implicit val system: ActorSystem  = context.system
  implicit val mat: Materializer    = SystemMaterializer(system).materializer
  implicit val _log: LoggingAdapter = log

  log.debug("dynamodb journal plugin: id = {}", id)

  protected val serialization: Serialization = SerializationExtension(system)

  protected val journalPluginConfig: JournalPluginConfig = JournalPluginConfig.fromConfig(config)
  private val pluginContext                              = JournalPluginContext(system, journalPluginConfig)

  private val recoveryEventTimeout: Option[scala.concurrent.duration.FiniteDuration] =
    if (config.hasPath("recovery-event-timeout")) {
      val duration = config.getDuration("recovery-event-timeout")
      Some(scala.concurrent.duration.FiniteDuration(duration.toNanos, scala.concurrent.duration.NANOSECONDS))
    } else {
      None
    }

  if (journalPluginConfig.replayBatchRefreshInterval.isDefined) {
    pluginContext.journalRowWriteDriver match {
      case _: StrongRowReads =>
      case driver =>
        val factoryKey = journalPluginConfig.clientVariant match {
          case ClientVariant.V1    => "v1-journal-row-write-driver-factory-class-name"
          case ClientVariant.V1Dax => "v1-dax-journal-row-write-driver-factory-class-name"
          case ClientVariant.V2    => "v2-journal-row-write-driver-factory-class-name"
          case ClientVariant.V2Dax => "v2-dax-journal-row-write-driver-factory-class-name"
        }
        throw new IllegalArgumentException(
          s"replay-batch-refresh-interval is set, but the journal row driver ${driver.getClass.getName} made by $factoryKey cannot read rows with strongly consistent reads, which the replay needs to tell a lagging index from a missing row. Remove replay-batch-refresh-interval, or use the driver factory of pekko-persistence-dynamodb."
        )
    }
    if (journalPluginConfig.journalRowDriverWrapperClassName.isDefined) {
      log.warning(
        "replay-batch-refresh-interval is set together with journal-row-driver-wrapper-class-name: the replay reads rows with strongly consistent reads from the driver that the driver factory makes, not through the wrapper. If the wrapper reads or writes another table, a replay can miss events whose index entry lags. Let the wrapper delegate to the driver it receives."
      )
    }
  }

  if (!journalPluginConfig.softDeleted) {
    // A hard delete (design 5.8 of PPD 2.0.0, stage 4b-1): with a wrapper, or with a driver that cannot keep a
    // tombstone, the delete keeps the behaviour of 1.x and the highest sequence number is not kept. The journal
    // still starts, and says so once, here, before any delete.
    if (journalPluginConfig.journalRowDriverWrapperClassName.isDefined) {
      log.warning(
        "soft-delete = false is set together with journal-row-driver-wrapper-class-name: while a wrapper is set, " +
        "a hard delete goes through the wrapper as in 1.x and does not keep the highest sequence number of a " +
        "persistence id whose events are all hard deleted (the fix of G1 does not apply). " +
        "Remove journal-row-driver-wrapper-class-name to keep it."
      )
    } else {
      pluginContext.journalRowWriteDriver match {
        case _: HardDeleteTombstone =>
        case driver =>
          log.warning(
            s"soft-delete = false, but the journal row driver ${driver.getClass.getName} made by " +
            s"${journalPluginConfig.clientVariant match {
                case ClientVariant.V1    => "v1-journal-row-write-driver-factory-class-name"
                case ClientVariant.V1Dax => "v1-dax-journal-row-write-driver-factory-class-name"
                case ClientVariant.V2    => "v2-journal-row-write-driver-factory-class-name"
                case ClientVariant.V2Dax => "v2-dax-journal-row-write-driver-factory-class-name"
              }} cannot keep the tombstone of a hard delete. When every event of a " +
            "persistence id is hard deleted, its highest sequence number can fall (to 0, or to a tombstone that the " +
            "standard driver left) and new events reuse old sequence numbers. " +
            "Use the driver factory of pekko-persistence-dynamodb to keep the highest sequence number."
          )
      }
    }
  }

  import pluginContext._

  private val plugInLifecycleHandlerFactory: PlugInLifecycleHandlerFactory = pluginContext
    .newDynamicAccessor[PlugInLifecycleHandlerFactory]().createThrow(
      journalPluginConfig.plugInLifecycleHandlerFactoryClassName
    )
  private val plugInLifecycleHandler: PlugInLifecycleHandler = plugInLifecycleHandlerFactory.create

  private val serializer: FlowPersistentReprSerializer[JournalRow] =
    new ByteArrayJournalSerializer(serialization, journalPluginConfig.tagSeparator, metricsReporter, traceReporter)

  protected val journalDao: JournalDaoWithUpdates =
    journalPluginConfig.journalRowDriverWrapperClassName match {
      case Some(className) =>
        val wrapper = pluginContext.newDynamicAccessor[JournalRowWriteDriver]().createThrow(className)
        new WriteJournalDaoImpl(
          pluginContext,
          wrapper,
          serializer
        )(pluginExecutor, system)
      case None =>
        new WriteJournalDaoImpl(
          pluginContext,
          journalRowWriteDriver,
          serializer
        )(pluginExecutor, system)
    }

  protected val writeInProgress: mutable.Map[String, Future[_]] = mutable.Map.empty

  private val aggregateStore: JournalAggregateStore =
    JournalAggregateStore.fromJournalDao(
      journalDao,
      persistenceId => journalRowWriteDriver.headSequenceNr(persistenceId),
      journalPluginConfig.headConfig.enabled
    )

  override def asyncWriteMessages(atomicWrites: immutable.Seq[AtomicWrite]): Future[immutable.Seq[Try[Unit]]] = {
    val persistenceId = atomicWrites.head.persistenceId
    val pid           = PersistenceId(persistenceId)
    val context       = Context.newContext(UUID.randomUUID(), pid)
    val newContext    = metricsReporter.fold(context)(_.beforeJournalAsyncWriteMessages(context))

    implicit val ec: ExecutionContext = pluginExecutor

    def execute(implicit ec: ExecutionContext): Future[Vector[Try[Unit]]] = {
      if (journalPluginConfig.headConfig.enabled) executeSequentially(atomicWrites)
      else executeInParallel(atomicWrites)
    }

    /** Serializes every AtomicWrite. A serialization failure is Pekko's own refusal of that one write, so it stays a
      * Failure of that AtomicWrite; every other check of the plugin runs on the rows that were serialized.
      */
    def serializeAll(atomicWrites: immutable.Seq[AtomicWrite])(implicit
        ec: ExecutionContext
    ): Future[Vector[Try[Seq[JournalRow]]]] =
      Future.traverse(serializer.serialize(atomicWrites).toVector)(_.transform(serialized => Success(serialized)))

    /** Writes the AtomicWrites of one message as one write.
      *
      * The head-less path sends the rows without a JournalHead item, so the JournalHead validation of the plan does not
      * run. Measure the rows here too: a row over 400 KB is a bug in the design of the events, not an error to live
      * with. It fails the whole write before anything is sent, so the actor stops through onPersistFailure and leaves
      * no gap in the sequence numbers.
      *
      * The rows of every AtomicWrite that serialized go in one `putMessages`, so the store sees the whole call and a
      * failed call leaves none of its rows (design (a-3) of #1026). A serialization failure stays the `Failure` of its
      * own AtomicWrite, as Pekko's reject; when the one write fails, the call fails as a whole.
      */
    def executeInParallel(atomicWrites: immutable.Seq[AtomicWrite])(implicit
        ec: ExecutionContext
    ): Future[Vector[Try[Unit]]] =
      serializeAll(atomicWrites).flatMap { serializedWrites =>
        val firstRowTooLarge = serializedWrites.iterator
          .collect { case Success(rows) =>
            JournalWritePlan.findJournalRowTooLarge(
              rows,
              journalPluginConfig.columnsDefConfig,
              partitionKeyResolver,
              sortKeyResolver
            )
          }.collectFirst { case Some(rejection) => rejection }
        firstRowTooLarge match {
          case Some(rejection) => Future.failed(rejection.toJournalHeadException)
          case None =>
            val rows = serializedWrites.collect { case Success(serialized) => serialized }.flatten
            if (rows.isEmpty) {
              Future.successful(serializedWrites.map {
                case Success(_)  => Success(()): Try[Unit]
                case Failure(ex) => Failure(ex): Try[Unit]
              })
            } else {
              journalDao
                .putMessages(rows.toSeq).runWith(Sink.head).map { _ =>
                  serializedWrites.map {
                    case Success(_)  => Success(()): Try[Unit]
                    case Failure(ex) => Failure(ex): Try[Unit]
                  }
                }
                .recoverWith { case ex =>
                  log.error(ex, "occurred error")
                  Future.failed(ex)
                }
            }
        }
      }

    /** Writes the AtomicWrites of one message in order, one after the other.
      *
      * The JournalHead condition expects the head to be below the first sequence number of the write, so two writes of
      * the same persistence id must reach DynamoDB in the order the actor produced them. A write that exceeds a limit
      * of the JournalHead path is a bug in the design of the events. Every AtomicWrite is checked before the first one
      * is sent, and one violation fails the whole write: nothing is written, the actor stops through onPersistFailure,
      * and the sequence numbers continue without a gap after the restart.
      */
    def executeSequentially(atomicWrites: immutable.Seq[AtomicWrite])(implicit
        ec: ExecutionContext
    ): Future[Vector[Try[Unit]]] =
      serializeAll(atomicWrites).flatMap { serializedWrites =>
        val firstRejection = serializedWrites.iterator
          .collect { case Success(rows) =>
            JournalHeadWriteRequest.of(
              rows,
              journalPluginConfig.headConfig,
              journalPluginConfig.columnsDefConfig,
              partitionKeyResolver,
              sortKeyResolver
            )
          }.collectFirst { case Left(rejected) => rejected }
        firstRejection match {
          case Some(rejected) => Future.failed(rejected)
          case None =>
            serializedWrites.foldLeft(Future.successful(Vector.empty[Try[Unit]])) { (resultsFuture, serialized) =>
              resultsFuture.flatMap { results =>
                serialized match {
                  case Success(rows) =>
                    journalDao.putMessages(rows).runWith(Sink.head).map(_ => results :+ Success(()))
                  case Failure(ex) =>
                    Future.successful(results :+ Failure(ex))
                }
              }
            }
        }
      }

    val future = traceReporter.fold(execute)(_.traceJournalAsyncWriteMessages(newContext)(execute))

    writeInProgress.put(persistenceId, future)
    future.onComplete { result: Try[Seq[Try[Unit]]] =>
      self ! WriteFinished(persistenceId, future)
      result match {
        case Success(_) =>
          metricsReporter.foreach(_.afterJournalAsyncWriteMessages(newContext))
        case Failure(ex) =>
          metricsReporter.foreach(_.errorJournalAsyncWriteMessages(newContext, ex))
      }
    }
    future
  }

  override def asyncDeleteMessagesTo(persistenceId: String, toSequenceNr: Long): Future[Unit] = {
    val pid        = PersistenceId(persistenceId)
    val context    = Context.newContext(UUID.randomUUID(), pid)
    val newContext = metricsReporter.fold(context)(_.beforeJournalAsyncDeleteMessagesTo(context))

    implicit val ec: ExecutionContext = pluginExecutor

    def future = journalDao
      .deleteMessages(PersistenceId(persistenceId), SequenceNumber(toSequenceNr))
      .runWith(Sink.head).map(_ => ())

    val traced = traceReporter.fold(future)(_.traceJournalAsyncDeleteMessagesTo(context)(future))

    traced.onComplete {
      case Success(_) =>
        metricsReporter.foreach(_.afterJournalAsyncDeleteMessagesTo(newContext))
      case Failure(ex) =>
        metricsReporter.foreach(_.errorJournalAsyncDeleteMessagesTo(newContext, ex))
    }
    traced
  }

  override def asyncReplayMessages(persistenceId: String, fromSequenceNr: Long, toSequenceNr: Long, max: Long)(
      recoveryCallback: PersistentRepr => Unit
  ): Future[Unit] = {
    implicit val ec: ExecutionContext = pluginExecutor

    val pid        = PersistenceId(persistenceId)
    val context    = Context.newContext(UUID.randomUUID(), pid)
    val newContext = metricsReporter.fold(context)(_.beforeJournalAsyncReplayMessages(context))

    def future = (journalPluginConfig.replayBatchRefreshInterval match {
      case Some(interval) =>
        journalDao
          .asInstanceOf[DaoSupport]
          .getMessagesAsPersistentReprWithStrongReads(
            persistenceId,
            fromSequenceNr,
            toSequenceNr,
            journalPluginConfig.replayBatchSize,
            (interval, system.scheduler),
            recoveryEventTimeout,
            pluginContext.journalRowWriteDriver.asInstanceOf[StrongRowReads],
            max
          )
      case None =>
        journalDao.getMessagesAsPersistentReprWithBatch(
          persistenceId,
          fromSequenceNr,
          toSequenceNr,
          journalPluginConfig.replayBatchSize,
          journalPluginConfig.replayBatchRefreshInterval.map(_ -> system.scheduler)
        )
    })
      .take(max)
      .mapAsync(1)(deserializedRepr => Future.fromTry(deserializedRepr))
      .runForeach(recoveryCallback)
      .map(_ => ())

    val traced = traceReporter.fold(future)(_.traceJournalAsyncReplayMessages(context)(future))

    traced.onComplete {
      case Success(_) =>
        metricsReporter.foreach(_.afterJournalAsyncReplayMessages(newContext))
      case Failure(ex) =>
        metricsReporter.foreach(_.errorJournalAsyncReplayMessages(newContext, ex))
    }
    traced
  }

  override def asyncReadHighestSequenceNr(persistenceId: String, fromSequenceNr: Long): Future[Long] = {
    implicit val ec: ExecutionContext = pluginExecutor
    val pid                           = PersistenceId(persistenceId)
    val context                       = Context.newContext(UUID.randomUUID(), pid)
    val newContext = metricsReporter.fold(context)(_.beforeJournalAsyncReadHighestSequenceNr(context))

    def fetchHighestSeqNr(): Future[Long] =
      aggregateStore
        .highestSequenceNr(PersistenceId.apply(persistenceId), SequenceNumber(fromSequenceNr))
        .map(_.highestSequenceNr)
        .runWith(Sink.head)

    def future = writeInProgress.get(persistenceId) match {
      case None    => fetchHighestSeqNr()
      case Some(f) =>
        // we must fetch the highest sequence number after the previous write has completed
        // If the previous write failed then we can ignore this
        f.recover { case _ => () }.flatMap(_ => fetchHighestSeqNr())
    }

    val traced = traceReporter.fold(future)(_.traceJournalAsyncReadHighestSequenceNr(context)(future))

    traced.onComplete {
      case Success(_) =>
        metricsReporter.foreach(_.afterJournalAsyncReadHighestSequenceNr(newContext))
      case Failure(ex) =>
        metricsReporter.foreach(_.errorJournalAsyncReadHighestSequenceNr(newContext, ex))
    }

    traced
  }

  override def preStart(): Unit = {
    super.preStart()
    plugInLifecycleHandler.start()
  }

  override def postStop(): Unit = {
    journalDao.dispose()
    journalRowWriteDriver.dispose()
    writeInProgress.clear()
    plugInLifecycleHandler.stop()
    super.postStop()
  }

  override def receivePluginInternal: Receive = {
    case WriteFinished(persistenceId, _) =>
      writeInProgress.remove(persistenceId)
    case InPlaceUpdateEvent(pid, seq, message) =>
      implicit val ec: ExecutionContext = pluginExecutor
      asyncUpdateEvent(pid, seq, message).pipeTo(sender())
  }

  private def asyncUpdateEvent(persistenceId: String, sequenceNumber: Long, message: AnyRef): Future[Done] = {
    implicit val ec: ExecutionContext = pluginExecutor

    val pid        = PersistenceId(persistenceId)
    val context    = Context.newContext(UUID.randomUUID(), pid)
    val newContext = metricsReporter.fold(context)(_.beforeJournalAsyncUpdateEvent(context))

    def future = {
      val write = PersistentRepr(message, sequenceNumber, persistenceId)
      serializer
        .serialize(write).recoverWith { case cause =>
          Future.failed(
            new IllegalArgumentException(
              s"Failed to serialize ${write.getClass} for update of [$persistenceId] @ [$sequenceNumber]",
              cause
            )
          )
        }.flatMap { serializedRow =>
          // Only the serialization failure is relabelled. A failure of the update itself keeps its type, so the
          // caller can tell the head-mode outcomes (a JournalHeadException) from a DynamoDB failure.
          journalDao.updateMessage(serializedRow).runWith(Sink.ignore)
        }
    }

    val traced = traceReporter.fold(future)(_.traceJournalAsyncUpdateEvent(context)(future))

    traced.onComplete {
      case Success(_) =>
        metricsReporter.foreach(_.afterJournalAsyncUpdateEvent(newContext))
      case Failure(ex) =>
        metricsReporter.foreach(_.errorJournalAsyncUpdateEvent(newContext, ex))
    }

    traced
  }
}
