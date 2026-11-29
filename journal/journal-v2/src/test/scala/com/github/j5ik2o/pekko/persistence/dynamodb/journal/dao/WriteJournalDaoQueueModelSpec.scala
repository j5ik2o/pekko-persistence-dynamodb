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
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ JournalPluginContext, JournalRow }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization.ByteArrayJournalSerializer
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.typesafe.config.{ Config, ConfigFactory }
import org.scalacheck.Gen
import org.scalatest.{ Assertion, BeforeAndAfterAll }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks

import java.util.concurrent.{ ConcurrentHashMap, ConcurrentLinkedQueue, CountDownLatch, Executors }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicLong }
import scala.annotation.tailrec
import scala.concurrent.duration._
import scala.concurrent.{ Await, ExecutionContext, ExecutionContextExecutorService, Future, Promise, TimeoutException }
import scala.jdk.CollectionConverters._
import scala.util.{ Failure, Success, Try }

object WriteJournalDaoQueueModelSpec {

  /** Writes with an id from here on only look whether a queue has stopped. The driver completes them at once and does
    * not record them.
    */
  val FirstProbeId: Long = 1000000000L

  /** The failure of a write that the spec makes the driver fail. */
  final class DriverWriteFailure(val id: Long) extends RuntimeException(s"the driver failed write $id")

  /** A driver whose writes finish only when the spec completes them. It records the order in which they reach it. A put
    * and a delete are known by their sequence number, which the spec gives each write once.
    */
  final class GatedJournalRowWriteDriver(actorSystem: ActorSystem)
      extends WriteJournalDaoQueueSpec.NoopJournalRowWriteDriver(actorSystem) {
    private val gates    = new ConcurrentHashMap[Long, Promise[Long]]()
    private val received = new ConcurrentLinkedQueue[Long]()
    private val opened   = new AtomicBoolean(false)

    def arrivals: Vector[Long]  = received.asScala.toVector
    def succeed(id: Long): Unit = { gate(id).trySuccess(id); () }
    def fail(id: Long): Unit    = { gate(id).tryFailure(new DriverWriteFailure(id)); () }

    /** Completes every write, those that have arrived and those that arrive later. */
    def open(): Unit = {
      opened.set(true)
      gates.keySet.asScala.toVector.foreach(succeed)
    }

    private def gate(id: Long): Promise[Long] = {
      val fresh    = Promise[Long]()
      val existing = gates.putIfAbsent(id, fresh)
      if (existing == null) fresh else existing
    }

    private def write(id: Long): Future[Long] =
      if (id >= FirstProbeId) Future.successful(id)
      else {
        val promise = gate(id)
        received.add(id)
        if (opened.get) succeed(id)
        promise.future
      }

    override def singlePutJournalRowFlow: Flow[JournalRow, Long, NotUsed] =
      Flow[JournalRow].mapAsync(1)(row => write(row.sequenceNumber.value))

    override def singleDeleteJournalRowFlow: Flow[PersistenceIdWithSeqNr, Long, NotUsed] =
      Flow[PersistenceIdWithSeqNr].mapAsync(1)(key => write(key.sequenceNumber.value))

    /** The one row that a delete up to `toSequenceNr` finds, so that each delete is one write of the delete queue. */
    override def getJournalRows(
        persistenceId: PersistenceId,
        toSequenceNr: SequenceNumber,
        deleted: Boolean
    ): Source[Seq[JournalRow], NotUsed] =
      Source.single(Seq(rowOf(persistenceId, toSequenceNr.value)))
  }

  def rowOf(persistenceId: PersistenceId, sequenceNr: Long): JournalRow =
    JournalRow(
      persistenceId,
      SequenceNumber(sequenceNr),
      deleted = false,
      message = Array.empty[Byte],
      ordering = sequenceNr
    )

  /** The DAO has queues for puts and queues for hard deletes, each `queue-parallelism` of them. */
  sealed trait Kind
  case object Put extends Kind
  case object Delete extends Kind

  final case class QueueId(kind: Kind, index: Int)

  private val factory = classOf[WriteJournalDaoQueueSpec.NoopJournalRowWriteDriverFactory].getName

  private lazy val reference: Config = ConfigFactory.load("journal-reference")

