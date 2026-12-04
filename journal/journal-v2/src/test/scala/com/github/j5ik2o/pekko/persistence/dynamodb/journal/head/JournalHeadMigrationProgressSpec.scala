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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.head

import ch.qos.logback.classic.{ Level, Logger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.{ JournalColumnsDefConfig, JournalHeadConfig }
import com.typesafe.config.ConfigFactory
import org.slf4j.LoggerFactory
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model._
import scala.jdk.CollectionConverters._
import scala.util.Try
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }

class JournalHeadMigrationProgressSpec extends AnyWordSpec with Matchers {
  import JournalHeadMigration._

  "Migration progress" should {
    "render dry-run findings for raised and snapshot-only persistence ids" in {
      val findings = MigrationFindings.fromPlan(
        MigrationPlan(
          Vector(
            MigrationPlan.Entry(
              PersistenceId("order-17"),
              MigrationSource.Journal(SequenceNumber(4)),
              SequenceNumber(4),
              Some(SequenceNumber(2))
            ),
            MigrationPlan.Entry(
              PersistenceId("order-42"),
              MigrationSource.Both(SequenceNumber(5), SequenceNumber(3)),
              SequenceNumber(5),
              Some(SequenceNumber(3))
            ),
            MigrationPlan.Entry(
              PersistenceId("order-93"),
              MigrationSource.Snapshot(SequenceNumber(7)),
              SequenceNumber(7),
              None
            )
          ),
          snapshotTableScanned = true
        )
      )

      renderFindings(findings) shouldBe Seq(
        "[dry-run] raised means the observed journal or snapshot sequence is ahead of the head, which can indicate " +
        "writes from nodes with head mode disabled but does not prove that cause",
        "[dry-run] A serialization rejection alone creates no journal row and does not cause a raised item",
        "[dry-run] A later head-enabled write can advance the head past earlier sequence gaps, so a later dry-run " +
        "may no longer reveal earlier mixed writes",
        "[dry-run] snapshot-only migration sources: 1 persistence id (compare with hard-delete history; this is " +
        "not an anomaly by itself):\n  - order-93"
      )
    }

    "always explain the limits of later dry-run findings when nothing was raised" in {
      renderFindings(MigrationFindings(Seq.empty, Seq.empty)) shouldBe Seq(
        "[dry-run] A later head-enabled write can advance the head past earlier sequence gaps, so a later dry-run " +
        "may no longer reveal earlier mixed writes"
      )
    }

    "render source observations without implying a migration total or success" in {
      renderProgress(ScanPage(Journal, 2L, 1L, 1L, false), execute = false) shouldBe
      "[dry-run] JournalHead migration progress phase=scan source=journal pages=2 rows-observed=1 ids-observed=1 source-exhausted=false"
      renderProgress(ScanPage(Snapshot, 1L, 2L, 2L, true), execute = true) shouldBe
      "JournalHead migration progress phase=scan source=snapshot pages=1 rows-observed=2 ids-observed=2 source-exhausted=true"
      renderProgress(SourceStarted(Journal), execute = true) should endWith("source=journal started")
      renderProgress(SourceStarted(Snapshot), execute = true) should endWith("source=snapshot started")
      renderProgress(SnapshotSkipped, execute = false) should endWith("source=snapshot skipped")
      renderProgress(SnapshotUnavailable, execute = false) should endWith("source=snapshot unavailable")
      renderProgress(PhaseStarted("read-heads"), execute = true) should endWith("phase=read-heads started")
    }

    "enable only flag-selected stderr output and preserve stdout" in {
      def capture(args: Array[String]): (String, String) = {
        val out = new java.io.ByteArrayOutputStream()
        val err = new java.io.ByteArrayOutputStream()
        Console.withOut(out) {
          Console.withErr(err) {
            notifyProgress(progressSink(args, execute = false), SourceStarted(Journal))
          }
        }
        (out.toString("UTF-8"), err.toString("UTF-8"))
      }
      capture(Array.empty) shouldBe (("", ""))
      val observed = capture(Array("--progress"))
      observed._1 shouldBe ""
      observed._2 shouldBe (renderProgress(SourceStarted(Journal), execute = false) + System.lineSeparator())
    }

    "isolate only NonFatal notification failures" in {
      noException should be thrownBy notifyProgress(_ => throw new IllegalStateException("sink"), SnapshotSkipped)
      val fatal = new LinkageError("fatal sink")
      intercept[LinkageError](notifyProgress(_ => throw fatal, SnapshotSkipped)) shouldBe fatal
    }

    "warn after head processing and preserve failures outside the progress callback" in {
      val columns =
        JournalColumnsDefConfig(ConfigFactory.empty, "pk", "sk", "id", "seq", "deleted", "message", "ordering", "tags")
      val config = JournalHeadConfig.fromConfig(ConfigFactory.empty)
      val logger =
        LoggerFactory.getLogger("com.github.j5ik2o.pekko.persistence.dynamodb.migration.progress").asInstanceOf[Logger]
      for {
        execute <- Seq(false, true)
        failure <- Seq("none", "get", "selection", "plan")
        broken <- Seq(false, true)
      } {
        var calls    = Vector.empty[String]
        var progress = Vector.empty[Progress]
        val primary  = new IllegalArgumentException("private fixture failure")
        val client = new DynamoDbClient {
          override def serviceName(): String = "DynamoDb"
          override def close(): Unit         = ()
          override def scan(request: ScanRequest): ScanResponse = {
            calls :+= "scan"
            val item = Map(
              "id"  -> AttributeValue.builder().s("fixture").build(),
              "seq" -> AttributeValue.builder().n("2").build()
            )
            ScanResponse.builder().items(item.asJava).build()
          }
          override def getItem(request: GetItemRequest): GetItemResponse = {
            calls :+= "get"
            if (failure == "get") throw primary
            GetItemResponse.builder().build()
          }
          override def putItem(request: PutItemRequest): PutItemResponse = {
            calls :+= "put"
            PutItemResponse.builder().build()
          }
        }
        val appender = new ListAppender[ILoggingEvent]
        appender.start()
        logger.addAppender(appender)
        val result =
          try
            Try(
              runObserved(
                client,
                "fixture",
                columns,
                config,
                execute,
                None,
                event => {
                  progress :+= event
                  if (broken) throw new IllegalStateException("private observer detail")
                },
                Some(Set(PersistenceId("fixture"))),
                (_, _) => if (failure == "selection") throw primary,
                _ => {
                  if (failure == "plan") throw primary
                }
              )
            )
          finally {
            logger.detachAppender(appender)
            appender.stop()
          }
        val expected =
          if (failure == "selection") Vector("scan")
          else if (failure != "none" || !execute) Vector("scan", "get")
          else Vector("scan", "get", "put")
        calls shouldBe expected
        if (failure == "none") result.get shouldBe Result(1, 1, 0, 0, Seq.empty, snapshotTableScanned = false)
        else (result.failed.get eq primary) shouldBe true
        val scanned   = Vector(SourceStarted(Journal), ScanPage(Journal, 1L, 1L, 1L, true), SnapshotSkipped)
        val afterScan = if (failure == "selection") Vector.empty else Vector(PhaseStarted("read-heads"))
        val planned   = if (failure == "plan" || failure == "none") Vector(PhaseStarted("plan")) else Vector.empty
        val wrote     = if (failure == "none" && execute) Vector(PhaseStarted("execute")) else Vector.empty
        progress shouldBe (scanned ++ afterScan ++ planned ++ wrote)
        val messages = appender.list.asScala.toVector.map(event =>
          (
            event.getLevel,
            event.getFormattedMessage,
            Option(event.getArgumentArray).exists(_.nonEmpty),
            event.getThrowableProxy != null
          )
        )
        val mode = if (execute) "execute" else "dry_run"
        messages shouldBe (if (broken)
                             Vector(
                               (
                                 Level.WARN,
                                 s"event=progress_callback_failed operation=journal_head_migration mode=$mode",
                                 false,
                                 false
                               )
                             )
                           else Vector.empty)
      }
    }

  }
}
