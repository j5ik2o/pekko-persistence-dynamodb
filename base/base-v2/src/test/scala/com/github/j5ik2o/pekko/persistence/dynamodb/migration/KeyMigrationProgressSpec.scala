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
package com.github.j5ik2o.pekko.persistence.dynamodb.migration

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model._

import java.lang.reflect.{ InvocationHandler, Method, Proxy }
import java.util.UUID
import java.util.concurrent.{ ConcurrentLinkedQueue, CyclicBarrier, TimeUnit }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Try

final class KeyMigrationProgressSpec extends AnyWordSpec with Matchers {
  private type Row = Map[String, AttributeValue]
  private val table = MigrationTable(
    "fixture-keys",
    "pkey",
    "skey",
    "persistence-id",
    "sequence-nr",
    Seq("deleted", "tags", "ordering"),
    DuplicateRule.DeletedFlag("deleted")
  )
  private val identityColumns = Vector("pkey", "skey", "persistence-id", "sequence-nr")
  private val k1              = StoredKey("p1", "s1")
  private val k2              = StoredKey("p2", "s2")
  private val k3              = StoredKey("p3", "s3")
  private val candidates =
    Vector(Candidate("A", 1L, k1, k3, KeyForm.Release130), Candidate("B", 1L, k2, k1, KeyForm.Release130))
  private val plan = new KeyPlan {
    private val targets = Map("A" -> k3, "B" -> k1)
    override def placement(persistenceId: String, sequenceNr: Long, stored: StoredKey): Placement = {
      val target = targets(persistenceId)
      if (stored == target) Placement.InPlace else Placement.Move(target, KeyForm.Release130)
    }
    override def sharedKeyGroup(persistenceId: String): Option[String] = None
  }
  private def string(value: String): AttributeValue = AttributeValue.builder().s(value).build()
  private def keyAttributes(key: StoredKey): Row =
    Map("pkey" -> string(key.partitionKey), "skey" -> string(key.sortKey))
  private def keyOf(attributes: Row): StoredKey = StoredKey(attributes("pkey").s(), attributes("skey").s())
  private def row(id: String, key: StoredKey): Row = keyAttributes(key) ++ Map(
    "persistence-id" -> string(id),
    "sequence-nr"    -> AttributeValue.builder().n("1").build(),
    "message"        -> AttributeValue.builder().b(SdkBytes.fromUtf8String(s"$id-1")).build(),
    "deleted"        -> AttributeValue.builder().bool(id == "B").build()
  )
  private val initialRows = Map(k1 -> row("A", k1), k2 -> row("B", k2))
  private val afterFirst  = Map(k3 -> row("A", k3), k2 -> row("B", k2))
  private val afterBoth   = Map(k3 -> row("A", k3), k1 -> row("B", k1))
  private val capacity    = ConsumedCapacity.builder().tableName(table.tableName).capacityUnits(1.0).build()

  private val exists = """attribute_exists\((#[^)]+)\)""".r
  private val absent = """attribute_not_exists\((#[^)]+)\)""".r
  private val equal  = """(#[^ ]+) = (:[^ ]+)""".r

