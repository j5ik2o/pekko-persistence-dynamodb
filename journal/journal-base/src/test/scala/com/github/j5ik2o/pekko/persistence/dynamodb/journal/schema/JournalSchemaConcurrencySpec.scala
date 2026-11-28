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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema

import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.AttributeName
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalColumnsDefConfig
import org.apache.pekko.actor.{ Actor, ActorSystem, Props }
import org.apache.pekko.pattern.ask
import org.apache.pekko.util.Timeout
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.{
  Callable,
  ConcurrentLinkedQueue,
  ExecutorService,
  Executors,
  ForkJoinPool,
  RecursiveTask,
  TimeUnit
}
import scala.concurrent.duration._
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.util.control.NonFatal

object JournalSchemaConcurrencySpec {

  private val W = WriteTokenColumnSupport

  val Groups: Int = 64
  val Marks: Int  = 7

  /** The write-token column of a group and a mark: each group of builds names columns that no other group names. */
  def tokenOf(group: Int, mark: Int): String = s"mark-$group-$mark"

  private val configured: Vector[Vector[JournalColumnsDefConfig]] =
    Vector.tabulate(Groups, Marks)((g, m) => W.columnsOf(W.baseNames, Some(tokenOf(g, m))))

  /** The columns of the fix: the message column is named write-token, the write-token column another name. */
  private val fixed: Vector[Vector[JournalColumnsDefConfig]] = Vector.tabulate(Groups, Marks) { (g, m) =>
    W.columnsOf(
      W.baseNames.updated(JournalColumnsDefConfig.messageColumnNameKey, W.defaultTokenName),
      Some(tokenOf(g, m))
    )
  }

  private val clashing: Map[String, String] =
    W.baseNames.updated(JournalColumnsDefConfig.messageColumnNameKey, W.defaultTokenName)

  /** The kinds of build that one operation does, each with what it must give whichever thread runs it. */
  val Kinds: Vector[String] = Vector(
    "the factory names the configured column",
    "a copy of a schema of the factory names the configured column",
    "the constructor names the default column",
    "the constructor refuses a column named write-token",
    "the factory and a copy of the fix name the configured column and keep message = write-token",
    "a copy of a schema of the factory refuses a column named as the configured column"
  )

  final class Tally {
    val operations: AtomicLong                    = new AtomicLong(0)
    val wrong: Vector[AtomicLong]                 = Vector.fill(Kinds.size)(new AtomicLong(0))
    val unexpected: ConcurrentLinkedQueue[String] = new ConcurrentLinkedQueue[String]()

    def problems: Seq[String] = {
      val byKind = Kinds.indices.collect {
        case k if wrong(k).get != 0 => s"${Kinds(k)}: ${wrong(k).get} wrong"
      }
      val thrown = if (unexpected.isEmpty) Nil else Seq(s"unexpected throwables, the first: ${unexpected.peek}")
      byKind ++ thrown
    }
  }

  private def refuses(build: => JournalSchema): Boolean =
    try { build; false }
    catch { case _: IllegalArgumentException => true }

  /** One build of the kind `i % Kinds.size`, with the columns of `group`; `pause` runs inside the arguments of a copy.
    */
  def operate(tally: Tally, group: Int, i: Int, pause: () => Unit = () => ()): Unit = {
    val mark  = i % Marks
    val token = tokenOf(group, mark)
    tally.operations.incrementAndGet()
    val ok =
      try {
        (i % Kinds.size) match {
          case 0 =>
            W.factoryOf(configured(group)(mark)).writeToken.value == token
          case 1 =>
            W.factoryOf(configured(group)(mark)).copy(tags = {
                pause(); AttributeName(s"labels-$i")
              }
              ).writeToken.value ==
              token
          case 2 =>
            W.construct(W.baseNames).writeToken == JournalSchema.defaultWriteToken
          case 3 =>
            refuses(W.construct(clashing))
          case 4 =>
            val schema = W.factoryOf(fixed(group)(mark)).copy(tags = { pause(); AttributeName(s"labels-$i") })
            schema.writeToken.value == token && schema.message.value == W.defaultTokenName
          case _ =>
            refuses(W.factoryOf(configured(group)(mark)).copy(tags = { pause(); AttributeName(token) }))
        }
      } catch {
        case NonFatal(e) =>
          tally.unexpected.add(s"${Kinds(i % Kinds.size)}: $e")
          true
      }
    if (!ok) tally.wrong(i % Kinds.size).incrementAndGet()
  }

