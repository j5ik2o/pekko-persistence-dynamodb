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
import org.apache.pekko.persistence.PersistentRepr
import org.apache.pekko.stream.{ KillSwitches, Materializer, SystemMaterializer }
import org.apache.pekko.stream.scaladsl.{ Keep, Sink, Source }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{
  AttributeMap,
  AttributeName,
  CapabilityProfile,
  DdbClientAdapter,
  Operation,
  OperationResult,
  TableName
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization.FlowPersistentReprSerializer
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.{ InMemoryDdbAdapter, JournalRowStore }
import com.github.j5ik2o.pekko.persistence.dynamodb.metrics.MetricsReporter
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }

import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import scala.collection.mutable
import scala.concurrent.duration._
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.util.{ Failure, Success }

/** The table, the drivers, and the replay driver of `ReplayLoopSpec`.
  *
  * Every name that stage 4 adds to the main code is used in this file only, so this file is the shape that the
  * implementation has to match:
  *
  *   - `StrongRowReads` (`private[dynamodb]`), with
  *     `readRowStrongly(persistenceId, sequenceNumber): Source[StrongRowState, NotUsed]`;
  *   - `StrongRowState` with `Live`, `Absent`, and `Unknown` (design 5.4.1, rule 3);
  *   - `DaoSupport.getMessagesAsPersistentReprWithStrongReads(persistenceId, fromSequenceNr, toSequenceNr, batchSize,
  *     refreshInterval, recoveryEventTimeout, strongRowReads, max)`, `private[dynamodb]` (design 5.4.1, rules 1 to 6);
  *   - `JournalRowStore.readRowStrongly(persistenceId, sequenceNumber)`, `private[dynamodb]` (rules 3 and 4).
  */
object ReplayLoopSupport {

  val Pid: String = "replay-loop-1"

  /** `visibleAfter` of a row that the index never shows. */
  val NeverVisible: Int = Int.MaxValue

  sealed trait RowState
  case object Live extends RowState
  case object SoftDeleted extends RowState

  /** A row of the table. A number without a Row is hard deleted or was never written.
    *
    * @param visibleAfter
    *   the index (a lagging GSI) shows the row only after this many index reads in total
    * @param otherPid
    *   the key of this number holds the row of another persistence id; this id has no row for it
    */
  final case class Row(
      seq: Long,
      state: RowState = Live,
      visibleAfter: Int = 0,
      badPayload: Boolean = false,
      otherPid: Boolean = false
  )

  def live(range: Range, visibleAfter: Int = 0): Seq[Row] = range.map(i => Row(i.toLong, Live, visibleAfter))

  def soft(range: Range, bad: Boolean = false): Seq[Row] =
    range.map(i => Row(i.toLong, SoftDeleted, badPayload = bad))

  /** What one strongly consistent read of one number answered. `Broken` is a read whose Source failed. */
  sealed trait Answer
  object Answer {
    case object Present extends Answer
    case object Missing extends Answer
    case object Unknown extends Answer
    case object Broken extends Answer
  }

  sealed trait Event {
    def at: Long
  }
  final case class IndexRead(
      from: Long,
      to: Long,
      max: Long,
      deleted: Option[Boolean],
      returned: Vector[Long],
      at: Long
  ) extends Event
  final case class StrongRead(seq: Long, answer: Answer, at: Long) extends Event

  final case class Timing(indexDelay: FiniteDuration = Duration.Zero, strongDelay: FiniteDuration = Duration.Zero)