  private final class Fixture(failSecondScan: Boolean = false, waitForRound: Boolean = false)
      extends InvocationHandler {
    var rows                                   = initialRows
    var requests: Vector[DynamoDbRequest]      = Vector.empty
    var progress: Vector[(Int, String)]        = Vector.empty
    var committed: Vector[Map[StoredKey, Row]] = Vector.empty
    val scanFailure: SdkClientException        = SdkClientException.create("fixture-scan")
    val client: DynamoDbClient = Proxy
      .newProxyInstance(classOf[DynamoDbClient].getClassLoader, Array(classOf[DynamoDbClient]), this).asInstanceOf[
        DynamoDbClient
      ]

    def record(message: String): Unit = synchronized { progress :+= requests.size -> message }
    def recordAndThrow(message: String): Unit = {
      record(message)
      throw new IllegalStateException("fixture-sink")
    }

    private def project(item: Row, expression: String, names: java.util.Map[String, String]): Row =
      Option(expression).fold(item) { text =>
        val fields = projectedColumns(text, names)
        fields shouldBe identityColumns
        names.size() shouldBe fields.size
        item.filter { case (column, _) => fields.contains(column) }
      }

    private def transact(request: TransactWriteItemsRequest): TransactWriteItemsResponse = {
      val items = request.transactItems().asScala.toVector
      items should have size 2
      val put    = items.head.put()
      val delete = items.last.delete()
      items shouldBe Vector(
        TransactWriteItem.builder().put(put).build(),
        TransactWriteItem.builder().delete(delete).build()
      )
      put.tableName() shouldBe table.tableName
      delete.tableName() shouldBe table.tableName
      request.returnConsumedCapacity() shouldBe ReturnConsumedCapacity.TOTAL

      val incoming = put.item().asScala.toMap
      val to       = keyOf(incoming)
      val from     = keyOf(delete.key().asScala.toMap)
      rows.contains(to) shouldBe false
      val source = rows(from)
      delete.key().asScala.toMap shouldBe keyAttributes(from)
      val putNames = put.expressionAttributeNames()
      putNames.size() shouldBe 1
      put.conditionExpression() match {
        case absent(name) => putNames.get(name) shouldBe "pkey"
        case other        => fail(s"unexpected Put condition $other")
      }
      put.expressionAttributeValues().isEmpty shouldBe true

      val names   = delete.expressionAttributeNames()
      val values  = delete.expressionAttributeValues()
      val guards  = delete.conditionExpression().split(" AND ").toVector
      val nonKeys = source -- Seq("pkey", "skey")
      val missing = table.optionalColumns.filterNot(source.contains)
      guards.collect { case exists(name) => names.get(name) } shouldBe Vector("pkey")
      guards.collect { case absent(name) => names.get(name) }.sorted shouldBe missing.sorted
      guards.collect { case equal(name, value) => names.get(name) -> values.get(value) }.toMap shouldBe nonKeys
      guards.size shouldBe 1 + missing.size + nonKeys.size
      names.size() shouldBe guards.size
      values.size() shouldBe nonKeys.size
      incoming shouldBe (source ++ keyAttributes(to))
      if (waitForRound && committed.isEmpty) {
        // The product checks its five-second notification interval only at the end of a round.
        val deadline = 5010.millis.fromNow
        while (deadline.hasTimeLeft()) TimeUnit.NANOSECONDS.sleep(deadline.timeLeft.toNanos)
      }
      rows = (rows - from).updated(to, incoming)
      committed :+= rows
      TransactWriteItemsResponse.builder().consumedCapacity(capacity).build()
    }

    override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = synchronized {
      val request = args(0).asInstanceOf[DynamoDbRequest]
      requests :+= request
      request match {
        case scan: ScanRequest =>
          val first = scan.exclusiveStartKey().isEmpty
          if (!first) {
            scan.exclusiveStartKey().asScala.toMap shouldBe keyAttributes(k1)
            if (failSecondScan) throw scanFailure
          }
          val item = project(rows(if (first) k1 else k2), scan.projectionExpression(), scan.expressionAttributeNames())
          val response = ScanResponse.builder().items(item.asJava).consumedCapacity(capacity)
          if (first) response.lastEvaluatedKey(keyAttributes(k1).asJava)
          response.build()
        case get: GetItemRequest =>
          val response = GetItemResponse.builder().consumedCapacity(capacity)
          rows.get(keyOf(get.key().asScala.toMap)).foreach { item =>
            response.item(project(item, get.projectionExpression(), get.expressionAttributeNames()).asJava)
          }
          response.build()
        case write: TransactWriteItemsRequest => transact(write)
        case _                                => fail(s"unexpected SDK method ${method.getName}")
      }
    }
  }

  private def settings(execute: Boolean): MigrationSettings =
    MigrationSettings(execute = execute, segments = 1, parallelism = 1, scanPageSize = Some(1), maxAttempts = 1)

  private def controls(
      config: MigrationSettings,
      failSecondScan: Boolean = false
  ): Vector[(String, Fixture, Try[MigrationReport])] = {
    val silent   = new Fixture(failSecondScan)
    val recorded = new Fixture(failSecondScan)
    val throwing = new Fixture(failSecondScan)
    Vector(
      ("silent", silent, Try(KeyMigration.run(silent.client, table, plan, config))),
      ("record", recorded, Try(KeyMigration.run(recorded.client, table, plan, config, recorded.record))),
      ("throw", throwing, Try(KeyMigration.run(throwing.client, table, plan, config, throwing.recordAndThrow)))
    )
  }

  private val scanProgress = Vector(
    1 -> "phase=scan segment=0 pages=1 rows-observed=1",
    2 -> "phase=scan segment=0 pages=2 rows-observed=2",
    2 -> "phase=scan finished rows=2 candidates=2 unmovable=0"
  )
  private val firstRound = 4 -> "phase=execute moved=1 merged=0 gone=0 pending=1 remaining=0"
  private val lastRound  = 6 -> "phase=execute moved=2 merged=0 gone=0 pending=0 remaining=0"