  final class Builder(tally: Tally) extends Actor {
    override def receive: Receive = { case (group: Int, count: Int) =>
      (0 until count).foreach(i => operate(tally, group, i))
      sender() ! "done"
    }
  }
}

/** #1026, review of the hand-over of the write-token column (P1 to P5): schemas built at the same time on many threads
  * each take their own write-token column, and the check in the body of each uses that column. Every operation is one
  * of six kinds of build, so a run covers each kind on every thread.
  */
final class JournalSchemaConcurrencySpec extends AnyFreeSpec with Matchers {

  import JournalSchemaConcurrencySpec._

  private def expectNoProblem(tally: Tally, operations: Long): Unit = {
    tally.problems shouldBe empty
    tally.operations.get shouldBe operations
  }

  "P1: platform threads" in {
    val tally   = new Tally
    val threads = 8
    val each    = 12000
    val workers = (0 until threads).map { t =>
      new Thread(new Runnable {
        override def run(): Unit = (0 until each).foreach(i => operate(tally, t, i))
      })
    }
    workers.foreach(_.start())
    workers.foreach(_.join(TimeUnit.MINUTES.toMillis(2)))
    workers.foreach(_.isAlive shouldBe false)
    expectNoProblem(tally, threads.toLong * each)
  }

  "P2: Futures on the global ExecutionContext" in {
    implicit val ec: ExecutionContext = ExecutionContext.global
    val tally                         = new Tally
    val futures                       = 2000
    val each                          = 30
    val all = Future.sequence((0 until futures).map { f =>
      Future((0 until each).foreach(i => operate(tally, f % Groups, i)))
    })
    Await.result(all, 2.minutes)
    expectNoProblem(tally, futures.toLong * each)
  }

  "P3: ForkJoin tasks that fork and join, so a joining thread runs other tasks" in {
    val tally = new Tally
    val each  = 12
    final class Task(id: Int, depth: Int) extends RecursiveTask[Integer] {
      override def compute(): Integer = {
        (0 until each).foreach(i => operate(tally, id % Groups, i))
        if (depth == 0) Integer.valueOf(1)
        else {
          val left  = new Task(id * 2, depth - 1)
          val right = new Task(id * 2 + 1, depth - 1)
          left.fork()
          right.fork()
          (0 until each).foreach(i => operate(tally, id % Groups, each + i))
          Integer.valueOf(right.join().intValue + left.join().intValue)
        }
      }
    }
    val pool  = new ForkJoinPool(8)
    val depth = 10
    val leaves =
      try pool.invoke(new Task(1, depth)).intValue
      finally pool.shutdown()
    leaves shouldBe (1 << depth)
    val inner = (1 << depth) - 1
    expectNoProblem(tally, leaves.toLong * each + inner.toLong * each * 2)
  }

