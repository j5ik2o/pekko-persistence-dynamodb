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

import org.apache.pekko.actor.ActorSystem
import com.github.j5ik2o.pekko.persistence.dynamodb.config.BackoffConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{ AttributeMap, DdbValue, Operation }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{
  JournalRow,
  PartitionKey,
  PartitionKeyResolver,
  SortKey,
  SortKeyResolver
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.JournalTestSupport.{ disabledBackoff, row, schema }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.JournalRowStore
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Random

/** The scenarios and the random cases of `ReplayLoopSpec`. */
object ReplayLoopSpec {
  import ReplayLoopSupport._

  /** Every live row of `[from, min(to, highest)]` in order, up to `replayMax`. */
  def expected(rows: Seq[Row], settings: Settings): Vector[Long] =
    rows
      .filter(r => r.state == Live && !r.otherPid && r.seq >= settings.from && r.seq <= settings.to)
      .map(_.seq).sorted
      .take(math.min(settings.replayMax, Int.MaxValue.toLong).toInt)
      .toVector

  final case class Scenario(
      name: String,
      rows: Seq[Row],
      settings: Settings,
      firstStrongReads: Set[Long],
      delivered: Option[Vector[Long]] = None,
      unknown: Map[Long, Int] = Map.empty,
      timing: Timing = Timing(),
      /** on main the same scenario never finishes (`Old` of the prototype) */
      hangsOnMain: Boolean = true
  ) {
    def expectedDelivery: Vector[Long] = delivered.getOrElse(expected(rows, settings))
  }

  final case class Case(
      seed: Long,
      rows: Vector[Row],
      settings: Settings,
      unknown: Map[Long, Int],
      broken: Map[Long, Int]
  ) {
    override def toString: String =
      s"seed=$seed rows=${rows.map(r => s"${r.seq}${r.state.toString.take(1)}@${r.visibleAfter}").mkString(",")} " +
      s"$settings unknown=$unknown broken=$broken"

    private def live(n: Long): Option[Row] = rows.find(r => r.seq == n && r.state == Live)

    /** Whether the loop of main (live rows only, wait until the end of each call is visible, no bound) would never
      * finish this recovery: a call that ends neither with `max` events nor with its end number live and visible.
      */
    def hangsOnMain: Boolean = {
      var next      = settings.from
      var remaining = settings.replayMax
      var hangs     = false
      while (!hangs && settings.to > 0 && next <= settings.to && remaining > 0) {
        val (end, max) = settings.window match {
          case Some(w) => (math.min(settings.to, next + w - 1), math.min(w.toLong, remaining))
          case None    => (settings.to, remaining)
        }
        val seen = rows.count(r => r.state == Live && r.visibleAfter != NeverVisible && r.seq >= next && r.seq <= end)
        if (seen >= max) remaining -= max
        else if (live(end).exists(_.visibleAfter != NeverVisible)) remaining -= seen
        else hangs = true
        next = end + 1
      }
      hangs
    }
  }

}

/** The replay loop with `replay-batch-refresh-interval` set (`Gall`, design 5.4.1 of PPD 2.0.0, stage 4). A short read
  * that does not reach the end of the call must end the call when every number between the last row and the end holds
  * no live row (a hole, a deleted prefix), must wait when one of them is live or cannot be read (the index lags), and
  * must fail only at a bound: `recovery-event-timeout` since the current stall, or `4 x replay-batch-size` re-reads of
  * numbers that could not be read.
  *
  * The scenarios are those of the prototype of the design (`ReplayLoopVariantsTrialSpec`, `stage4-variants.txt`); the
  * expected results are the `Gall` column. On main the same scenarios never finish (design 5.4, the `Old` column). S18
  * (a driver without the strong reads refuses to start) is a property of the journal, and is in
  * `ReplayStrongReadsStartupSpec` of journal-v2 and journal-v1.
  */
final class ReplayLoopSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {

  import ReplayLoopSpec._
  import ReplayLoopSupport._

  private implicit val system: ActorSystem = ActorSystem("replay-loop-spec")

  override def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds)
    ()
  }

  /** The bound of one scenario (task: every scenario ends within 5 seconds). */
  private val bound = 5.seconds

  private def run(table: FakeTable, settings: Settings): Outcome =
    replay(table, new FakeDriver(system, table), settings, bound)

  private def runDao(table: FakeTable, settings: Settings): Outcome =
    replay(table, new FakeDriver(system, table), settings, bound, applyPekkoLimit = false)

  private def checkNoReadStartsAfterFailure(table: FakeTable, settings: Settings): Unit = {
    val outcome = run(table, settings)
    outcome.result shouldBe a[Failed]
    Thread.sleep(700)
    table.readStarts.filter(_ > outcome.endedAt) shouldBe empty
    ()
  }

  private def readsFollowTheRules(outcome: Outcome): Unit = {
    outcome.calls.flatMap(_.readDisciplineViolations) shouldBe empty
    ()
  }

  // ---------------------------------------------------------------------------------------------------------------
  // the scenarios of the design
  // ---------------------------------------------------------------------------------------------------------------

  private def numbers(range: Range): Set[Long] = range.map(_.toLong).toSet

  private val scenarios: Seq[Scenario] = Seq(
    Scenario("S1: 10 live rows", live(1 to 10), Settings(10), Set.empty, hangsOnMain = false),
    Scenario("S2: soft deleted prefix 1-4", soft(1 to 4) ++ live(5 to 10), Settings(10), Set.empty),
    Scenario("S3: hard deleted prefix 1-4", live(5 to 10), Settings(10), numbers(1 to 3)),
    Scenario("S4: soft deleted 1-10 (G2), window 3", soft(1 to 10), Settings(10), Set.empty),
    Scenario("S4b: soft deleted 1-10 (G2), one call", soft(1 to 10), Settings(10, window = None), Set.empty),
    Scenario("S5: numbers 8,9 never written (M1)", live(1 to 7) ++ live(10 to 10), Settings(10), numbers(8 to 9)),
    Scenario(
      "S5b: Recovery(toSequenceNr = 8) points at a hole, one call",
      live(1 to 7) ++ live(10 to 10),
      Settings(10, toRequested = 8, window = None),
      numbers(8 to 8)
    ),
    Scenario(
      "S5c: numbers 7,8 never written, the window end 9 holds a row",
      live(1 to 6) ++ live(9 to 10),
      Settings(10),
      Set.empty,
      hangsOnMain = false
    ),
    Scenario(
      "S6: 9,10 lag for 3 index reads",
      live(1 to 8) ++ live(9 to 10, visibleAfter = 3),
      Settings(10),
      numbers(9 to 9),
      hangsOnMain = false
    ),
    Scenario(
      "S6b: 9,10 lag for 3 index reads, one call",
      live(1 to 8) ++ live(9 to 10, visibleAfter = 3),
      Settings(10, window = None),
      numbers(9 to 10),
      hangsOnMain = false
    ),
    Scenario(
      "S6c: 10 lags for 2 index reads after the hole 8,9",
      live(1 to 7) ++ live(10 to 10, visibleAfter = 2),
      Settings(10),
      numbers(8 to 9)
    ),
    Scenario(
      "S14: 8 lags in the middle of a window, 9 is visible (1.x also skips it)",
      live(1 to 7) ++ live(8 to 8, visibleAfter = 4) ++ live(9 to 10),
      Settings(10),
      Set.empty,
      delivered = Some(Vector(1L, 2L, 3L, 4L, 5L, 6L, 7L, 9L, 10L)),
      hangsOnMain = false
    ),
    Scenario(
      "S14b: the same, one call",
      live(1 to 7) ++ live(8 to 8, visibleAfter = 2) ++ live(9 to 10),
      Settings(10, window = None),
      Set.empty,
      hangsOnMain = false
    ),
    Scenario(
      "S15: Recovery(toSequenceNr = 9) points at a hole while 8 lags",
      live(1 to 7) ++ live(8 to 8, visibleAfter = 3) ++ live(10 to 10),
      Settings(10, toRequested = 9),
      numbers(8 to 9)
    ),
    Scenario(
      "S16: 10 lags for 6 index reads, its first two strong reads are unknown",
      live(1 to 9) ++ live(10 to 10, visibleAfter = 6),
      Settings(10),
      numbers(10 to 10),
      unknown = Map(10L -> 2),
      hangsOnMain = false
    ),
    Scenario(
      "S16b: hole 9, then 10 lags; the strong reads of 9 and 10 are unknown twice",
      live(1 to 8) ++ live(10 to 10, visibleAfter = 9),
      Settings(10),
      numbers(9 to 10),
      unknown = Map(9L -> 2, 10L -> 2)
    ),
    Scenario(
      "S16d: Recovery(toSequenceNr = 9) on a hole while 8 lags; the strong reads are unknown once",
      live(1 to 7) ++ live(8 to 8, visibleAfter = 3) ++ live(10 to 10),
      Settings(10, toRequested = 9),
      numbers(8 to 9),
      unknown = Map(8L -> 1, 9L -> 1)
    ),
    Scenario(
      "S17: the key of 9 holds the row of another persistence id, one call",
      live(1 to 8) ++ Seq(Row(9, otherPid = true)) ++ live(10 to 10),
      Settings(10, toRequested = 9, window = None),
      numbers(9 to 9)
    ),
    Scenario(
      "S17b: the same, window 3",
      live(1 to 8) ++ Seq(Row(9, otherPid = true)) ++ live(10 to 10),
      Settings(10, toRequested = 9),
      numbers(9 to 9)
    ),
    Scenario("S8: all rows hard deleted, the head keeps 10 (G1)", Seq.empty, Settings(10), numbers(1 to 10)),
    Scenario(
      "S9: soft deleted prefix whose payloads cannot be deserialized (H2)",
      soft(1 to 4, bad = true) ++ live(5 to 10),
      Settings(10),
      Set.empty
    ),
    Scenario(
      "S10: replayMax 3 after a soft deleted prefix",
      soft(1 to 4) ++ live(5 to 10),
      Settings(10, replayMax = 3),
      Set.empty
    ),
    Scenario(
      "S11: from a snapshot (from 7), soft deleted 1-8",
      soft(1 to 8) ++ live(9 to 10),
      Settings(10, from = 7),
      Set.empty,
      hangsOnMain = false
    ),
    Scenario(
      "S12: hard deleted prefix 1-2000, window 512",
      live(2001 to 2010),
      Settings(2010, window = Some(512), batch = 512),
      numbers(1 to 1536)
    ),
    Scenario(
      "S13: soft deleted prefix 1-2000, window 512",
      soft(1 to 2000) ++ live(2001 to 2010),
      Settings(2010, window = Some(512), batch = 512),
      Set.empty
    ),
    Scenario(
      "S19: window 512, the second window lags for 10 index reads (M1)",
      live(1 to 512) ++ live(513 to 1024, visibleAfter = 10),
      Settings(1024, window = Some(512), batch = 512),
      numbers(1009 to 1024),
      hangsOnMain = false
    ),
    Scenario(
      "S19b: one call, the tail 952-3000 (2049 rows) lags for 5 index reads (M1)",
      live(1 to 951) ++ live(952 to 3000, visibleAfter = 5),
      Settings(3000, window = None, batch = 512),
      numbers(2985 to 3000),
      hangsOnMain = false
    ),
    Scenario(
      "S19c: window 1, 10 lags for 10 index reads (M1)",
      live(1 to 9) ++ live(10 to 10, visibleAfter = 10),
      Settings(10, window = Some(1), batch = 1),
      numbers(10 to 10),
      hangsOnMain = false
    ),
    // review 4, M6: 500 index reads of 4 ms each take longer than tau (1 s), then the tail lags for a few reads only
    Scenario(
      "S20: a long recovery (1500 rows, batch 3) whose tail lags 5 reads, one call (M6)",
      live(1 to 1500) ++ live(1501 to 1503, visibleAfter = 505),
      Settings(1503, window = None, tau = Some(1.second)),
      numbers(1501 to 1503),
      timing = Timing(indexDelay = 4.millis),
      hangsOnMain = false
    ),
    Scenario(
      "S20b: the same, window 512",
      live(1 to 1500) ++ live(1501 to 1503, visibleAfter = 505),
      Settings(1503, window = Some(512), tau = Some(1.second)),
      numbers(1501 to 1503),
      timing = Timing(indexDelay = 4.millis),
      hangsOnMain = false
    )
  )

  "the scenarios of the design (the Gall column of 5.4 and 5.4.1)" - {
    scenarios.foreach { s =>
      s"${s.name}${if (s.hangsOnMain) " [never finishes on main]" else ""}" - {
        s"ends with success and delivers ${if (s.expectedDelivery.size > 12) s"${s.expectedDelivery.size} events"
          else s.expectedDelivery.mkString("[", ",", "]")}" in {
          val table   = new FakeTable(s.rows, s.timing, unknown = s.unknown)
          val outcome = run(table, s.settings)
          outcome.result shouldBe Succeeded
          outcome.delivered shouldBe s.expectedDelivery
        }

        "reads strongly only the numbers that the rules name, and never an answered number again" in {
          val table   = new FakeTable(s.rows, s.timing, unknown = s.unknown)
          val outcome = run(table, s.settings)
          outcome.firstReads.toSet shouldBe s.firstStrongReads
          readsFollowTheRules(outcome)
          // the number of GetItem calls is not pinned: rule 5 reads the largest live number again at each wait, so it
          // grows with the number of waits (review 5, L10). It never exceeds the first reads, the re-reads of numbers
          // that could not be read, and one read per index read
          val strong = outcome.events.collect { case r: StrongRead => r }
          s.unknown.foreach { case (seq, count) =>
            strong.count(r => r.seq == seq && r.answer == Answer.Unknown) shouldBe count
          }
          val indexReads = outcome.events.count(_.isInstanceOf[IndexRead])
          strong.size should be <= (outcome.firstReads.size + outcome.calls.map(_.unknownRereads).sum + indexReads)
          // S19 and S19b: the whole range lags, and the first live number ends the first round of 16 (review 3, M1)
          if (s.name.startsWith("S19")) outcome.firstReads.size should be <= 16
        }
      }
    }

    "S20 is a long recovery: it runs longer than tau and still succeeds" in {
      val s       = scenarios.find(_.name.startsWith("S20:")).get
      val outcome = run(new FakeTable(s.rows, s.timing), s.settings)
      outcome.result shouldBe Succeeded
      outcome.elapsed should be > s.settings.tau.get
    }

    "H2: a soft deleted row whose payload cannot be deserialized is neither deserialized nor delivered" in {
      Seq(
        ("a deleted prefix", soft(1 to 4, bad = true) ++ live(5 to 10), (5L to 10L).toVector),
        ("every row deleted", soft(1 to 10, bad = true), Vector.empty[Long])
      ).foreach { case (name, rows, delivered) =>
        withClue(s"$name: ") {
          Seq(Settings(10), Settings(10, window = None)).foreach { settings =>
            val table   = new FakeTable(rows)
            val outcome = run(table, settings)
            outcome.result shouldBe Succeeded
            outcome.delivered shouldBe delivered
            table.deserializedNumbers shouldBe delivered
          }
        }
      }
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // the bounds (rule 6)
  // ---------------------------------------------------------------------------------------------------------------

  "a lag that never ends fails the call at tau, counted from the stall (S7)" - {
    val rows     = live(1 to 9) ++ live(10 to 10, visibleAfter = NeverVisible)
    val settings = Settings(10, tau = Some(500.millis))

    "fails, delivers the rows it saw, and names recovery-event-timeout and the awaited number" in {
      val table   = new FakeTable(rows)
      val outcome = run(table, settings)
      outcome.result shouldBe a[Failed]
      outcome.delivered shouldBe (1L to 9L).toVector
      outcome.elapsed should be >= 500.millis
      outcome.failure.getMessage should include("recovery-event-timeout")
      outcome.failure.getMessage should include("10")
      readsFollowTheRules(outcome)
    }

    "reads only the number that lags" in {
      val table   = new FakeTable(rows)
      val outcome = run(table, settings)
      outcome.firstReads shouldBe Vector(10L)
    }

    "sends no more reads after the failure" in {
      val table = new FakeTable(rows)
      checkNoReadStartsAfterFailure(table, settings)
    }
  }

  "a strong read that never answers fails the call after 4 x replay-batch-size re-reads (S16c, N4)" - {
    val rows     = live(1 to 9) ++ live(10 to 10, visibleAfter = NeverVisible)
    val settings = Settings(10) // batch 3, so the cap is 12 re-reads
    val unknown  = Map(10L -> Int.MaxValue)

    "fails, names replay-batch-size and the awaited number" in {
      val outcome = run(new FakeTable(rows, unknown = unknown), settings)
      outcome.result shouldBe a[Failed]
      outcome.delivered shouldBe (1L to 9L).toVector
      outcome.failure.getMessage should include("replay-batch-size")
      outcome.failure.getMessage should include("10")
    }

    "stops after at most one re-read past the cap" in {
      val outcome = run(new FakeTable(rows, unknown = unknown), settings)
      val rereads = outcome.calls.map(_.unknownRereads).sum
      rereads should be >= 12
      rereads should be <= 13
      outcome.firstReads shouldBe Vector(10L)
      readsFollowTheRules(outcome)
    }

    "a read whose Source fails counts the same way, and the failure of the call is the cap (L8)" in {
      val outcome = run(new FakeTable(rows, broken = Map(10L -> Int.MaxValue)), settings)
      outcome.result shouldBe a[Failed]
      outcome.failure.getMessage should include("replay-batch-size")
      outcome.calls.map(_.unknownRereads).sum should be <= 13
    }

    "sends no more reads after the failure" in {
      val table = new FakeTable(rows, unknown = unknown)
      checkNoReadStartsAfterFailure(table, settings)
    }

    "the cap is shared by every number that cannot be read" in {
      val table = new FakeTable(
        live(1 to 8) ++ live(9 to 10, visibleAfter = NeverVisible),
        unknown = Map(9L -> Int.MaxValue, 10L -> Int.MaxValue)
      )
      val outcome = run(table, Settings(10, window = None))
      outcome.result shouldBe a[Failed]
      val rereads = outcome.calls.map(_.unknownRereads).sum
      rereads should be >= 12
      rereads should be <= 14
    }

    "the re-reads of a number that answered live do not count" in {
      val table   = new FakeTable(live(1 to 9) ++ live(10 to 10, visibleAfter = 40))
      val outcome = run(table, settings)
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe (1L to 10L).toVector
      readsFollowTheRules(outcome)
    }

    "the first read of each number does not count: a hole of 100 numbers ends the call" in {
      val table   = new FakeTable(live(1 to 3))
      val outcome = run(table, Settings(103, window = None))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe Vector(1L, 2L, 3L)
      outcome.firstReads.toSet shouldBe numbers(4 to 103)
    }

    "one read that fails among 16 absent numbers does not fail the stream (L8)" in {
      val table   = new FakeTable(live(1 to 10), broken = Map(20L -> 1))
      val outcome = run(table, Settings(26, window = None, batch = 10))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe (1L to 10L).toVector
      outcome.firstReads.toSet shouldBe numbers(11 to 26)
      table.strongReads.count(_.seq == 20L) shouldBe 2
      table.strongReads.count(_.seq != 20L) shouldBe 15
    }
  }

  "the wait is measured from the current stall (rule 6 (a), M6)" - {

    "start the stall when a slow index query returns a new live row" in {
      val table    = new FakeTable(live(1 to 1) ++ live(2 to 2, visibleAfter = 1), Timing(indexDelay = 1500.millis))
      val settings = Settings(2, window = None, batch = 3, tau = Some(1.second))
      val outcome  = replay(table, new FakeDriver(system, table), settings, 10.seconds)
      table.strongReads.map(r => r.seq -> r.answer) shouldBe Vector(2L -> Answer.Present)
      withClue(s"delivered ${outcome.delivered}: ") { outcome.result shouldBe Succeeded }
      outcome.delivered shouldBe Vector(1L, 2L)
    }

    "tau is measured again each time the index returns a new row" in {
      // five rows become visible one by one, each after about 20 delayed reads of at least 10 ms (the scheduler tick);
      // the whole wait is longer than tau, every single stall is shorter
      val rows =
        live(1 to 9) ++ (1 to 6).flatMap(i => live((9 + i) to (9 + i), visibleAfter = 3 + 20 * i))
      val table    = new FakeTable(rows)
      val settings = Settings(15, window = None, tau = Some(1.second))
      val outcome  = run(table, settings)
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe (1L to 15L).toVector
      outcome.elapsed should be > 1.second
    }

    "a long recovery whose tail never appears fails tau after the stall, not tau after the start" in {
      val rows     = live(1 to 600) ++ live(601 to 603, visibleAfter = NeverVisible)
      val table    = new FakeTable(rows, Timing(indexDelay = 5.millis))
      val settings = Settings(603, window = None, tau = Some(1.second))
      val outcome  = run(table, settings)
      outcome.result shouldBe a[Failed]
      outcome.delivered shouldBe (1L to 600L).toVector
      val lastProgress = outcome.events.collect { case r: IndexRead if r.returned.nonEmpty => r.at }.max
      (outcome.endedAt - lastProgress).nanos should be >= 950.millis
      outcome.elapsed should be >= 2.seconds
    }

    "the time of slow strong reads counts: a lag fails once they exceed tau" in {
      val table =
        new FakeTable(live(1 to 9) ++ live(10 to 10, visibleAfter = NeverVisible), Timing(strongDelay = 400.millis))
      val outcome = run(table, Settings(10, tau = Some(500.millis)))
      outcome.result shouldBe a[Failed]
      outcome.failure.getMessage should include("recovery-event-timeout")
      outcome.elapsed should be >= 500.millis
    }

    "tau does not apply to the decision to end: a call whose strong reads all answer absent succeeds after tau" in {
      val table = new FakeTable(live(1 to 10), Timing(strongDelay = 600.millis))
      val outcome =
        run(table, Settings(11, window = None, batch = 10, tau = Some(200.millis)))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe (1L to 10L).toVector
      outcome.elapsed should be >= 600.millis
    }

    "a tau of zero, a negative tau, and no tau are 30 seconds, not an instant give-up (L6)" - {
      Seq("0" -> Some(Duration.Zero), "-1s" -> Some(-1.second), "none" -> Option.empty[FiniteDuration]).foreach {
        case (name, tau) =>
          s"tau $name: a lag of 30 index reads succeeds" in {
            val table   = new FakeTable(live(1 to 9) ++ live(10 to 10, visibleAfter = 30))
            val outcome = run(table, Settings(10, tau = tau))
            outcome.result shouldBe Succeeded
            outcome.delivered shouldBe (1L to 10L).toVector
          }

          s"tau $name: a lag that never ends is still waiting after 3 seconds" in {
            val table = new FakeTable(live(1 to 9) ++ live(10 to 10, visibleAfter = NeverVisible))
            val outcome =
              replay(table, new FakeDriver(system, table), Settings(10, tau = tau), 3.seconds)
            outcome.result shouldBe StillRunning
          }
      }
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // the strong reads (rules 1, 2, 5, 6)
  // ---------------------------------------------------------------------------------------------------------------

  "the strong reads" - {

    "deliver only the first three of five visible rows when the DAO is drained to completion" in {
      val table   = new FakeTable(live(1 to 5))
      val outcome = runDao(table, Settings(6, window = None, batch = 10, replayMax = 3))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe Vector(1L, 2L, 3L)
      table.strongReads shouldBe empty
    }

    "succeed when only a row beyond the replay limit cannot be deserialized" in {
      val table   = new FakeTable(Seq(Row(1L), Row(2L, badPayload = true), Row(3L)))
      val outcome = run(table, Settings(3, window = None, batch = 3, replayMax = 1))
      withClue(s"delivered ${outcome.delivered}: ") { outcome.result shouldBe Succeeded }
      outcome.delivered shouldBe Vector(1L)
    }

    "fail when the row that cannot be deserialized is within the replay limit" in {
      val table   = new FakeTable(Seq(Row(1L), Row(2L, badPayload = true), Row(3L)))
      val outcome = run(table, Settings(3, window = None, batch = 3, replayMax = 2))
      outcome.result shouldBe a[Failed]
      outcome.failure.getMessage should include("cannot deserialize 2")
    }

    "skip the tail scan when the index has delivered replayMax live rows" in {
      val table   = new FakeTable(live(1 to 3))
      val outcome = runDao(table, Settings(110, window = None, batch = 20, replayMax = 3))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe Vector(1L, 2L, 3L)
      table.strongReads shouldBe empty
    }

    "skip the tail scan when the last window delivers the remaining two of five events" in {
      val table   = new FakeTable(live(1 to 5))
      val outcome = runDao(table, Settings(110, window = Some(3), batch = 3, replayMax = 5))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe (1L to 5L).toVector
      table.strongReads shouldBe empty
    }

    "count only live rows towards replayMax while waiting for a lagging row" in {
      val table   = new FakeTable(soft(1 to 3) ++ live(4 to 5) ++ live(6 to 6, visibleAfter = 3))
      val outcome = runDao(table, Settings(6, window = None, batch = 10, replayMax = 3))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe Vector(4L, 5L, 6L)
    }

    "deliver the rows of the current batch before failing on recovery-event-timeout" in {
      val table =
        new FakeTable(live(1 to 5) ++ live(6 to 6, visibleAfter = NeverVisible), Timing(strongDelay = 600.millis))
      val outcome = run(table, Settings(6, window = None, batch = 10, tau = Some(500.millis)))
      outcome.result shouldBe a[Failed]
      outcome.failure.getMessage should include("recovery-event-timeout")
      outcome.delivered shouldBe (1L to 5L).toVector
    }

    "go from the end of the call downwards, 16 numbers at a time, and stop at the first live number (rule 2)" in {
      // direct call over [1, 110]; 1-10 visible, 50 lags, every other number holds nothing
      val table   = new FakeTable(live(1 to 10) ++ live(50 to 50, visibleAfter = 3), Timing(strongDelay = 20.millis))
      val outcome = run(table, Settings(110, window = None, batch = 20))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe ((1L to 10L) :+ 50L).toVector
      // 95-110, 79-94, 63-78, and 47-62, which holds 50
      outcome.firstReads.toSet shouldBe numbers(47 to 110)
      table.maxStrongReadsInFlight should be <= 16
      table.maxStrongReadsInFlight should be > 1
      readsFollowTheRules(outcome)
    }

    "read every number when all of them are absent" in {
      val table   = new FakeTable(live(1 to 10))
      val outcome = run(table, Settings(110, window = None, batch = 20))
      outcome.result shouldBe Succeeded
      outcome.firstReads.toSet shouldBe numbers(11 to 110)
      outcome.firstReads.size shouldBe 100
    }

    "do not build the whole range first: the end of the call can be billions of numbers away (L7)" in {
      val far     = 5000000000L
      val table   = new FakeTable(live(1 to 3) ++ Seq(Row(far, visibleAfter = 3)))
      val outcome = run(table, Settings(far, window = None))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe Vector(1L, 2L, 3L, far)
      outcome.firstReads.toSet shouldBe (far - 15 to far).toSet
    }

    "do not happen for numbers before the last row that was returned (rule 1)" in {
      val table   = new FakeTable(live(1 to 3) ++ live(7 to 8) ++ live(9 to 9, visibleAfter = 4))
      val outcome = run(table, Settings(9, window = None, batch = 10))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe Vector(1L, 2L, 3L, 7L, 8L, 9L)
      outcome.firstReads shouldBe Vector(9L)
    }

    "include the deleted rows in the index read of the replay (a deleted row moves the position)" in {
      val table = new FakeTable(soft(1 to 4) ++ live(5 to 10))
      run(table, Settings(10)).result shouldBe Succeeded
      table.events.collect { case r: IndexRead => r.deleted }.distinct shouldBe Vector(None)
    }

    "read the largest known live number again at each wait, once per wait (rule 5, review 5 L10)" - {
      // direct call: the index shows 1-9 at once and 10 after `hidden` index reads, so the call waits `hidden` times
      def waits(hidden: Int): (Outcome, Int) = {
        val table   = new FakeTable(live(1 to 9) ++ live(10 to 10, visibleAfter = hidden))
        val outcome = run(table, Settings(10, window = None, batch = 20))
        val again = outcome.calls.flatMap(_.rereads).count { case (read, previous) =>
          read.seq == 10L && previous == Answer.Present
        }
        (outcome, again)
      }

      "the number of re-reads follows the number of waits" in {
        Seq(4, 12).foreach { hidden =>
          withClue(s"$hidden waits: ") {
            val (outcome, again) = waits(hidden)
            outcome.result shouldBe Succeeded
            outcome.delivered shouldBe (1L to 10L).toVector
            // the first wait follows the first read of 10 itself; every later wait reads it again
            again should be >= (hidden - 1)
            again should be <= hidden
            outcome.firstReads shouldBe Vector(10L)
            readsFollowTheRules(outcome)
          }
        }
      }
    }

    "read again when an earlier delete removed the number that the wait relied on (review 4, L4)" in {
      // 10 lags; after the 6th index read an earlier incarnation's delete removes it from the table
      val table = new FakeTable(
        live(1 to 9) ++ live(10 to 10, visibleAfter = NeverVisible),
        afterIndexRead = (seen, t) => if (seen == 6) t.remove(10L)
      )
      val outcome = run(table, Settings(10, window = None, batch = 20, tau = Some(30.seconds)))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe (1L to 9L).toVector
      outcome.elapsed should be < 4.seconds
      table.strongReads.last.answer shouldBe Answer.Missing
      readsFollowTheRules(outcome)
    }

    "end the same way when the number that the wait relied on becomes a deleted row during the call" in {
      val table = new FakeTable(
        live(1 to 9) ++ live(10 to 10, visibleAfter = NeverVisible),
        afterIndexRead = (seen, t) => if (seen == 6) t.softDelete(10L)
      )
      val outcome = run(table, Settings(10, window = None, batch = 20, tau = Some(30.seconds)))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe (1L to 9L).toVector
      outcome.elapsed should be < 4.seconds
      readsFollowTheRules(outcome)
    }

    "drain remaining remembered live numbers without waiting when all of them vanish before timeout (stage 5a)" in {
      // 9 and 10 both lag so scanChunks remembers both in `live = Set(9, 10)`.
      // Before the next scan (which runs after tau has elapsed), an earlier delete removes both 9 and 10.
      // Re-reading 10 finds Absent; the loop must drop 10 and re-read 9 without waiting (ScanRereadIndex)
      // instead of waiting on 9 and failing with recovery-event-timeout for a vanished row.
      val table = new FakeTable(
        live(1 to 8) ++ live(9 to 10, visibleAfter = NeverVisible),
        afterIndexRead = (seen, t) =>
          if (seen == 1) {
            t.remove(9L)
            t.remove(10L)
          }
      )
      val outcome = run(table, Settings(10, window = None, batch = 20, tau = Some(250.millis), refresh = 350.millis))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe (1L to 8L).toVector
      readsFollowTheRules(outcome)
    }

    // review 5, L10: a re-read of the largest live number that cannot be answered keeps the wait (S21b)
    "keep waiting when the re-read of the largest live number is unknown once (S21b)" in {
      val table = new FakeTable(
        live(1 to 9) ++ live(10 to 10, visibleAfter = 6),
        // the first read of 10 answers live, the first re-read of it cannot be answered
        scripted = (seq, earlier) => if (seq == 10L && earlier == 1) Some(Answer.Unknown) else None
      )
      val outcome = run(table, Settings(10, window = None, batch = 20))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe (1L to 10L).toVector
      table.strongReads.map(_.answer) should contain(Answer.Unknown)
    }

    "count such an unknown re-read toward 4 x replay-batch-size when it never answers again (S21b, rule 6 (b))" in {
      val table = new FakeTable(
        live(1 to 9) ++ live(10 to 10, visibleAfter = NeverVisible),
        scripted = (seq, earlier) => if (seq == 10L && earlier >= 1) Some(Answer.Unknown) else None
      )
      val outcome = run(table, Settings(10, window = None, batch = 3))
      outcome.result shouldBe a[Failed]
      outcome.failure.getMessage should include("replay-batch-size")
      val control =
        new FakeTable(live(1 to 9) ++ live(10 to 10, visibleAfter = NeverVisible), unknown = Map(10L -> Int.MaxValue))
      val controlOutcome = run(control, Settings(10, window = None, batch = 3))
      controlOutcome.result shouldBe a[Failed]
      controlOutcome.failure.getMessage should include("replay-batch-size")
      control.strongReads.forall(_.answer == Answer.Unknown) shouldBe true
      table.strongReads.head.answer shouldBe Answer.Present
      table.strongReads.tail.forall(_.answer == Answer.Unknown) shouldBe true
      table.strongReads.size shouldBe control.strongReads.size
      table.strongReads.size should be >= 13
      table.strongReads.size should be <= 15
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // properties (the invariants of the Quint model windowedReplay.qnt, with three-valued strong reads)
  // ---------------------------------------------------------------------------------------------------------------

  private def generate(seed: Long): Case = {
    val rnd      = new Random(new java.util.SplittableRandom(seed).nextLong())
    val n        = rnd.nextInt(41)
    var seenLive = false
    val rows = (1 to n).toVector.flatMap { i =>
      val state: Option[RowState] = rnd.nextInt(100) match {
        case x if x < 55              => seenLive = true; Some(Live)
        case x if x < 80 && !seenLive => Some(SoftDeleted)
        case x if x < 80              => seenLive = true; Some(Live)
        case _                        => None
      }
      state.map { st =>
        val visibleAfter = rnd.nextInt(100) match {
          case x if x < 72 => 0
          case x if x < 94 => 1 + rnd.nextInt(5)
          case _           => NeverVisible
        }
        Row(i.toLong, st, visibleAfter)
      }
    }
    val window = if (rnd.nextInt(4) == 0) None else Some(1 + rnd.nextInt(8))
    val settings = Settings(
      highest = n.toLong,
      from = 1L + rnd.nextInt(math.max(n, 1)),
      toRequested = if (rnd.nextInt(10) < 3) Long.MaxValue else 1L + rnd.nextInt(n + 2),
      replayMax = if (rnd.nextInt(10) < 7) Long.MaxValue else 1L + rnd.nextInt(n + 1),
      window = window,
      batch = 1 + rnd.nextInt(8),
      tau = Some(500.millis),
      refresh = 1.milli
    )
    val faults = (1 to n).flatMap { i =>
      rnd.nextInt(100) match {
        case x if x < 8 => Some(i.toLong -> (1 + rnd.nextInt(3)))
        case x if x < 9 => Some(i.toLong -> Int.MaxValue)
        case _          => None
      }
    }
    val (broken, unknown) = faults.partition(_ => rnd.nextBoolean())
    Case(seed, rows, settings, unknown.toMap, broken.toMap)
  }

  "properties over random tables, lags, and unknown strong reads (R1, R2, R3, R5, R8, R8any, failOnlyOnLag)" in {
    val counts = mutable.Map(
      "a recovery that never finishes on main"      -> 0,
      "success after waiting for a lag"             -> 0,
      "failure at a bound"                          -> 0,
      "success that skipped a deleted row"          -> 0,
      "a short read ended because nothing was live" -> 0
    )
    def count(name: String): Unit = counts(name) = counts(name) + 1

    (1 to 400).foreach { i =>
      val c       = generate(0x4a110000L + i)
      val table   = new FakeTable(c.rows, unknown = c.unknown, broken = c.broken)
      val outcome = run(table, c.settings)
      withClue(s"$c => ${outcome.result} delivered=${outcome.delivered}: ") {
        // termination
        outcome.result should not be StillRunning
        val cap = 4 * c.settings.batch
        // R1: delivered in strictly increasing order
        outcome.delivered shouldBe outcome.delivered.distinct.sorted
        // R2: at most replayMax
        outcome.delivered.size.toLong should be <= c.settings.replayMax
        // R3: only live numbers of the requested range
        outcome.delivered.foreach { seq =>
          c.rows.find(_.seq == seq).map(_.state) shouldBe Some(Live)
          seq should (be >= c.settings.from and be <= c.settings.to)
        }
        val last = outcome.delivered.lastOption.getOrElse(c.settings.from - 1)
        val missesTail = outcome.delivered.size < c.settings.replayMax && c.rows.exists(r =>
          r.state == Live && r.seq > last && r.seq <= c.settings.to && r.seq >= c.settings.from
        )
        if (outcome.result == Succeeded) {
          // R8: when the end of the recovery is a live event
          if (c.rows.exists(r => r.seq == c.settings.to && r.state == Live)) missesTail shouldBe false
          // R8any: also when the end points at a deleted or never written number
          missesTail shouldBe false
        }
        // R5: the re-reads of unknown numbers never pass the cap by more than one round of 16
        outcome.calls.foreach(call => call.unknownRereads should be <= cap + 16)
        outcome.calls.flatMap(_.readDisciplineViolations) shouldBe empty
        outcome.result match {
          case Failed(_) =>
            val call = outcome.calls.last
            // failOnlyOnLag: a live row of the call is still hidden by the index, or its last strong reads were unknown
            val lastQueryFrom = call.events.collect { case r: IndexRead => r.from }.last
            val hidden = c.rows.exists(r =>
              r.state == Live && r.visibleAfter >= table.indexQueries && r.seq >= lastQueryFrom &&
              r.seq <= call.windowEnd
            )
            val lastSegment = call.events.reverse.takeWhile(!_.isInstanceOf[IndexRead])
            val unknownLast = lastSegment.exists {
              case s: StrongRead => s.answer == Answer.Unknown || s.answer == Answer.Broken
              case _             => false
            }
            (hidden || unknownLast) shouldBe true
            // R5: a call fails only at a bound
            val lastProgress = call.events
              .collect { case r: IndexRead if r.returned.nonEmpty => r.at }
              .lastOption.getOrElse(call.startedAt)
            val stalled = (outcome.endedAt - lastProgress).nanos
            (call.unknownRereads >= cap || stalled >= 450.millis) shouldBe true
          case _ => ()
        }
      }
      if (c.hangsOnMain) count("a recovery that never finishes on main")
      val strong = outcome.events.collect { case s: StrongRead => s }
      outcome.result match {
        case Succeeded =>
          if (strong.exists(_.answer != Answer.Missing)) count("success after waiting for a lag")
          if (
            c.rows.exists(r =>
              r.state == SoftDeleted && r.seq >= c.settings.from && r.seq < outcome.delivered.lastOption.getOrElse(0L)
            )
          ) count("success that skipped a deleted row")
          val ended = outcome.calls.exists { call =>
            val answers = call.events.collect { case s: StrongRead => s.answer }
            answers.nonEmpty && answers.forall(_ == Answer.Missing)
          }
          if (ended) count("a short read ended because nothing was live")
        case Failed(_)    => count("failure at a bound")
        case StillRunning => ()
      }
    }
    counts.foreach { case (name, n) => info(s"$name: $n of 400") }
    counts.foreach { case (name, n) => withClue(s"$name never happened: ")(n should be > 0) }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // the strong read of one number (rules 3 and 4), on the real JournalRowStore
  // ---------------------------------------------------------------------------------------------------------------

  private val other = PersistenceId("replay-loop-other")
  private val pid   = PersistenceId(Pid)

  /** The new key of a number is `new-<seq>`, the key of 1.3.0 is `old-<seq>`. */
  private final class MovedPartitionKeys extends PartitionKeyResolver with PartitionKeyResolver.LegacyKeys {
    override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
      PartitionKey(s"new-${sequenceNumber.value}")
    override def resolveLegacy(persistenceId: PersistenceId): Option[PartitionKey] = Some(PartitionKey("old"))
  }

  private object NumberSortKeys extends SortKeyResolver {
    override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): SortKey =
      SortKey("%019d".format(sequenceNumber.value))
  }

  private val keyColumns = Map(schema.table -> Vector(schema.partitionKey, schema.sortKey))

  private def storeOn(
      adapter: LaggingIndexAdapter,
      readBackoff: BackoffConfig = disabledBackoff,
      consistentRead: Boolean = false
  ): JournalRowStore = new JournalRowStore(
    schema = schema,
    partitionKeyResolver = new MovedPartitionKeys,
    sortKeyResolver = NumberSortKeys,
    adapter = adapter,
    queryBatchSize = 100,
    consistentRead = consistentRead,
    batchWriteLimit = 25,
    readBackoffConfig = readBackoff,
    writeBackoffConfig = disabledBackoff,
    headConfig = None
  )

  private def keyAttributes(partition: String, seq: Long): AttributeMap =
    AttributeMap.of(
      schema.partitionKey -> DdbValue.Str(partition),
      schema.sortKey      -> DdbValue.Str("%019d".format(seq))
    )

  /** The item of one event, without `write-token`, as releases before 1.5.0 wrote it. */
  private def item(partition: String, event: JournalRow): AttributeMap = {
    val key = schema.tableSpec.keyOf(keyAttributes(partition, event.sequenceNumber.value)).toOption.get
    new com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.JournalRowCodec(schema).encode(event, key)
  }

  private def event(id: PersistenceId, seq: Long, deleted: Boolean = false): JournalRow =
    row(id, seq, s"e$seq", deleted = deleted)

  "the strong read of one number (rules 3 and 4)" - {

    def answer(items: (String, JournalRow)*): Answer = {
      val adapter = new LaggingIndexAdapter(keyColumns)
      items.foreach { case (partition, e) => adapter.put(schema.table, item(partition, e)) }
      storeAnswer(storeOn(adapter), pid, 1L)
    }

    "is live for the row of this persistence id and number that is not deleted, with no write-token" in {
      answer("new-1" -> event(pid, 1)) shouldBe Answer.Present
    }

    "is live for a row that only the key of 1.3.0 holds" in {
      answer("old" -> event(pid, 1)) shouldBe Answer.Present
    }

    "is live when the current key holds the row of another persistence id and the key of 1.3.0 holds this one" in {
      answer("new-1" -> event(other, 1), "old" -> event(pid, 1)) shouldBe Answer.Present
    }

    "is absent when neither key holds a row" in {
      answer() shouldBe Answer.Missing
    }

    "is absent for a deleted row" in {
      answer("new-1" -> event(pid, 1, deleted = true)) shouldBe Answer.Missing
      answer("old" -> event(pid, 1, deleted = true)) shouldBe Answer.Missing
    }

    "is absent for the row of another persistence id under either key (N3)" in {
      answer("new-1" -> event(other, 1)) shouldBe Answer.Missing
      answer("old" -> event(other, 1)) shouldBe Answer.Missing
      answer("new-1" -> event(other, 1), "old" -> event(other, 1)) shouldBe Answer.Missing
    }

    "is absent for a row of another number under the key" in {
      val adapter = new LaggingIndexAdapter(keyColumns)
      adapter.put(schema.table, item("new-1", event(pid, 1)).updated(schema.sequenceNr, DdbValue.Num(BigDecimal(2))))
      storeAnswer(storeOn(adapter), pid, 1L) shouldBe Answer.Missing
    }

    "compares the raw attributes: a row of another id that cannot be decoded is absent (L4)" in {
      val undecodable = item("old", event(other, 1))
        .removed(schema.message)
        .removed(schema.ordering)
      val adapter = new LaggingIndexAdapter(keyColumns)
      adapter.put(schema.table, undecodable)
      storeAnswer(storeOn(adapter), pid, 1L) shouldBe Answer.Missing
    }

    "compares the raw attributes: a row of this id that cannot be decoded is live" in {
      val undecodable = item("new-1", event(pid, 1)).removed(schema.message).removed(schema.ordering)
      val adapter     = new LaggingIndexAdapter(keyColumns)
      adapter.put(schema.table, undecodable)
      storeAnswer(storeOn(adapter), pid, 1L) shouldBe Answer.Present
    }

    "is unknown when one of the three attributes cannot be read" - {
      Seq(
        "no persistence-id"  -> ((i: AttributeMap) => i.removed(schema.persistenceId)),
        "no sequence-nr"     -> ((i: AttributeMap) => i.removed(schema.sequenceNr)),
        "no deleted"         -> ((i: AttributeMap) => i.removed(schema.deleted)),
        "deleted not a bool" -> ((i: AttributeMap) => i.updated(schema.deleted, DdbValue.Str("false")))
      ).foreach { case (name, damage) =>
        name in {
          val adapter = new LaggingIndexAdapter(keyColumns)
          adapter.put(schema.table, damage(item("new-1", event(pid, 1))))
          storeAnswer(storeOn(adapter), pid, 1L) shouldBe Answer.Unknown
        }
      }
    }

    "is unknown, not a failure, when a read fails and no read-backoff is set (N1)" in {
      val adapter = new LaggingIndexAdapter(keyColumns)
      adapter.failReads(keyAttributes("new-1", 1), times = 1)
      storeAnswer(storeOn(adapter), pid, 1L) shouldBe Answer.Unknown
    }

    "is never absent while a read of one of the keys fails, and live when the other key holds the row" in {
      val failing = new LaggingIndexAdapter(keyColumns)
      failing.put(schema.table, item("old", event(pid, 1)))
      failing.failReads(keyAttributes("new-1", 1), times = 1)
      storeAnswer(storeOn(failing), pid, 1L) shouldBe Answer.Present

      val missing = new LaggingIndexAdapter(keyColumns)
      missing.failReads(keyAttributes("old", 1), times = 1)
      storeAnswer(storeOn(missing), pid, 1L) shouldBe Answer.Unknown
    }

    "retries a failed read under the read-backoff" in {
      val adapter = new LaggingIndexAdapter(keyColumns)
      adapter.put(schema.table, item("new-1", event(pid, 1)))
      adapter.failReads(keyAttributes("new-1", 1), times = 1)
      val backoff = disabledBackoff.copy(enabled = true, minBackoff = 1.milli, maxBackoff = 2.millis)
      storeAnswer(storeOn(adapter, readBackoff = backoff), pid, 1L) shouldBe Answer.Present
    }

    "reads with consistentRead = true even when the plugin reads the index without it" in {
      val adapter = new LaggingIndexAdapter(keyColumns)
      adapter.put(schema.table, item("new-1", event(pid, 1)))
      storeAnswer(storeOn(adapter, consistentRead = false), pid, 1L)
      adapter.reads should not be empty
      adapter.reads.map(_.consistentRead).distinct shouldBe Vector(true)
      adapter.reads.map(_.key.values).toSet should be(
        Set(keyAttributes("new-1", 1), keyAttributes("old", 1))
      )
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // the whole path: the loop on the real JournalRowStore, with a lagging index
  // ---------------------------------------------------------------------------------------------------------------

  "the loop on the real JournalRowStore" - {

    def recover(adapter: LaggingIndexAdapter, settings: Settings): Outcome =
      replayOn(
        new StoreBackedDriver(system, storeOn(adapter)),
        new TextSerializer(_ => ()),
        () => adapter.events,
        settings,
        bound
      )

    "waits for a lagging row that only the key of 1.3.0 holds, and delivers it" in {
      val adapter = new LaggingIndexAdapter(keyColumns)
      (1L to 9L).foreach(i => adapter.put(schema.table, item(s"new-$i", event(pid, i))))
      adapter.put(schema.table, item("old", event(pid, 10)), visibleAfter = 6)
      val outcome = recover(adapter, Settings(10))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe (1L to 10L).toVector
      adapter.reads.map(_.key.values) should contain(keyAttributes("old", 10))
    }

    "ends at a hole whose current key holds the row of another persistence id (S17)" in {
      val adapter = new LaggingIndexAdapter(keyColumns)
      (1L to 8L).foreach(i => adapter.put(schema.table, item(s"new-$i", event(pid, i))))
      adapter.put(schema.table, item("new-9", event(other, 9)))
      adapter.put(schema.table, item("new-10", event(pid, 10)))
      val outcome = recover(adapter, Settings(10, toRequested = 9, window = None))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe (1L to 8L).toVector
    }

    "ends after a deleted prefix of rows without a write-token" in {
      val adapter = new LaggingIndexAdapter(keyColumns)
      (1L to 4L).foreach(i => adapter.put(schema.table, item("old", event(pid, i, deleted = true))))
      val outcome = recover(adapter, Settings(4, window = Some(3)))
      outcome.result shouldBe Succeeded
      outcome.delivered shouldBe empty
    }

    "sends only GetItem with consistentRead = true for the strong reads" in {
      val adapter = new LaggingIndexAdapter(keyColumns)
      adapter.put(schema.table, item("new-1", event(pid, 1)))
      recover(adapter, Settings(3, window = None)).result shouldBe Succeeded
      val gets: Vector[Operation.Get] = adapter.reads
      gets should not be empty
      gets.map(_.consistentRead).distinct shouldBe Vector(true)
    }
  }
}
