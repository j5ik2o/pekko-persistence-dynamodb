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
import org.apache.pekko.stream.{ BufferOverflowException, Materializer, StreamDetachedException }
import org.apache.pekko.stream.scaladsl.{ Flow, Sink, Source }
import org.apache.pekko.testkit.CallingThreadDispatcher
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{
  JournalPluginContext,
  JournalRow,
  JournalRowWriteDriverFactory
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization.ByteArrayJournalSerializer
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ CountDownLatch, Executors, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import scala.annotation.tailrec
import scala.concurrent.duration._
import scala.concurrent.{ Await, ExecutionContext, Future, Promise, TimeoutException }
import scala.util.{ Failure, Try }

/** Exercises the ways the bounded write queue can refuse a write without reaching a row driver: a full buffer and a
  * queue that has stopped.
  *
  * The spec lives in journal-v2 because a v2 client configuration resolves provider classes from base-v2, which the
  * journal-base test classpath does not contain. The queue under test is in journal-base.
  */
object WriteJournalDaoQueueSpec {

  /** Creates the driver that `JournalPluginContext` needs. The queue spec passes its own driver to the DAO. */
  final class NoopJournalRowWriteDriverFactory(pluginContext: JournalPluginContext)
      extends JournalRowWriteDriverFactory {
    override def create: JournalRowWriteDriver = new NoopJournalRowWriteDriver(pluginContext.system)
  }

  class NoopJournalRowWriteDriver(actorSystem: ActorSystem) extends JournalRowWriteDriver {
    private val deleteFlowCalls = new AtomicInteger()

    def deleteFlowCallCount: Int = deleteFlowCalls.get()

    override def system: ActorSystem = actorSystem
    override def dispose(): Unit     = ()

    override def getJournalRows(
        persistenceId: PersistenceId,
        toSequenceNr: SequenceNumber,
        deleted: Boolean
    ): Source[Seq[JournalRow], NotUsed] = Source.empty

    override def getJournalRows(
        persistenceId: PersistenceId,
        fromSequenceNr: SequenceNumber,
        toSequenceNr: SequenceNumber,
        max: Long,
        deleted: Option[Boolean]
    ): Source[JournalRow, NotUsed] = Source.empty

    override def highestSequenceNr(
        persistenceId: PersistenceId,
        fromSequenceNr: Option[SequenceNumber],
        deleted: Option[Boolean]
    ): Source[Option[Long], NotUsed] = Source.single(None)

    override def singlePutJournalRowFlow: Flow[JournalRow, Long, NotUsed] =
      Flow[JournalRow].map(_ => 1L)

    override def multiPutJournalRowsFlow: Flow[Seq[JournalRow], Long, NotUsed] =
      Flow[Seq[JournalRow]].map(_.size.toLong)

    override def updateMessage(journalRow: JournalRow): Source[Unit, NotUsed] = Source.empty

    override def singleDeleteJournalRowFlow: Flow[PersistenceIdWithSeqNr, Long, NotUsed] = {
      deleteFlowCalls.incrementAndGet()
      Flow[PersistenceIdWithSeqNr].map(_ => 1L)
    }

    override def multiDeleteJournalRowsFlow: Flow[Seq[PersistenceIdWithSeqNr], Long, NotUsed] = {
      deleteFlowCalls.incrementAndGet()
      Flow[Seq[PersistenceIdWithSeqNr]].map(_.size.toLong)
    }
  }

  /** Holds the single write of the queue in flight until the spec releases it, so the queue has no downstream demand.
    */
  final class BlockingJournalRowWriteDriver(actorSystem: ActorSystem) extends NoopJournalRowWriteDriver(actorSystem) {
    private implicit val ec: ExecutionContext = actorSystem.dispatcher
    private val startedPromise                = Promise[Unit]()
    private val releasePromise                = Promise[Unit]()

    def started: Future[Unit] = startedPromise.future
    def release(): Unit       = releasePromise.trySuccess(())

    override def singlePutJournalRowFlow: Flow[JournalRow, Long, NotUsed] =
      Flow[JournalRow].mapAsync(1) { _ =>
        startedPromise.trySuccess(())
        releasePromise.future.map(_ => 1L)
      }
  }

}

final class WriteJournalDaoQueueSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {

  import WriteJournalDaoQueueSpec._

  private implicit val system: ActorSystem  = ActorSystem("write-journal-dao-queue-spec")
  private implicit val ec: ExecutionContext = system.dispatcher

  private val testFactoryClassName = classOf[NoopJournalRowWriteDriverFactory].getName
  private val persistenceId        = PersistenceId("write-journal-dao-queue-spec")
  private val row =
    JournalRow(persistenceId, SequenceNumber(1L), deleted = false, message = Array.empty[Byte], ordering = 0L)

  override def afterAll(): Unit = {
    if (system != null) Await.result(system.terminate(), 30.seconds)
  }

  private def pluginConfig(
      bufferSize: Int,
      overflowStrategy: Option[String],
      queueEnabled: Boolean = true,
      softDeleted: Boolean = true,
      writeParallelism: Int = 1
  ): JournalPluginConfig = {
    val overflowSetting = overflowStrategy.map(strategy => s"""queue-overflow-strategy = "$strategy"""").getOrElse("")
    val config = ConfigFactory
      .parseString(
        s"""
           |j5ik2o.dynamo-db-journal {
           |  dynamo-db-client {
           |    client-version = "v2"
           |    client-type = "sync"
           |  }
           |  queue-enable = $queueEnabled
           |  soft-delete = $softDeleted
           |  queue-buffer-size = $bufferSize
           |  $overflowSetting
           |  queue-parallelism = 1
           |  write-parallelism = $writeParallelism
           |  v1-journal-row-write-driver-factory-class-name = "$testFactoryClassName"
           |  v1-dax-journal-row-write-driver-factory-class-name = "$testFactoryClassName"
           |  v2-journal-row-write-driver-factory-class-name = "$testFactoryClassName"
           |  v2-dax-journal-row-write-driver-factory-class-name = "$testFactoryClassName"
           |}
           |""".stripMargin
      )
      .withFallback(ConfigFactory.load("journal-reference"))
      .resolve()
    JournalPluginConfig.fromConfig(config.getConfig("j5ik2o.dynamo-db-journal"))
  }

  private def newDao(
      driver: JournalRowWriteDriver,
      bufferSize: Int,
      overflowStrategy: Option[String]
  ): WriteJournalDaoImpl =
    newDao(JournalPluginContext(system, pluginConfig(bufferSize, overflowStrategy)), driver)

  private def newDao(pluginContext: JournalPluginContext, driver: JournalRowWriteDriver): WriteJournalDaoImpl = {
    val serializer = new ByteArrayJournalSerializer(
      SerializationExtension(system),
      pluginContext.pluginConfig.tagSeparator,
      None,
      None
    )
    new WriteJournalDaoImpl(pluginContext, driver, serializer)(pluginContext.pluginExecutor, system)
  }

  for (queueEnabled <- Seq(true, false)) {
    s"a hard delete succeeds without reaching the delete flows when the custom driver emits no rows (queue-enable = $queueEnabled)" in {
      val config = pluginConfig(
        bufferSize = 1,
        overflowStrategy = None,
        queueEnabled = queueEnabled,
        softDeleted = false
      )
      val context = JournalPluginContext(system, config)
      val driver  = context.journalRowWriteDriver.asInstanceOf[NoopJournalRowWriteDriver]
      val dao     = newDao(context, driver)
      try {
        Await.result(dao.deleteMessages(persistenceId, SequenceNumber(1L)).runWith(Sink.head), 5.seconds) shouldBe 0L
        driver.deleteFlowCallCount shouldBe 0
      } finally dao.dispose()
    }
  }

  /** Offers writes until the shut-down queue refuses one. A write accepted just before the queue completes is retried.
    */
  private def awaitClosedQueueFailure(dao: WriteJournalDaoImpl): Throwable = {
    val deadline = 10.seconds.fromNow
    @tailrec
    def loop(): Throwable =
      Try(Await.result(dao.putMessages(Seq(row)).runWith(Sink.head), 500.millis)) match {
        case Failure(_: TimeoutException) if deadline.hasTimeLeft() => Thread.sleep(50); loop()
        case Failure(cause)                                         => cause
        case _ if deadline.hasTimeLeft()                            => Thread.sleep(50); loop()
        case other                                                  => fail(s"the write queue stayed open: $other")
      }
    loop()
  }

  /** Offers writes until the shut-down queue refuses one as closed. Until the queue stops, a write can be accepted and
    * never complete, or be refused because such writes fill the buffer; both are retried. Any other failure ends the
    * wait.
    */
  private def awaitStoppedQueueFailure(dao: WriteJournalDaoImpl): Throwable = {
    val deadline = 10.seconds.fromNow
    @tailrec
    def loop(): Throwable =
      Try(Await.result(dao.putMessages(Seq(row)).runWith(Sink.head), 500.millis)) match {
        case Failure(_: TimeoutException | _: JournalWriteQueueFullException) if deadline.hasTimeLeft() =>
          Thread.sleep(50); loop()
        case Failure(cause)              => cause
        case _ if deadline.hasTimeLeft() => Thread.sleep(50); loop()
        case other                       => fail(s"the write queue stayed open: $other")
      }
    loop()
  }

  /** Waits until one of the concurrent offers reports a full queue. The fail strategy also stops the queue, so the
    * other offers may never complete.
    */
  private def awaitQueueFullFailure(writes: Seq[Future[Long]]): JournalWriteQueueFullException = {
    val deadline = 10.seconds.fromNow
    @tailrec
    def loop(): JournalWriteQueueFullException = {
      val found = writes.flatMap(_.value).collectFirst { case Failure(e: JournalWriteQueueFullException) =>
        e
      }
      found match {
        case Some(e)                        => e
        case None if deadline.hasTimeLeft() => Thread.sleep(10); loop()
        case None                           => fail("no write was refused with JournalWriteQueueFullException")
      }
    }
    loop()
  }

  "a full write queue fails the write with a recoverable, typed failure" in {
    val driver = new BlockingJournalRowWriteDriver(system)
    val dao    = newDao(driver, bufferSize = 1, overflowStrategy = Some("dropnew"))
    try {
      // The first write holds the single mapAsync slot, so the buffer is the only place the queue can put a write.
      val first = dao.putMessages(Seq(row)).runWith(Sink.head)
      Await.result(driver.started, 10.seconds)

      val overflow = Vector.fill(10)(dao.putMessages(Seq(row)).runWith(Sink.head))
      val failure  = Await.result(Future.firstCompletedOf(overflow.map(_.failed)), 10.seconds)

      failure shouldBe a[JournalWriteQueueFullException]
      failure.getMessage should include("queue-buffer-size")

      driver.release()
      Await.result(first, 10.seconds) shouldBe 1L
    } finally {
      driver.release()
      dao.dispose()
    }
  }

  "the backpressure strategy reports too many concurrent offers as a typed failure that keeps the cause" in {
    val driver = new BlockingJournalRowWriteDriver(system)
    val dao    = newDao(driver, bufferSize = 1, overflowStrategy = Some("backpressure"))
    try {
      // The first write holds the single mapAsync slot and the second fills the buffer. The queue holds one offer
      // back, and any further concurrent offer is refused.
      val first = dao.putMessages(Seq(row)).runWith(Sink.head)
      Await.result(driver.started, 10.seconds)

      val overflow = Vector.fill(10)(dao.putMessages(Seq(row)).runWith(Sink.head))
      val failure  = Await.result(Future.firstCompletedOf(overflow.map(_.failed)), 10.seconds)

      failure shouldBe a[JournalWriteQueueBusyException]
      failure.getCause shouldBe a[IllegalStateException]

      // The queue is still open: the writes it accepted finish once the driver is released.
      driver.release()
      Await.result(first, 10.seconds) shouldBe 1L
    } finally {
      driver.release()
      dao.dispose()
    }
  }

  "the default fail strategy reports a full queue as a typed failure with the overflow cause" in {
    val driver = new BlockingJournalRowWriteDriver(system)
    val dao    = newDao(driver, bufferSize = 1, overflowStrategy = None)
    try {
      val _ = dao.putMessages(Seq(row)).runWith(Sink.head)
      Await.result(driver.started, 10.seconds)

      val overflow = Vector.fill(10)(dao.putMessages(Seq(row)).runWith(Sink.head))
      val failure  = awaitQueueFullFailure(overflow)

      failure shouldBe a[JournalWriteQueueFullException]
      failure.getCause should not be null
      failure.getCause shouldBe a[BufferOverflowException]

      // failStage stops the queue, so the write after the overflow is refused as closed.
      val next = awaitClosedQueueFailure(dao)
      next shouldBe a[JournalWriteQueueClosedException]
      next.getCause should not be null
      next.getCause shouldBe a[StreamDetachedException]
    } finally {
      driver.release()
      dao.dispose()
    }
  }

  // The type of the cause is a detail of the Pekko queue, which stage 2 of 2.0.0 replaces for dropnew (design of
  // 2.0.0, section 4.2). What a caller keeps is the typed failure with a cause.
  "dropnew refuses the writes after dispose() as closed, and keeps a cause" in {
    val dao = newDao(new NoopJournalRowWriteDriver(system), bufferSize = 1, overflowStrategy = Some("dropnew"))
    try {
      dao.dispose()

      val first = awaitStoppedQueueFailure(dao)
      first shouldBe a[JournalWriteQueueClosedException]
      first.getCause should not be null

      // The queue stays closed: each later write is refused the same way.
      (1 to 20).foreach { attempt =>
        withClue(s"write $attempt after the queue was seen closed:") {
          val failure = Await.result(dao.putMessages(Seq(row)).runWith(Sink.head).failed, 10.seconds)
          failure shouldBe a[JournalWriteQueueClosedException]
          failure.getCause should not be null
        }
      }
    } finally dao.dispose()
  }

  // Pekko 2.0 cannot create a queue of size 0, so stage 2 of 2.0.0 reads 0 as 1 (design of 2.0.0, section 4.4).
  "dropnew with queue-buffer-size = 0 accepts one write while the driver is stopped, and refuses the next" in {
    val driver = new BlockingJournalRowWriteDriver(system)
    val dao    = newDao(driver, bufferSize = 0, overflowStrategy = Some("dropnew"))
    def refusedAsFull(failure: Throwable): Unit = {
      failure match {
        case full: JournalWriteQueueFullException =>
          full.bufferSize shouldBe 0
          full.getCause shouldBe null
          val message = full.getMessage
          message should include("queue-buffer-size")
          // In 2.0.0, dropnew with queue-buffer-size = 0 reports the configured 0 and explains that 2.0.0 reads it as 1.
          message should include(
            """queue-buffer-size = 0, which pekko-persistence-dynamodb 2.0.0 reads as 1 with queue-overflow-strategy = "dropnew""""
          )
        case other => fail(s"expected JournalWriteQueueFullException, but was $other")
      }
      ()
    }
    try {
      // The first write holds the single mapAsync slot.
      val first = dao.putMessages(Seq(row)).runWith(Sink.head)
      Await.result(driver.started, 10.seconds)

      val offered  = Vector.fill(10)(dao.putMessages(Seq(row)).runWith(Sink.head))
      val deadline = 10.seconds.fromNow
      while (offered.count(_.isCompleted) < 9 && deadline.hasTimeLeft()) Thread.sleep(10)
      Thread.sleep(200) // the one accepted write must stay accepted
      val (completed, accepted) = offered.partition(_.isCompleted)
      accepted should have size 1
      completed.foreach(write => refusedAsFull(write.value.get.failed.get))

      // With one write waiting, the next one is refused.
      refusedAsFull(Await.result(dao.putMessages(Seq(row)).runWith(Sink.head).failed, 10.seconds))
      accepted.head.isCompleted shouldBe false

      driver.release()
      Await.result(first, 10.seconds) shouldBe 1L
      Await.result(accepted.head, 10.seconds) shouldBe 1L
    } finally {
      driver.release()
      dao.dispose()
    }
  }

  "fail with queue-buffer-size = 0 reports a full queue without the dropnew 2.0.0 wording" in {
    val driver = new BlockingJournalRowWriteDriver(system)
    val dao    = newDao(driver, bufferSize = 0, overflowStrategy = Some("fail"))
    try {
      val _ = dao.putMessages(Seq(row)).runWith(Sink.head)
      Await.result(driver.started, 10.seconds)

      val overflow = Vector.fill(10)(dao.putMessages(Seq(row)).runWith(Sink.head))
      val failure  = awaitQueueFullFailure(overflow)

      failure.bufferSize shouldBe 0
      failure.getCause shouldBe a[BufferOverflowException]
      val message = failure.getMessage
      message should include("(0 elements)")
      message should not include """queue-overflow-strategy = "dropnew""""
      message should not include "reads as 1"
    } finally {
      driver.release()
      dao.dispose()
    }
  }

  for (n <- Seq(1, 8)) {
    val writeParallelism = 16
    val k                = n + writeParallelism + 10
    val expectedAccepted = math.max(n, 1)
    val expectedRejected = k - expectedAccepted

    s"dropnew worst-case burst with single-thread materializer dispatcher blocked accepts exactly max($n, 1) of $k offers (write-parallelism = $writeParallelism)" in {
      val singleThreadConfig = ConfigFactory
        .parseString(
          """
            |single-thread-mat-dispatcher {
            |  type = Dispatcher
            |  executor = "thread-pool-executor"
            |  thread-pool-executor {
            |    fixed-pool-size = 1
            |  }
            |  throughput = 1
            |}
            |pekko.stream.materializer.dispatcher = "single-thread-mat-dispatcher"
            |""".stripMargin
        )
        .withFallback(ConfigFactory.load())
      val offeringConfig = ConfigFactory
        .parseString(s"""pekko.stream.materializer.dispatcher = "${CallingThreadDispatcher.Id}"""")
        .withFallback(ConfigFactory.load())

      val localSystem              = ActorSystem(s"write-queue-burst-n$n", singleThreadConfig)
      val offeringSystem           = ActorSystem(s"write-queue-burst-offer-n$n", offeringConfig)
      val offeringMat              = Materializer(offeringSystem)
      val pool                     = Executors.newFixedThreadPool(k)
      val entered                  = new CountDownLatch(1)
      val release                  = new CountDownLatch(1)
      var dao: WriteJournalDaoImpl = null

      try {
        val cfg = pluginConfig(bufferSize = n, overflowStrategy = Some("dropnew"), writeParallelism = writeParallelism)
        val pluginContext = JournalPluginContext(localSystem, cfg)
        val driver        = new NoopJournalRowWriteDriver(localSystem)
        val serializer = new ByteArrayJournalSerializer(
          SerializationExtension(localSystem),
          cfg.tagSeparator,
          None,
          None
        )
        dao = new WriteJournalDaoImpl(pluginContext, driver, serializer)(pluginContext.pluginExecutor, localSystem)

        // Ensure the queue stream is materialized and idle before parking its single materializer thread.
        Await.result(dao.putMessages(Seq(row)).runWith(Sink.head)(offeringMat), 10.seconds) shouldBe 1L

        val matDispatcher = localSystem.dispatchers.lookup("single-thread-mat-dispatcher")
        matDispatcher.execute { () =>
          entered.countDown()
          release.await()
        }
        assert(entered.await(10, TimeUnit.SECONDS), "single-thread materializer dispatcher did not enter latch")

        val ready     = new CountDownLatch(k)
        val start     = new CountDownLatch(1)
        val offered   = Array.ofDim[Future[Long]](k)
        val submitted = new CountDownLatch(k)

        (0 until k).foreach { idx =>
          pool.execute { () =>
            ready.countDown()
            start.await()
            offered(idx) = dao.putMessages(Seq(row)).runWith(Sink.head)(offeringMat)
            submitted.countDown()
          }
        }
        assert(ready.await(10, TimeUnit.SECONDS), "burst worker threads did not become ready")
        start.countDown()
        assert(submitted.await(10, TimeUnit.SECONDS), "burst worker threads did not finish submitting")

        val futures  = offered.toVector
        val deadline = 5.seconds.fromNow
        while (futures.count(_.isCompleted) < expectedRejected && deadline.hasTimeLeft()) Thread.sleep(10)
        Thread.sleep(200)

        val (completed, accepted) = futures.partition(_.isCompleted)
        withClue(
          s"while materializer thread is blocked (n=$n, k=$k): completed=${completed.size}, accepted=${accepted.size}:"
        ) {
          accepted should have size expectedAccepted.toLong
          completed should have size expectedRejected.toLong
        }
        completed.foreach { f =>
          f.value.get.failed.get shouldBe a[JournalWriteQueueFullException]
        }

        release.countDown()
        val results = Await.result(Future.sequence(accepted), 10.seconds)
        results shouldBe Vector.fill(expectedAccepted)(1L)
      } finally {
        release.countDown()
        pool.shutdownNow()
        if (dao != null) dao.dispose()
        Await.result(offeringSystem.terminate(), 30.seconds)
        Await.result(localSystem.terminate(), 30.seconds)
        ()
      }
    }
  }

  "a detached write queue fails the write with a typed failure that keeps its cause" in {
    val dao = newDao(new NoopJournalRowWriteDriver(system), bufferSize = 1, overflowStrategy = Some("fail"))
    try {
      // dispose() shuts the kill switch down, which detaches the queue instead of completing it.
      dao.dispose()

      val failure = awaitClosedQueueFailure(dao)

      failure shouldBe a[JournalWriteQueueClosedException]
      failure.getCause should not be null
      failure.getCause shouldBe a[StreamDetachedException]
    } finally dao.dispose()
  }

}