  /** @param unknown
    *   the first reads of a number (per number, counted over the whole table) answer `Unknown`
    * @param broken
    *   the first reads of a number fail their Source instead
    * @param afterIndexRead
    *   runs after an index read has fixed its answer, with the number of index reads before it
    * @param scripted
    *   replaces the answer of a strong read, given the number and how many strong reads of it came before
    */
  final class FakeTable(
      initial: Seq[Row],
      val timing: Timing = Timing(),
      unknown: Map[Long, Int] = Map.empty,
      broken: Map[Long, Int] = Map.empty,
      afterIndexRead: (Int, FakeTable) => Unit = (_: Int, _: FakeTable) => (),
      scripted: (Long, Int) => Option[Answer] = (_: Long, _: Int) => None
  ) {
    private val rows        = mutable.Map(initial.map(r => r.seq -> r): _*)
    private val log         = mutable.ArrayBuffer.empty[Event]
    private val starts      = mutable.ArrayBuffer.empty[Long]
    private val unknownLeft = mutable.Map(unknown.toSeq: _*)
    private val brokenLeft  = mutable.Map(broken.toSeq: _*)
    private var queries     = 0
    private val deserial    = mutable.ArrayBuffer.empty[Long]
    private val inFlight    = new AtomicInteger(0)
    private val maxFlight   = new AtomicInteger(0)

    def readStarted(): Unit               = synchronized { starts += System.nanoTime(); () }
    def readStarts: Vector[Long]          = synchronized(starts.toVector)
    def events: Vector[Event]             = synchronized(log.toVector)
    def indexQueries: Int                 = synchronized(queries)
    def strongReads: Vector[StrongRead]   = events.collect { case s: StrongRead => s }
    def maxStrongReadsInFlight: Int       = maxFlight.get()
    def deserializedNumbers: Vector[Long] = synchronized(deserial.toVector)
    def row(seq: Long): Option[Row]       = synchronized(rows.get(seq))
    def remove(seq: Long): Unit           = synchronized { rows.remove(seq); () }
    def softDelete(seq: Long): Unit = synchronized {
      rows.get(seq).foreach(r => rows(seq) = r.copy(state = SoftDeleted))
    }
    def noteDeserialized(seq: Long): Unit = synchronized { deserial += seq; () }
    private[dao] def strongReadStarted(): Unit = {
      maxFlight.accumulateAndGet(inFlight.incrementAndGet(), (a: Int, b: Int) => math.max(a, b))
      ()
    }
    private[dao] def strongReadFinished(): Unit = { inFlight.decrementAndGet(); () }

    def indexRead(from: Long, to: Long, max: Long, deleted: Option[Boolean]): Vector[Row] = synchronized {
      val seen = queries
      queries += 1
      val result = rows.values.toVector
        .filter(r => r.seq >= from && r.seq <= to && !r.otherPid && r.visibleAfter <= seen)
        .filter(r => deleted.forall(wanted => wanted == (r.state == SoftDeleted)))
        .sortBy(_.seq)
        .take(math.min(max, Int.MaxValue.toLong).toInt)
      log += IndexRead(from, to, max, deleted, result.map(_.seq), System.nanoTime())
      afterIndexRead(seen, this)
      result
    }

    def strongRead(seq: Long): Answer = synchronized {
      val earlier = log.count { case s: StrongRead => s.seq == seq; case _ => false }
      val answer: Answer = scripted(seq, earlier).getOrElse {
        if (unknownLeft.getOrElse(seq, 0) > 0) {
          unknownLeft(seq) = unknownLeft(seq) - 1
          Answer.Unknown
        } else if (brokenLeft.getOrElse(seq, 0) > 0) {
          brokenLeft(seq) = brokenLeft(seq) - 1
          Answer.Broken
        } else
          rows.get(seq) match {
            case Some(r) if !r.otherPid && r.state == Live => Answer.Present
            case _                                         => Answer.Missing
          }
      }
      log += StrongRead(seq, answer, System.nanoTime())
      answer
    }
  }

  private def later[A](delay: FiniteDuration)(body: => A)(implicit
      system: ActorSystem,
      ec: ExecutionContext
  ): Future[A] =
    if (delay <= Duration.Zero) Future(body)
    else org.apache.pekko.pattern.after(delay, system.scheduler)(Future(body))

  private def journalRow(pid: PersistenceId, r: Row): JournalRow =
    JournalRow(
      pid,
      SequenceNumber(r.seq),
      r.state == SoftDeleted,
      (if (r.badPayload) "BAD" else s"e${r.seq}").getBytes(StandardCharsets.UTF_8),
      r.seq
    )

  /** A driver on the in-memory table, with the strong reads of stage 4. */
  final class FakeDriver(val system: ActorSystem, table: FakeTable) extends JournalRowReadDriver with StrongRowReads {
    private implicit val as: ActorSystem      = system
    private implicit val ec: ExecutionContext = system.dispatcher
    override def dispose(): Unit              = ()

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
    ): Source[JournalRow, NotUsed] =
      Source
        .lazySource { () =>
          table.readStarted()
          Source
            .future(Future {
              // a blocking sleep: the Pekko scheduler would round a few milliseconds up to its 10 ms tick
              if (table.timing.indexDelay > Duration.Zero) Thread.sleep(table.timing.indexDelay.toMillis)
              table.indexRead(fromSequenceNr.value, toSequenceNr.value, max, deleted)
            }).mapConcat(rows => rows.map(journalRow(persistenceId, _)))
        }.mapMaterializedValue(_ => NotUsed)