  private def expectedReport(execute: Boolean): MigrationReport = {
    val counts =
      if (execute) Map("Scan" -> 2L, "GetItem" -> 2L, "TransactWriteItems" -> 2L)
      else Map("Scan"         -> 2L, "GetItem" -> 1L)
    MigrationReport(
      tableName = table.tableName,
      execute = execute,
      scannedRows = 2L,
      inPlaceRows = 0L,
      candidates = candidates,
      unmovable = Seq.empty,
      sharedKeyGroups = Seq.empty,
      directMoves = if (execute) 0 else 1,
      orderedMoves = if (execute) 0 else 1,
      cycles = Seq.empty,
      duplicates = Seq.empty,
      blocked = Seq.empty,
      waiting = Seq.empty,
      moved = if (execute) 2L else 0L,
      merged = 0L,
      alreadyGone = 0L,
      remaining = Seq.empty,
      usage = Usage(counts, counts.map { case (name, n) => name -> n.toDouble }),
      elapsedMillis = 0L
    )
  }

  private def projectedColumns(expression: String, names: java.util.Map[String, String]): Vector[String] =
    expression.split(", ").toVector.map(names.get)

  private def checkScans(requests: Vector[DynamoDbRequest]): Unit = {
    val scans = requests.collect { case scan: ScanRequest => scan }
    scans should have size 2
    scans.map(_.exclusiveStartKey().asScala.toMap) shouldBe Vector(Map.empty, keyAttributes(k1))
    scans.foreach { scan =>
      scan.tableName() shouldBe table.tableName
      scan.consistentRead() shouldBe true
      scan.limit() shouldBe 1
      scan.segment() shouldBe null
      scan.totalSegments() shouldBe null
      scan.indexName() shouldBe null
      scan.returnConsumedCapacity() shouldBe ReturnConsumedCapacity.TOTAL
      projectedColumns(scan.projectionExpression(), scan.expressionAttributeNames()) shouldBe identityColumns
    }
  }

  private def checkCompleted(fixture: Fixture, report: MigrationReport, execute: Boolean): Unit = {
    val gets   = fixture.requests.collect { case get: GetItemRequest => get }
    val writes = fixture.requests.collect { case tx: TransactWriteItemsRequest => tx }
    checkScans(fixture.requests)
    gets.map(get => keyOf(get.key().asScala.toMap)) shouldBe (if (execute) Vector(k1, k2) else Vector(k3))
    gets.foreach { get =>
      val key = get.key().asScala.toMap
      key shouldBe keyAttributes(keyOf(key))
      get.tableName() shouldBe table.tableName
      get.consistentRead() shouldBe true
      get.returnConsumedCapacity() shouldBe ReturnConsumedCapacity.TOTAL
      if (execute) {
        get.projectionExpression() shouldBe null
        get.expressionAttributeNames().isEmpty shouldBe true
      } else projectedColumns(get.projectionExpression(), get.expressionAttributeNames()) shouldBe identityColumns
    }
    val scans = fixture.requests.collect { case scan: ScanRequest => scan }
    if (execute) {
      writes should have size 2
      fixture.requests shouldBe Vector[DynamoDbRequest](
        scans.head,
        scans.last,
        gets.head,
        writes.head,
        gets.last,
        writes.last
      )
      writes.map { tx =>
        val token = tx.clientRequestToken()
        UUID.fromString(token).toString shouldBe token
        val items = tx.transactItems()
        keyOf(items.get(1).delete().key().asScala.toMap) -> keyOf(items.get(0).put().item().asScala.toMap)
      } shouldBe Vector(k1 -> k3, k2 -> k1)
      writes.map(_.clientRequestToken()).distinct should have size 2
      fixture.committed shouldBe Vector(afterFirst, afterBoth)
      fixture.rows shouldBe afterBoth
    } else {
      fixture.requests shouldBe (scans :+ (gets.head: DynamoDbRequest))
      writes shouldBe empty
      fixture.committed shouldBe empty
      fixture.rows shouldBe initialRows
    }
    report.elapsedMillis should be >= 0L
    report.copy(elapsedMillis = 0L) shouldBe expectedReport(execute)
    report.incomplete shouldBe false
  }

  private def comparable(requests: Vector[DynamoDbRequest]): Vector[DynamoDbRequest] =
    requests.map {
      case tx: TransactWriteItemsRequest =>
        tx.toBuilder.clientRequestToken("00000000-0000-0000-0000-000000000000").build()
      case read => read
    }

  private def logRun(label: String, fixture: Fixture, result: Try[MigrationReport]): Unit = {
    info(s"$label requests=${fixture.requests.mkString(" | ")}")
    info(s"$label progress=${fixture.progress} result=$result")
    info(s"$label commits=${fixture.committed} final=${fixture.rows}")
  }