  private def pluginConfig(
      strategy: String,
      bufferSize: Int,
      writeParallelism: Int,
      queueParallelism: Int
  ): JournalPluginConfig = {
    val config = ConfigFactory
      .parseString(s"""
           |j5ik2o.dynamo-db-journal {
           |  dynamo-db-client { client-version = "v2", client-type = "sync" }
           |  soft-delete = false
           |  queue-enable = true
           |  queue-buffer-size = $bufferSize
           |  queue-overflow-strategy = "$strategy"
           |  queue-parallelism = $queueParallelism
           |  write-parallelism = $writeParallelism
           |  v1-journal-row-write-driver-factory-class-name = "$factory"
           |  v1-dax-journal-row-write-driver-factory-class-name = "$factory"
           |  v2-journal-row-write-driver-factory-class-name = "$factory"
           |  v2-dax-journal-row-write-driver-factory-class-name = "$factory"
           |}
           |""".stripMargin)
      .withFallback(reference)
      .resolve()
    JournalPluginConfig.fromConfig(config.getConfig("j5ik2o.dynamo-db-journal"))
  }

  /** Counts the tasks that run on it. */
  final class CountingExecutionContext(underlying: ExecutionContext) extends ExecutionContext {
    private val executed = new AtomicLong()

    def count: Long = executed.get

    override def execute(task: Runnable): Unit = underlying.execute { () =>
      try task.run()
      finally { executed.incrementAndGet(); () }
    }

    override def reportFailure(cause: Throwable): Unit = underlying.reportFailure(cause)
  }

  /** How long [[QueueUnderTest.offerInOrder]] waits for a queue that does not answer an offer. */
  private val UnansweredOfferWait: FiniteDuration = 200.millis