    override def highestSequenceNr(
        persistenceId: PersistenceId,
        fromSequenceNr: Option[SequenceNumber],
        deleted: Option[Boolean]
    ): Source[Option[Long], NotUsed] = Source.single(None)

    override def readRowStrongly(
        persistenceId: PersistenceId,
        sequenceNumber: SequenceNumber
    ): Source[StrongRowState, NotUsed] =
      Source
        .lazySource { () =>
          table.readStarted()
          table.strongReadStarted()
          val answer = later(table.timing.strongDelay) {
            try table.strongRead(sequenceNumber.value)
            finally table.strongReadFinished()
          }
          Source.future(answer).map {
            case Answer.Present => StrongRowState.Live: StrongRowState
            case Answer.Missing => StrongRowState.Absent: StrongRowState
            case Answer.Unknown => StrongRowState.Unknown: StrongRowState
            case Answer.Broken  => throw new RuntimeException("injected failure of a strongly consistent read")
          }
        }.mapMaterializedValue(_ => NotUsed)
  }

  /** Turns the text of a row back into an event. `BAD` stands for a payload that cannot be deserialized. */
  final class TextSerializer(onDeserialize: Long => Unit) extends FlowPersistentReprSerializer[JournalRow] {
    override def serialize(persistentRepr: PersistentRepr, tags: Set[String], index: Option[Int])(implicit
        ec: ExecutionContext
    ): Future[JournalRow] = Future.failed(new UnsupportedOperationException("the replay does not serialize"))

    override def deserialize(row: JournalRow)(implicit
        ec: ExecutionContext
    ): Future[(PersistentRepr, Set[String], Long)] = {
      onDeserialize(row.sequenceNumber.value)
      val text = new String(row.message, StandardCharsets.UTF_8)
      if (text == "BAD")
        Future.failed(new IllegalStateException(s"cannot deserialize ${row.sequenceNumber.value}"))
      else
        Future.successful(
          (PersistentRepr(text, row.sequenceNumber.value, row.persistenceId.asString), Set.empty[String], row.ordering)
        )
    }
  }

  def daoFor(driver: JournalRowReadDriver, textSerializer: FlowPersistentReprSerializer[JournalRow])(implicit
      system: ActorSystem
  ): DaoSupport = new DaoSupport {
    override protected val serializer: FlowPersistentReprSerializer[JournalRow] = textSerializer
    override protected def metricsReporter: Option[MetricsReporter]             = None
    override protected val journalRowDriver: JournalRowReadDriver               = driver
    override implicit def ec: ExecutionContext                                  = system.dispatcher
    override implicit def mat: Materializer = SystemMaterializer(system).materializer
  }

  /** The recovery of one actor: Pekko 2.0 windows of `window` from `from` to `min(toRequested, highest)`, each call
    * with `max = min(window, remaining)`, or, with `window = None`, the one call of 1.x and of the TCK.
    */
  final case class Settings(
      highest: Long,
      from: Long = 1L,
      toRequested: Long = Long.MaxValue,
      replayMax: Long = Long.MaxValue,
      window: Option[Int] = Some(3),
      batch: Int = 3,
      tau: Option[FiniteDuration] = Some(10.seconds),
      refresh: FiniteDuration = 5.millis
  ) {
    def to: Long = math.min(toRequested, highest)
  }

  sealed trait Result
  case object Succeeded extends Result
  final case class Failed(cause: Throwable) extends Result
  case object StillRunning extends Result

  /** One call of the loop and the reads that it made, in the order in which the table saw them. */
  final case class Call(from: Long, windowEnd: Long, startedAt: Long, events: Vector[Event]) {

    /** The numbers that this call read strongly for the first time, in order. */
    def firstReads: Vector[Long] = events.collect { case s: StrongRead => s.seq }.distinct

    /** The re-reads of a number whose last answer in this call was unknown or a failure. */
    def unknownRereads: Int = rereads.count { case (_, previous) =>
      previous == Answer.Unknown || previous == Answer.Broken
    }

    /** (the read, the answer of the previous read of that number in this call) for every read but the first one. */
    def rereads: Vector[(StrongRead, Answer)] = {
      val last = mutable.Map.empty[Long, Answer]
      events.flatMap {
        case s: StrongRead =>
          val previous = last.get(s.seq)
          last(s.seq) = s.answer
          previous.map(s -> _)
        case _ => None
      }
    }

    /** Rules 5 and 6 (b) of 5.4.1: a number that answered "absent" is never read again; between two index reads, at
      * most one number that answered "live" is read again, and it is the largest of the numbers known to be live.
      */
    def readDisciplineViolations: Vector[String] = {
      val last       = mutable.Map.empty[Long, Answer]
      val violations = mutable.ArrayBuffer.empty[String]
      var liveAgain  = 0
      events.foreach {
        case _: IndexRead => liveAgain = 0
        case s: StrongRead =>
          last.get(s.seq) match {
            case Some(Answer.Missing) => violations += s"read ${s.seq} again after it answered absent"
            case Some(Answer.Present) =>
              liveAgain += 1
              if (liveAgain > 1) violations += s"read a second live number (${s.seq}) before the next index read"
              val top = last.collect { case (n, Answer.Present) => n }.max
              if (s.seq != top) violations += s"read the live number ${s.seq} again, but the largest known one is $top"
            case _ => ()
          }
          last(s.seq) = s.answer
      }
      violations.toVector
    }
  }

  final case class Outcome(
      result: Result,
      delivered: Vector[Long],
      calls: Vector[Call],
      elapsed: FiniteDuration,
      endedAt: Long
  ) {
    def firstReads: Vector[Long] = calls.flatMap(_.firstReads)
    def events: Vector[Event]    = calls.flatMap(_.events)

    def failure: Throwable = result match {
      case Failed(cause) => cause
      case other         => throw new AssertionError(s"the replay did not fail: $other")
    }
  }

  /** Runs one recovery through the loop of stage 4. A call that has not ended after `bound` counts as still running,
    * and its stream is shut down.
    */
  def replay(
      table: FakeTable,
      driver: JournalRowReadDriver,
      settings: Settings,
      bound: FiniteDuration,
      applyPekkoLimit: Boolean = true
  )(implicit
      system: ActorSystem
  ): Outcome =
    replayOn(driver, new TextSerializer(table.noteDeserialized), () => table.events, settings, bound, applyPekkoLimit)

  def replayOn(
      driver: JournalRowReadDriver,
      textSerializer: FlowPersistentReprSerializer[JournalRow],
      events: () => Vector[Event],
      settings: Settings,
      bound: FiniteDuration,
      applyPekkoLimit: Boolean = true
  )(implicit system: ActorSystem): Outcome = {
    implicit val mat: Materializer = SystemMaterializer(system).materializer
    val dao                        = daoFor(driver, textSerializer)
    val strong                     = driver.asInstanceOf[StrongRowReads]
    val startedAt                  = System.nanoTime()
    val failureObservedAt          = new AtomicReference[Option[Long]](None)
    val deadline                   = startedAt + bound.toNanos
    val delivered                  = mutable.ArrayBuffer.empty[Long]
    val calls                      = Vector.newBuilder[Call]
    var next                       = settings.from
    var remaining                  = settings.replayMax
    var result: Result             = Succeeded
    val to                         = settings.to
    while (result == Succeeded && to > 0 && next <= to && remaining > 0) {
      val (windowEnd, max) = settings.window match {
        case Some(w) => (math.min(to, next + w - 1), math.min(w.toLong, remaining))
        case None    => (to, remaining)
      }
      val before    = events().size
      val callStart = System.nanoTime()
      val count     = new AtomicInteger(0)
      val rows = dao
        .getMessagesAsPersistentReprWithStrongReads(
          Pid,
          next,
          windowEnd,
          settings.batch,
          (settings.refresh, system.scheduler),
          settings.tau,
          strong,
          max = max
        )
      val source = if (applyPekkoLimit) rows.take(max) else rows
      val (kill, done) = source
        .mapAsync(1)(r => Future.fromTry(r))
        .mapError { case cause =>
          failureObservedAt.set(Some(System.nanoTime()))
          cause
        }
        .viaMat(KillSwitches.single)(Keep.right)
        .toMat(Sink.foreach[PersistentRepr] { repr =>
          delivered.synchronized { delivered += repr.sequenceNr; () }
          count.incrementAndGet()
          ()
        })(Keep.both)
        .run()
      try Await.ready(done, math.max(1L, deadline - System.nanoTime()).nanos)
      catch { case _: TimeoutException => () }
      result = done.value match {
        case Some(Success(_))     => Succeeded
        case Some(Failure(cause)) => Failed(cause)
        case None                 => StillRunning
      }
      if (result == StillRunning) kill.shutdown()
      calls += Call(next, windowEnd, callStart, events().drop(before))
      remaining -= count.get()
      next = windowEnd + 1
    }
    val endedAt = failureObservedAt.get().getOrElse(System.nanoTime())
    Outcome(
      result,
      delivered.synchronized(delivered.toVector),
      calls.result(),
      (endedAt - startedAt).nanos,
      endedAt
    )
  }

  // ---- the real JournalRowStore over an in-memory table whose index lags ----

  /** Reads of the items (GetItem) see the table; queries see the index, which shows an item only after `visibleAfter`
    * queries. `failingGets` keys fail their next reads that many times.
    */
  final class LaggingIndexAdapter(keyColumns: Map[TableName, Vector[AttributeName]]) extends DdbClientAdapter {
    private val table   = new InMemoryDdbAdapter(keyColumns)
    private val index   = new InMemoryDdbAdapter(keyColumns)
    private val pending = mutable.ArrayBuffer.empty[(TableName, AttributeMap, Int)]
    private val failing = mutable.Map.empty[AttributeMap, Int]
    private val log     = mutable.ArrayBuffer.empty[Event]
    private val gets    = mutable.ArrayBuffer.empty[Operation.Get]
    private var queries = 0

    override val capabilities: CapabilityProfile = table.capabilities

    def put(tableName: TableName, item: AttributeMap, visibleAfter: Int = 0): Unit = synchronized {
      table.seed(tableName, item)
      pending += ((tableName, item, visibleAfter))
      ()
    }

    /** The next `times` reads of this key fail. */
    def failReads(key: AttributeMap, times: Int): Unit = synchronized { failing(key) = times }

    def reads: Vector[Operation.Get] = synchronized(gets.toVector)
    def events: Vector[Event]        = synchronized(log.toVector)

    override def run(operation: Operation): Source[OperationResult, NotUsed] = synchronized {
      operation match {
        case query: Operation.Query =>
          val seen = queries
          queries += 1
          val ready = pending.filter(_._3 <= seen)
          ready.foreach { case (name, item, _) => index.seed(name, item) }
          pending --= ready
          log += IndexRead(0L, 0L, 0L, None, Vector.empty, System.nanoTime())
          index.run(query)
        case get: Operation.Get =>
          gets += get
          val key  = get.key.values
          val left = failing.getOrElse(key, 0)
          if (left > 0) {
            failing(key) = left - 1
            Source.failed(new RuntimeException("injected failure of a GetItem"))
          } else table.run(get)
        case other => table.run(other)
      }
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = index.queryAll(query)

    override def close(): Unit = ()
  }

  /** A driver on the real `JournalRowStore`: its index reads and its strong reads are the production code. */
  final class StoreBackedDriver(val system: ActorSystem, store: JournalRowStore)
      extends JournalRowReadDriver
      with StrongRowReads {
    override def dispose(): Unit = ()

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
    ): Source[JournalRow, NotUsed] =
      store.read(persistenceId, Some(fromSequenceNr), toSequenceNr, Some(max), deleted)

    override def highestSequenceNr(
        persistenceId: PersistenceId,
        fromSequenceNr: Option[SequenceNumber],
        deleted: Option[Boolean]
    ): Source[Option[Long], NotUsed] = store.highestSequenceNr(persistenceId, fromSequenceNr, deleted)

    override def readRowStrongly(
        persistenceId: PersistenceId,
        sequenceNumber: SequenceNumber
    ): Source[StrongRowState, NotUsed] = store.readRowStrongly(persistenceId, sequenceNumber)
  }

  /** The strong read of the real store, as the harness answer, so that the spec names no new type. */
  def storeAnswer(store: JournalRowStore, persistenceId: PersistenceId, sequenceNr: Long)(implicit
      system: ActorSystem
  ): Answer = {
    implicit val mat: Materializer = SystemMaterializer(system).materializer
    Await.result(
      store.readRowStrongly(persistenceId, SequenceNumber(sequenceNr)).runWith(Sink.head),
      5.seconds
    ) match {
      case StrongRowState.Live    => Answer.Present
      case StrongRowState.Absent  => Answer.Missing
      case StrongRowState.Unknown => Answer.Unknown
    }
  }
}