  "P4: virtual threads that park inside the arguments of a copy (Java 21 and later)" in {
    // Java 19 and 20 have the method as a preview that throws unless the preview is enabled, so the version decides.
    val specification = System.getProperty("java.specification.version")
    val feature       = specification.stripPrefix("1.").takeWhile(_.isDigit).toInt
    assume(feature >= 21, s"virtual threads need Java 21; this is Java $specification")
    val executor = classOf[Executors]
      .getMethod("newVirtualThreadPerTaskExecutor")
      .invoke(null)
      .asInstanceOf[ExecutorService]
    val isVirtual = classOf[Thread].getMethod("isVirtual")
    val tally     = new Tally
    val virtual   = new AtomicLong(0)
    val tasks     = 2000
    val each      = Kinds.size
    val callables = new java.util.ArrayList[Callable[Unit]]()
    (0 until tasks).foreach { t =>
      callables.add(new Callable[Unit] {
        override def call(): Unit = {
          if (isVirtual.invoke(Thread.currentThread()).asInstanceOf[Boolean]) virtual.incrementAndGet()
          (0 until each).foreach(i => operate(tally, t % Groups, i, () => Thread.sleep(1)))
        }
      })
    }
    try {
      val results = executor.invokeAll(callables)
      (0 until results.size).foreach(i => results.get(i).get(2, TimeUnit.MINUTES))
    } finally {
      executor.shutdown()
      executor.awaitTermination(1, TimeUnit.MINUTES)
    }
    virtual.get shouldBe tasks
    expectNoProblem(tally, tasks.toLong * each)
  }

  "P5: Pekko actors" in {
    val system = ActorSystem("journal-schema-concurrency-spec")
    try {
      val tally                         = new Tally
      val actors                        = 16
      val messages                      = 20
      val each                          = 30
      implicit val timeout: Timeout     = Timeout(2.minutes)
      implicit val ec: ExecutionContext = system.dispatcher
      val builders = (0 until actors).map(a => system.actorOf(Props(new Builder(tally)), s"builder-$a"))
      val replies = for {
        m <- 0 until messages
        (builder, a) <- builders.zipWithIndex
      } yield builder ? (((a * messages + m) % Groups, each))
      Await.result(Future.sequence(replies), 2.minutes)
      expectNoProblem(tally, actors.toLong * messages * each)
    } finally Await.result(system.terminate(), 1.minute)
  }

  "on one pooled thread, a build refused in the body of a copy is followed by builds that take their own column" - {
    val W = WriteTokenColumnSupport
    val fixedSchema = W.factoryOf(
      W.columnsOf(W.baseNames.updated(JournalColumnsDefConfig.messageColumnNameKey, W.defaultTokenName), Some("mark"))
    )
    val configuredSchema = W.factoryOf(W.columnsOf(W.baseNames, Some("mark-of-write")))
    def onOneThread[A](tasks: Seq[() => A]): Seq[(A, Thread)] = {
      val executor = Executors.newSingleThreadExecutor()
      try
        tasks.map { task =>
          executor
            .submit(new Callable[(A, Thread)] {
              override def call(): (A, Thread) = (task(), Thread.currentThread())
            }).get(1, TimeUnit.MINUTES)
        }
      finally executor.shutdown()
    }
    val refusedCopy: () => String = () =>
      try { fixedSchema.copy(message = AttributeName("mark")); "built" }
      catch { case e: IllegalArgumentException => "refused: " + e.getMessage }

    "the copy is refused; the constructor then names the default column, and a copy its schema's column" in {
      val results = onOneThread(
        Seq[() => String](
          refusedCopy,
          () => W.construct(W.baseNames).writeToken.value,
          () => configuredSchema.copy(tags = AttributeName("labels")).writeToken.value
        )
      )
      results.map(_._2).distinct should have size 1
      results.map(_._1) shouldBe Seq(
        "refused: " + W.clashMessage(JournalColumnsDefConfig.messageColumnNameKey, "mark"),
        W.defaultTokenName,
        "mark-of-write"
      )
    }

    "the copy is refused; the constructor then still refuses a column named write-token" in {
      val results = onOneThread(
        Seq[() => String](
          refusedCopy,
          () =>
            try {
              W.construct(W.baseNames.updated(JournalColumnsDefConfig.messageColumnNameKey, W.defaultTokenName))
              "built"
            } catch { case e: IllegalArgumentException => "refused: " + e.getMessage }
        )
      )
      results.map(_._2).distinct should have size 1
      results.map(_._1) shouldBe Seq(
        "refused: " + W.clashMessage(JournalColumnsDefConfig.messageColumnNameKey, "mark"),
        "refused: " + W.clashMessage(JournalColumnsDefConfig.messageColumnNameKey, W.defaultTokenName)
      )
    }
  }
}