  private def checkConditions(execute: Boolean): Unit = {
    val runs     = controls(settings(execute))
    val baseline = comparable(runs.head._2.requests)
    runs.foreach { case (label, fixture, result) =>
      logRun(label, fixture, result)
      withClue(label) {
        checkCompleted(fixture, result.get, execute)
        comparable(fixture.requests) shouldBe baseline
        if (label == "silent") fixture.progress shouldBe empty
        else {
          fixture.progress.take(scanProgress.size) shouldBe scanProgress
          val rest    = fixture.progress.drop(scanProgress.size)
          val allowed = if (execute) Vector(firstRound, lastRound) else Vector.empty
          rest shouldBe allowed.filter(rest.contains)
        }
      }
    }
  }

  "KeyMigration" should {
    "plan dependent moves without writing when scan notifications throw" in {
      checkConditions(execute = false)
    }
    "commit both dependent moves in order when scan notifications throw" in {
      checkConditions(execute = true)
    }
    "continue the second transaction after the first round notification throws" in {
      val fixture = new Fixture(waitForRound = true)
      val result  = Try(KeyMigration.run(fixture.client, table, plan, settings(execute = true), fixture.recordAndThrow))
      logRun("round-throw", fixture, result)
      checkCompleted(fixture, result.get, execute = true)
      fixture.progress.take(4) shouldBe (scanProgress :+ firstRound)
      fixture.progress.drop(4) shouldBe Vector(lastRound).filter(fixture.progress.contains)
    }
    "propagate a second scan failure without reading targets or changing rows" in {
      val runs = controls(settings(execute = true), failSecondScan = true)
      runs.foreach { case (label, fixture, result) =>
        logRun(label, fixture, result)
        withClue(label) {
          (result.failed.get eq fixture.scanFailure) shouldBe true
          checkScans(fixture.requests)
          fixture.requests should have size 2
          fixture.requests shouldBe runs.head._2.requests
          fixture.progress shouldBe (if (label == "silent") Vector.empty else scanProgress.take(1))
          fixture.committed shouldBe empty
          fixture.rows shouldBe initialRows
        }
      }
    }

    "warn once after the migration result or SDK failure has been determined" in {
      for {
        execute <- Seq(false, true)
        failScan <- Seq(false, true)
        throwProgress <- Seq(false, true)
      } {
        val fixture = new Fixture(failSecondScan = failScan)
        val (result, events) = ProgressWarningLog.capture(fixture.requests.size) {
          Try(
            KeyMigration.run(
              fixture.client,
              table,
              plan,
              settings(execute),
              text => {
                fixture.record(text)
                if (throwProgress) throw new IllegalStateException("private fixture detail")
              }
            )
          )
        }
        if (failScan) {
          (result.failed.get eq fixture.scanFailure) shouldBe true
          fixture.requests should have size 2
          fixture.rows shouldBe initialRows
          fixture.committed shouldBe empty
        } else checkCompleted(fixture, result.get, execute)
        val mode     = if (execute) "execute" else "dry_run"
        val expected = ProgressWarningLog.expected("key_migration", mode, fixture.requests.size)
        events shouldBe (if (throwProgress) Vector(expected) else Vector.empty)
      }
    }

    "coalesce simultaneous progress failures from two real scan segments" in {
      val scans      = new ConcurrentLinkedQueue[Int]()
      val pages      = new ConcurrentLinkedQueue[String]()
      val rendezvous = new CyclicBarrier(2)
      val client = new DynamoDbClient {
        override def serviceName(): String = "DynamoDb"
        override def close(): Unit         = ()
        override def scan(request: ScanRequest): ScanResponse = {
          request.totalSegments().intValue() shouldBe 2
          scans.add(request.segment().intValue())
          ScanResponse.builder().build()
        }
      }
      val (report, events) = ProgressWarningLog.capture(scans.size()) {
        KeyMigration.run(
          client,
          table,
          plan,
          settings(execute = false).copy(segments = 2),
          text => {
            if (text.startsWith("phase=scan segment=")) {
              rendezvous.await(10, TimeUnit.SECONDS)
              pages.add(text)
              throw new IllegalStateException("fixture parallel observer")
            }
          }
        )
      }
      scans.asScala.toVector.sorted shouldBe Vector(0, 1)
      val segmentPage = """phase=scan segment=(\d+) pages=(\d+) rows-observed=0""".r
      pages.size() shouldBe 2
      val seen = pages.asScala.toVector.collect { case segmentPage(segment, page) => (segment, page) }
      seen.map(_._1).sorted shouldBe Vector("0", "1")
      seen.map(_._2).sorted shouldBe Vector("1", "2")
      report.scannedRows shouldBe 0L
      report.usage.requests shouldBe Map("Scan" -> 2L)
      events shouldBe Vector(ProgressWarningLog.expected("key_migration", "dry_run", 2))
    }

  }
}