  /** A DAO with write queues, and the driver that the spec controls. */
  final class QueueUnderTest(
      val bufferSize: Int,
      val writeParallelism: Int,
      val queueParallelism: Int,
      strategy: String = "dropnew"
  )(implicit system: ActorSystem) {
    val driver = new GatedJournalRowWriteDriver(system)

    /* The DAO maps the answer of a queue to an offer on this context. */
    private val daoContext = new CountingExecutionContext(system.dispatcher)

    private val dao: WriteJournalDaoImpl = {
      val config        = pluginConfig(strategy, bufferSize, writeParallelism, queueParallelism)
      val pluginContext = JournalPluginContext(system, config)
      val serializer =
        new ByteArrayJournalSerializer(SerializationExtension(system), config.tagSeparator, None, None)
      new WriteJournalDaoImpl(pluginContext, driver, serializer)(daoContext, system)
    }

    /** A persistence id for each queue index. The DAO sends the writes of a persistence id to the queue
      * `Math.abs(persistenceId.asString.##) % queue-parallelism`.
      */
    private val persistenceIds: Vector[PersistenceId] =
      Vector.tabulate(queueParallelism) { index =>
        Iterator
          .from(0).map(i => PersistenceId(s"write-queue-model-$i"))
          .find(id => Math.abs(id.asString.##) % queueParallelism == index)
          .get
      }

    private val probes = new AtomicLong(FirstProbeId)

    val queueIds: Vector[QueueId] =
      for {
        kind <- Vector[Kind](Put, Delete)
        index <- Vector.range(0, queueParallelism)
      } yield QueueId(kind, index)

    /** Offers one write of one row. The DAO hands it to its queue asynchronously. */
    def offer(queue: QueueId, id: Long): Future[Long] = {
      val persistenceId = persistenceIds(queue.index)
      val source: Source[Long, NotUsed] = queue.kind match {
        case Put    => dao.putMessages(Seq(rowOf(persistenceId, id)))
        case Delete => dao.deleteMessages(persistenceId, SequenceNumber(id))
      }
      source.runWith(Sink.head[Long])
    }

    /** Offers one write and waits until its queue has answered the offer, so that writes offered this way one after
      * another reach a queue in that order. The DAO maps the answer in two tasks on its execution context. The queue of
      * Pekko 1.x does not answer an offer that it holds back with `queue-buffer-size = 0`; for such an offer, and for
      * any other that is not answered, the wait ends after [[UnansweredOfferWait]].
      */
    def offerInOrder(queue: QueueId, id: Long): Future[Long] = {
      val before   = daoContext.count
      val write    = offer(queue, id)
      val deadline = UnansweredOfferWait.fromNow
      while (daoContext.count < before + 2 && !write.isCompleted && deadline.hasTimeLeft()) Thread.sleep(1)
      write
    }

    /** The number of tasks that the DAO has run on its execution context: it grows while queues answer offers. */
    def activity: Long = daoContext.count

    def probe(queue: QueueId): Future[Long] = offer(queue, probes.getAndIncrement())

    def dispose(): Unit = dao.dispose()

    def close(): Unit = {
      driver.open()
      dao.dispose()
    }
  }

  /** The reference model of one write queue with `dropnew` (design of 2.0.0, section 4.5): a FIFO of `max(n, 1)`
    * waiting writes in front of the `write-parallelism` slots of an ordered `mapAsync`, which frees a slot only when
    * the oldest write in it has completed.
    *
    * @param running
    *   the writes in the slots, oldest first, each with whether the driver has completed it
    */
  final case class QueueModel(
      capacity: Int,
      slots: Int,
      running: Vector[(Long, Boolean)] = Vector.empty,
      waiting: Vector[Long] = Vector.empty
  ) {

    /** The queue after it accepts the write, or `None` when it refuses it. */
    def offer(id: Long): Option[QueueModel] =
      if (waiting.isEmpty && running.size < slots) Some(copy(running = running :+ (id -> false)))
      else if (waiting.size < capacity) Some(copy(waiting = waiting :+ id))
      else None

    /** The writes that the driver holds. */
    def held: Vector[Long] = running.collect { case (id, false) => id }

    def complete(id: Long): QueueModel = {
      val left  = running.map { case (i, done) => i -> (done || i == id) }.dropWhile(_._2)
      val moved = waiting.take(slots - left.size)
      copy(running = left ++ moved.map(_ -> false), waiting = waiting.drop(moved.size))
    }
  }

  sealed trait Op
  final case class Offer(kind: Kind, index: Int) extends Op

  /** Completes one of the writes that the driver holds, chosen by `pick`, with success. */
  final case class ReleaseOne(pick: Int) extends Op

  /** Completes one of the writes that the driver holds, chosen by `pick`, with a failure. */
  final case class FailOne(pick: Int) extends Op
  case object Dispose extends Op

  final case class SequentialCase(bufferSize: Int, writeParallelism: Int, queueParallelism: Int, ops: Vector[Op])

  final case class BurstCase(bufferSize: Int, writeParallelism: Int, queueParallelism: Int, offers: Vector[QueueId])

  /** What happened in one sequential case. */
  final case class Seen(
      accepted: Int = 0,
      refusedFull: Int = 0,
      refusedClosed: Int = 0,
      failedByDriver: Int = 0,
      stranded: Int = 0
  )

  /** The number of writes that one queue accepted in a burst, and the range that D6 allows. */
  final case class Accepted(queue: QueueId, offered: Int, accepted: Int, lower: Int, upper: Int)

  private val kinds: Gen[Kind] = Gen.frequency(3 -> Gen.const[Kind](Put), 1 -> Gen.const[Kind](Delete))

  val sequentialCases: Gen[SequentialCase] = for {
    bufferSize <- Gen.frequency(2 -> Gen.const(0), 2 -> Gen.const(1), 5 -> Gen.choose(2, 8))
    writeParallelism <- Gen.oneOf(1, 2, 3, 4, 16)
    queueParallelism <- Gen.choose(1, 2)
    length <- Gen.choose(1, 40)
    ops <- Gen.listOfN(
      length,
      Gen.frequency[Op](
        7 -> (for {
          kind <- kinds
          index <- Gen.choose(0, queueParallelism - 1)
        } yield Offer(kind, index)),
        2 -> Gen.choose(0, 1000).map(ReleaseOne(_)),
        1 -> Gen.choose(0, 1000).map(FailOne(_))
      )
    )
    // Dispose at most once, at any position; the operations after it include offers.
    dispose <- Gen.frequency(1 -> Gen.const(-1), 3 -> Gen.choose(0, length - 1))
  } yield {
    val all = ops.toVector
    SequentialCase(
      bufferSize,
      writeParallelism,
      queueParallelism,
      if (dispose < 0) all else all.updated(dispose, Dispose)
    )
  }

  val burstCases: Gen[BurstCase] = for {
    bufferSize <- Gen.frequency(1 -> Gen.const(0), 1 -> Gen.const(1), 8 -> Gen.choose(0, 64))
    writeParallelism <- Gen.choose(1, 16)
    queueParallelism <- Gen.choose(1, 2)
    count <- Gen.choose(1, bufferSize + writeParallelism + 40)
    // all puts, all deletes, or both, so that many cases send the whole burst to one queue
    kindsOfCase <- Gen.oneOf(Gen.const(Seq[Kind](Put)), Gen.const(Seq[Kind](Delete)), Gen.const(Seq[Kind](Put, Delete)))
    offers <- Gen.listOfN(
      count,
      for {
        kind <- Gen.oneOf(kindsOfCase)
        index <- Gen.choose(0, queueParallelism - 1)
      } yield QueueId(kind, index)
    )
  } yield BurstCase(bufferSize, writeParallelism, queueParallelism, offers.toVector)
}

/** The write queues of the DAO with `queue-overflow-strategy = "dropnew"`, checked against a reference model (design of
  * 2.0.0, sections 4.5 and 10.1). Stage 1 writes it on Pekko 1.x, whose queue uses `dropNew` of Pekko, and stage 2 must
  * pass it unchanged on Pekko 2.0, whose queue is `Source.queue(n)`. It therefore configures the DAO with strings and
  * asserts only what both keep: no type of a cause, and no type that stage 1 adds.
  *
  * Invariants of one queue, with `n` = `queue-buffer-size`:
  *   - D1: accepted writes reach the driver in the order the queue accepted them.
  *   - D2: a write is refused only when the buffer of `max(n, 1)` writes is full, and no accepted write is dropped.
  *   - D2b: offered one after another, a write is accepted while the buffer or a slot downstream is free.
  *   - D3: a refused write fails at once with `JournalWriteQueueFullException` without a cause; the queue keeps
  *     running.
  *   - D4: an accepted write that reached the driver completes with the result of the driver.
  *   - D5: once the stop after `dispose()` is observed, a write fails with `JournalWriteQueueClosedException` with a
  *     cause.
  *   - D6: offered one after another the queue accepts `max(n, 1)` plus the free slots downstream; offered concurrently
  *     it accepts a number in `[max(n, 1), max(n, 1) + free slots]`.
  *   - D7: a write that still waits when the queue stops never reaches the driver and never succeeds. It stays
  *     incomplete; with `n` = 0, Pekko 1.x fails it as closed without a cause. The specs count these writes.
  *
  * The spec lives in journal-v2 for the same reason as [[WriteJournalDaoQueueSpec]]. It needs no DynamoDB.
  */
final class WriteJournalDaoQueueModelSpec
    extends AnyFreeSpec
    with Matchers
    with BeforeAndAfterAll
    with ScalaCheckDrivenPropertyChecks {

  import WriteJournalDaoQueueModelSpec._

  private implicit val system: ActorSystem = ActorSystem("write-journal-dao-queue-model-spec")

  /** The threads that offer writes concurrently. */
  private val offerers: ExecutionContextExecutorService =
    ExecutionContext.fromExecutorService(Executors.newFixedThreadPool(8))

  override def afterAll(): Unit = {
    offerers.shutdown()
    Await.result(system.terminate(), 30.seconds)
    ()
  }

  /** How long a completion of the driver may take to free its slot in the stream of the queue. */
  private val SettleMillis = 30L

  private def await(clue: => String)(condition: => Boolean): Unit = {
    val deadline = 10.seconds.fromNow
    while (!condition && deadline.hasTimeLeft()) Thread.sleep(2)
    if (!condition) fail(clue)
  }

  private def resultOf(write: Future[Long]): Try[Long] = Try(Await.result(write, 5.seconds))

  private def shouldBeFull(result: Try[Long], bufferSize: Int): Assertion =
    result match {
      case Failure(full: JournalWriteQueueFullException) =>
        full.bufferSize shouldBe bufferSize
        full.getMessage should include("queue-buffer-size")
        full.getCause shouldBe null
      case other => fail(s"D3, D6: expected the queue to refuse the write as full, but it ended with $other")
    }

  private def shouldBeClosedWithCause(result: Try[Long]): Assertion =
    result match {
      case Failure(closed: JournalWriteQueueClosedException) =>
        withClue("D5: the cause of a write refused after the stop:")(closed.getCause should not be null)
      case other => fail(s"D5: expected the write to be refused as closed after the stop, but it ended with $other")
    }

  /** Offers probes until the queue refuses one as closed: the stop is then observed. Before that a probe can be
    * accepted, and complete or not, or be refused because the buffer is full.
    */
  private def awaitStopped(under: QueueUnderTest, queue: QueueId): Unit = {
    val deadline = 10.seconds.fromNow
    @tailrec
    def loop(): Unit =
      Try(Await.result(under.probe(queue), 200.millis)) match {
        case Failure(_: JournalWriteQueueClosedException) => ()
        case Failure(_: JournalWriteQueueFullException | _: TimeoutException) if deadline.hasTimeLeft() =>
          Thread.sleep(10); loop()
        case Success(_) if deadline.hasTimeLeft() => Thread.sleep(10); loop()
        case other =>
          fail(s"D5: after dispose() $queue must refuse a write as closed, but a probe ended with $other")
      }
    loop()
  }

  /** P-seq: runs one case against the model, one operation after another, and waits after each until the queues have
    * settled.
    */
  private def runSequential(c: SequentialCase): Seen = {
    val under = new QueueUnderTest(c.bufferSize, c.writeParallelism, c.queueParallelism)
    try {
      var models   = under.queueIds.map(_ -> QueueModel(math.max(c.bufferSize, 1), c.writeParallelism)).toMap
      var writes   = Map.empty[Long, Future[Long]]
      var arrived  = Vector.empty[Long]
      var stranded = Vector.empty[Long]
      var disposed = false
      var seen     = Seen()
      var nextId   = 1L

      def held: Vector[(QueueId, Long)] = under.queueIds.flatMap(queue => models(queue).held.map(queue -> _))

      /* The writes of `started`, and no others, reach the driver; writes that it holds or that wait stay incomplete. */
      def settle(started: Vector[Long]): Unit = {
        val expected = arrived.size + started.size
        await(s"D4: accepted writes $started did not reach the driver, which received ${under.driver.arrivals}") {
          under.driver.arrivals.size >= expected
        }
        val now = under.driver.arrivals
        withClue(s"the driver received $now, after $arrived:") {
          withClue("D1: writes reach the driver once, in the order accepted:") {
            now.take(arrived.size) shouldBe arrived
            // writes that start together start their streams concurrently, so their order among them is not defined
            (now.drop(arrived.size) should contain).theSameElementsAs(started)
          }
        }
        arrived = now
        models.values.flatMap(model => model.held ++ model.waiting).foreach { id =>
          withClue(s"D2, D4: write $id is accepted and the driver has not completed it:") {
            writes(id).value shouldBe None
          }
        }
      }

      def complete(pick: Int, success: Boolean): Unit = {
        val candidates = held
        if (candidates.nonEmpty) {
          val (queue, id) = candidates(pick % candidates.size)
          if (success) {
            under.driver.succeed(id)
            withClue(s"D4: the result of write $id:")(resultOf(writes(id)) shouldBe Success(id))
          } else {
            under.driver.fail(id)
            resultOf(writes(id)) match {
              case Failure(failure: DriverWriteFailure) => failure.id shouldBe id
              case other => fail(s"D4: write $id must end with the failure of the driver, but ended with $other")
            }
            seen = seen.copy(failedByDriver = seen.failedByDriver + 1)
          }
          val before = models(queue)
          val after  = before.complete(id)
          models = models.updated(queue, after)
          settle(after.held.diff(before.running.map(_._1)))
          if (!disposed) Thread.sleep(SettleMillis)
        }
      }

      c.ops.zipWithIndex.foreach { case (op, step) =>
        withClue(s"step $step ($op) of $c:") {
          op match {
            case Offer(kind, index) =>
              val queue = QueueId(kind, index)
              val id    = nextId
              nextId += 1
              val write = under.offerInOrder(queue, id)
              writes = writes.updated(id, write)
              if (disposed) {
                shouldBeClosedWithCause(resultOf(write))
                seen = seen.copy(refusedClosed = seen.refusedClosed + 1)
                settle(Vector.empty)
              } else
                models(queue).offer(id) match {
                  case Some(next) =>
                    val started = next.held.diff(models(queue).held)
                    models = models.updated(queue, next)
                    seen = seen.copy(accepted = seen.accepted + 1)
                    settle(started)
                  case None =>
                    shouldBeFull(resultOf(write), c.bufferSize)
                    seen = seen.copy(refusedFull = seen.refusedFull + 1)
                    settle(Vector.empty)
                }
            case ReleaseOne(pick) => complete(pick, success = true)
            case FailOne(pick)    => complete(pick, success = false)
            case Dispose =>
              under.dispose()
              stranded = under.queueIds.flatMap(models(_).waiting)
              models = models.map { case (queue, model) => queue -> model.copy(waiting = Vector.empty) }
              disposed = true
              under.queueIds.foreach(awaitStopped(under, _))
              settle(Vector.empty)
          }
        }
      }

      withClue(s"after the operations of $c:") {
        // The driver completes what it holds, and the waiting writes of a running queue follow.
        while (held.nonEmpty) complete(0, success = true)
        Thread.sleep(SettleMillis)
        settle(Vector.empty)
        stranded.foreach { id =>
          writes(id).value match {
            case None                                                                    => ()
            case Some(Failure(_: JournalWriteQueueClosedException)) if c.bufferSize == 0 => ()
            case other => fail(s"D7: write $id still waited when the queue stopped, but ended with $other")
          }
        }
      }
      seen.copy(stranded = stranded.size)
    } finally under.close()
  }

  /** Runs `body` on the offering threads once for each element, all released at the same time. */
  private def concurrently[A, B](elements: Vector[A])(body: A => B): () => Vector[B] = {
    val go = new CountDownLatch(1)
    val tasks = elements.map { element =>
      Future {
        go.await()
        body(element)
      }(offerers)
    }
    go.countDown()
    () => tasks.map(Await.result(_, 30.seconds))
  }

  /** Waits until `count` has not changed for 200ms and `enough` holds, or for 5 seconds. */
  private def awaitQuiet(enough: => Boolean)(count: => Long): Unit = {
    val deadline = 5.seconds.fromNow
    var last     = count
    var since    = System.nanoTime()
    while (deadline.hasTimeLeft() && !(enough && System.nanoTime() - since >= 200.millis.toNanos)) {
      Thread.sleep(5)
      val now = count
      if (now != last) {
        last = now
        since = System.nanoTime()
      }
    }
  }

  /** P-burst: one write per queue holds a slot of it while the driver is stopped, as in section 4.3 of the design, and
    * then all offers of the case are made at the same time.
    */
  private def runBurst(c: BurstCase): Vector[Accepted] = {
    val under = new QueueUnderTest(c.bufferSize, c.writeParallelism, c.queueParallelism)
    try {
      val used  = c.offers.distinct
      val heads = used.zipWithIndex.map { case (queue, i) => (i + 1L) -> under.offer(queue, i + 1L) }
      await(s"the first write of each queue did not reach the driver: ${under.driver.arrivals}") {
        under.driver.arrivals.size == used.size
      }
      val numbered = c.offers.zipWithIndex.map { case (queue, i) => queue -> (used.size + i + 1L) }
      val writes   = concurrently(numbered) { case (queue, id) => (queue, id, under.offer(queue, id)) }.apply()

      val capacity                     = math.max(c.bufferSize, 1)
      val offeredTo: Map[QueueId, Int] = c.offers.groupBy(identity).map { case (queue, all) => queue -> all.size }
      def upper(queue: QueueId): Int   = math.min(offeredTo(queue), capacity + c.writeParallelism - 1)
      def completed: Int               = writes.count(_._3.isCompleted)
      val leastRefused                 = used.map(queue => offeredTo(queue) - upper(queue)).sum
      awaitQuiet(completed >= leastRefused)(completed + under.driver.arrivals.size + under.activity)

      // The driver is still stopped, so a write that has completed is one that its queue refused.
      val (refused, accepted) = writes.partition(_._3.isCompleted)
      refused.foreach { case (queue, id, write) =>
        withClue(s"D3: write $id of $queue in $c:")(shouldBeFull(write.value.get, c.bufferSize))
      }
      val counts = used.map { queue =>
        Accepted(
          queue,
          offeredTo(queue),
          accepted.count(_._1 == queue),
          math.min(offeredTo(queue), capacity),
          upper(queue)
        )
      }
      counts.foreach { count =>
        withClue(s"D6: $count in $c:") {
          count.accepted should be >= count.lower
          count.accepted should be <= count.upper
        }
      }

      under.driver.open()
      val expected = heads ++ accepted.map { case (_, id, write) => id -> write }
      expected.foreach { case (id, write) =>
        withClue(s"D4: accepted write $id in $c:")(resultOf(write) shouldBe Success(id))
      }
      withClue(s"D4: each accepted write reached the driver once, and no refused one did, in $c:") {
        under.driver.arrivals.sorted shouldBe expected.map(_._1).sorted
      }
      counts
    } finally under.close()
  }

  "P-seq: offers, completions of the driver and dispose() one after another agree with the model (D1 to D7)" in {
    var cases          = 0
    var withAccepted   = 0
    var withFull       = 0
    var withClosed     = 0
    var withFailOne    = 0
    var stranded       = 0
    var casesWithStray = 0
    forAll(sequentialCases, minSuccessful(100)) { c =>
      val seen = runSequential(c)
      cases += 1
      if (seen.accepted > 0) withAccepted += 1
      if (seen.refusedFull > 0) withFull += 1
      if (seen.refusedClosed > 0) withClosed += 1
      if (seen.failedByDriver > 0) withFailOne += 1
      stranded += seen.stranded
      if (seen.stranded > 0) casesWithStray += 1
    }
    info(
      s"$cases cases; with an accepted write $withAccepted, refused as full $withFull, refused as closed " +
      s"$withClosed, failed by the driver $withFailOne; D7: $stranded writes still waiting at a stop, in " +
      s"$casesWithStray cases"
    )
    withClue("cases with an accepted write:")(withAccepted should be >= 1)
    withClue("cases with a write refused as full:")(withFull should be >= 1)
    withClue("cases with a write refused as closed after dispose():")(withClosed should be >= 1)
    withClue("cases with a write that the driver failed:")(withFailOne should be >= 1)
  }

  "P-burst: concurrent offers are accepted within the range of D6, and no accepted write is lost (D3, D4, D6)" in {
    var cases         = 0
    var aboveLower    = 0
    var atUpper       = 0
    var withRefused   = 0
    var severalQueues = 0
    forAll(burstCases, minSuccessful(100)) { c =>
      val counts = runBurst(c)
      cases += 1
      if (counts.exists(q => q.accepted > q.lower)) aboveLower += 1
      if (counts.exists(q => q.upper > q.lower && q.accepted == q.upper)) atUpper += 1
      if (counts.exists(q => q.accepted < q.offered)) withRefused += 1
      if (counts.size > 1) severalQueues += 1
    }
    info(
      s"$cases cases; accepted above the lower bound $aboveLower, at an upper bound above the lower one $atUpper, " +
      s"with a refused write $withRefused, with several queues $severalQueues"
    )
    withClue("cases that accept more than the lower bound:")(aboveLower should be >= 1)
    withClue("cases that accept as many as the upper bound:")(atUpper should be >= 1)
    withClue("cases in which the burst overflows:")(withRefused should be >= 1)
  }

  "the rows of section 4.3: with one write in the driver, writes offered one after another" - {
    Seq((0, 10), (1, 11), (2, 12), (8, 18)).foreach { case (bufferSize, offers) =>
      Seq[Kind](Put, Delete).foreach { kind =>
        s"queue-buffer-size = $bufferSize, $offers writes of kind $kind: the first max(n, 1) wait and run in order" in {
          val under = new QueueUnderTest(bufferSize, writeParallelism = 1, queueParallelism = 1)
          try {
            val queue = QueueId(kind, 0)
            val first = under.offerInOrder(queue, 1L)
            await("the first write did not reach the driver")(under.driver.arrivals == Vector(1L))
            val writes              = (2L to offers + 1L).map(id => id -> under.offerInOrder(queue, id)).toVector
            val capacity            = math.max(bufferSize, 1)
            val (accepted, refused) = writes.splitAt(capacity)
            refused.size shouldBe offers - capacity
            refused.foreach { case (id, write) =>
              withClue(s"D2, D3: write $id:")(shouldBeFull(resultOf(write), bufferSize))
            }
            accepted.foreach { case (id, write) => withClue(s"D2: write $id:")(write.value shouldBe None) }
            val inOrder = (1L -> first) +: accepted
            inOrder.zipWithIndex.foreach { case ((id, write), i) =>
              await(s"D1: write $id did not reach the driver: ${under.driver.arrivals}") {
                under.driver.arrivals.size > i
              }
              under.driver.arrivals shouldBe inOrder.take(i + 1).map(_._1)
              under.driver.succeed(id)
              withClue(s"D4: write $id:")(resultOf(write) shouldBe Success(id))
            }
            under.driver.arrivals shouldBe (1L to capacity + 1L).toVector
          } finally under.close()
        }
      }
    }
  }

  "after dispose()" - {
    Seq(0, 1, 8).foreach { bufferSize =>
      s"queue-buffer-size = $bufferSize: every queue refuses each write as closed, with a cause (D5)" in {
        val under = new QueueUnderTest(bufferSize, writeParallelism = 1, queueParallelism = 2)
        try {
          under.dispose()
          under.queueIds.foreach(awaitStopped(under, _))
          var id = 0L
          under.queueIds.foreach { queue =>
            (1 to 5).foreach { _ =>
              id += 1
              withClue(s"write $id of $queue:")(shouldBeClosedWithCause(resultOf(under.offer(queue, id))))
            }
          }
          under.driver.arrivals shouldBe empty
        } finally under.close()
      }

      s"queue-buffer-size = $bufferSize: the write in the driver completes, the waiting ones never run (D4, D7)" in {
        val under = new QueueUnderTest(bufferSize, writeParallelism = 1, queueParallelism = 1)
        try {
          val running = under.queueIds.zipWithIndex.map { case (queue, i) =>
            val id    = i * 100L + 1
            val first = under.offerInOrder(queue, id)
            await(s"write $id did not reach the driver")(under.driver.arrivals.contains(id))
            val waiting = Vector.tabulate(math.max(bufferSize, 1))(n => under.offerInOrder(queue, id + n + 1))
            (queue, id, first, waiting)
          }
          under.dispose()
          under.queueIds.foreach(awaitStopped(under, _))
          running.foreach { case (queue, id, first, _) =>
            first.value shouldBe None
            under.driver.succeed(id)
            withClue(s"D4: write $id of $queue:")(resultOf(first) shouldBe Success(id))
          }
          Thread.sleep(200)
          under.driver.arrivals shouldBe running.map(_._2)
          running.foreach { case (queue, _, _, waiting) =>
            waiting.foreach { write =>
              write.value match {
                case None                                                                  => ()
                case Some(Failure(_: JournalWriteQueueClosedException)) if bufferSize == 0 => ()
                case other => fail(s"D7: a write that waited in $queue ended with $other")
              }
            }
          }
        } finally under.close()
      }
    }
  }

  "concurrent offers with one write in the driver (the burst rows of section 4.3)" - {
    for {
      bufferSize <- Seq(0, 1, 8, 64)
      writeParallelism <- Seq(1, 16)
    } {
      s"queue-buffer-size = $bufferSize, write-parallelism = $writeParallelism, 10 times (D3, D4, D6)" in {
        val offers = Vector.fill(bufferSize + writeParallelism + 40)(QueueId(Put, 0))
        val accepted = Vector.fill(10) {
          runBurst(BurstCase(bufferSize, writeParallelism, queueParallelism = 1, offers)).head.accepted
        }
        info(s"accepted of ${offers.size}: ${accepted.sorted.mkString(",")}")
      }
    }
  }

  "dispose() while writes are offered concurrently" - {
    for {
      bufferSize <- Seq(0, 1, 8)
      writeParallelism <- Seq(1, 16)
    } {
      s"queue-buffer-size = $bufferSize, write-parallelism = $writeParallelism, 10 times (D3, D4, D5, D7)" in {
        var succeeded = 0
        var full      = 0
        var closed    = 0
        var pending   = 0
        (1 to 10).foreach { round =>
          withClue(s"round $round:") {
            val under = new QueueUnderTest(bufferSize, writeParallelism, queueParallelism = 2)
            try {
              // Each thread offers writes until dispose() has returned, and five more after that (at most 100 in all),
              // so that offers are made before dispose(), while it runs and after it.
              val disposed = new AtomicBoolean(false)
              val ids      = new AtomicLong()
              val made     = new AtomicLong()
              val offered = concurrently(Vector.range(0, 8)) { thread =>
                var mine  = Vector.empty[(Long, Future[Long])]
                var after = 0
                while (after < 5 && mine.size < 100) {
                  if (disposed.get) after += 1
                  val id    = ids.incrementAndGet()
                  val queue = under.queueIds((thread + mine.size) % under.queueIds.size)
                  mine :+= (id -> under.offer(queue, id))
                  made.incrementAndGet()
                  Thread.sleep(1)
                }
                mine
              }
              await("40 offers and one write in the driver before dispose()") {
                made.get >= 40 && under.driver.arrivals.nonEmpty
              }
              under.dispose()
              disposed.set(true)
              val writes = offered().flatten
              under.queueIds.foreach(awaitStopped(under, _))
              under.queueIds.zipWithIndex.foreach { case (queue, i) =>
                withClue(s"a write offered after the stop of $queue was seen:") {
                  shouldBeClosedWithCause(resultOf(under.offer(queue, 10000L + i)))
                }
              }
              under.driver.open()
              awaitQuiet(under.driver.arrivals.forall(id => writes.exists(w => w._1 == id && w._2.isCompleted))) {
                writes.count(_._2.isCompleted) + under.driver.arrivals.size + under.activity
              }
              val arrivals = under.driver.arrivals
              arrivals.distinct shouldBe arrivals
              writes.foreach { case (id, write) =>
                withClue(s"write $id:") {
                  write.value match {
                    case Some(Success(result)) =>
                      result shouldBe id
                      arrivals should contain(id)
                      succeeded += 1
                    case other =>
                      withClue(s"D4: a write that reached the driver ended with $other:") {
                        arrivals should not contain id
                      }
                      other match {
                        case None => pending += 1
                        case Some(result @ Failure(_: JournalWriteQueueFullException)) =>
                          shouldBeFull(result, bufferSize)
                          full += 1
                        case Some(Failure(failure: JournalWriteQueueClosedException)) =>
                          if (bufferSize != 0) failure.getCause should not be null
                          closed += 1
                        case _ => fail(s"a write offered around dispose() ended with $other")
                      }
                  }
                }
              }
            } finally under.close()
          }
        }
        info(s"succeeded $succeeded, refused as full $full, refused as closed $closed, D7 incomplete $pending")
        withClue("writes that ran:")(succeeded should be >= 1)
        withClue("writes refused as closed:")(closed should be >= 1)
      }
    }
  }
}
