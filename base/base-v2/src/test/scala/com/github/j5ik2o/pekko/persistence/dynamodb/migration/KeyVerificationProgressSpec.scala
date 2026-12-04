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
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.exception.ApiCallTimeoutException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model._

import java.lang.reflect.{ InvocationHandler, Method, Proxy }
import java.time.Duration
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

final class KeyVerificationProgressSpec extends AnyWordSpec with Matchers {
  private val table = MigrationTable(
    "fixture-keys",
    "pkey",
    "skey",
    "persistence-id",
    "sequence-nr",
    Seq("deleted", "tags", "ordering"),
    DuplicateRule.DeletedFlag("deleted"),
    indexAttributes = Seq("message", "deleted")
  )
  private val index    = "rows"
  private val settings = VerifySettings(timeout = 60.seconds, scanPageSize = Some(1))
  private val targets  = Map("A" -> StoredKey("p3", "s3"), "B" -> StoredKey("p1", "s1"))
  private val plan = new KeyPlan {
    override def placement(persistenceId: String, sequenceNr: Long, stored: StoredKey): Placement = {
      val target = targets(persistenceId)
      if (stored == target) Placement.InPlace else Placement.Move(target, KeyForm.Release130)
    }
    override def sharedKeyGroup(persistenceId: String): Option[String] = None
  }

  private def string(value: String): AttributeValue = AttributeValue.builder().s(value).build()
  private def row(id: String): java.util.Map[String, AttributeValue] = Map(
    "pkey"           -> string(targets(id).partitionKey),
    "skey"           -> string(targets(id).sortKey),
    "persistence-id" -> string(id),
    "sequence-nr"    -> AttributeValue.builder().n("1").build(),
    "message"        -> AttributeValue.builder().b(SdkBytes.fromUtf8String(s"$id-1")).build(),
    "deleted"        -> AttributeValue.builder().bool(id == "B").build()
  ).asJava
  private val cursor   = Map("pkey" -> string("p3"), "skey" -> string("s3")).asJava
  private val capacity = ConsumedCapacity.builder().tableName(table.tableName).capacityUnits(1.0).build()
  private def key(name: String, kind: KeyType): KeySchemaElement =
    KeySchemaElement.builder().attributeName(name).keyType(kind).build()
  private val description = DescribeTableResponse
    .builder().table(
      TableDescription
        .builder()
        .tableName(table.tableName)
        .attributeDefinitions(
          Seq("pkey" -> "S", "skey" -> "S", "persistence-id" -> "S", "sequence-nr" -> "N").map { case (name, kind) =>
            AttributeDefinition.builder().attributeName(name).attributeType(kind).build()
          }.asJava
        )
        .keySchema(key("pkey", KeyType.HASH), key("skey", KeyType.RANGE))
        .globalSecondaryIndexes(
          GlobalSecondaryIndexDescription
            .builder().indexName(index).indexStatus(IndexStatus.ACTIVE)
            .keySchema(key("persistence-id", KeyType.HASH), key("sequence-nr", KeyType.RANGE))
            .projection(Projection.builder().projectionType(ProjectionType.ALL).build()).build()
        ).build()
    ).build()

  private final class Fixture(indexTimesOut: Boolean) extends InvocationHandler {
    var requests: Vector[DynamoDbRequest]    = Vector.empty
    var notifications: Vector[(Int, String)] = Vector.empty
    private val rowA                         = row("A")
    private val rowB                         = row("B")
    private val tablePages = Iterator(
      ScanResponse.builder().items(rowA).lastEvaluatedKey(cursor).consumedCapacity(capacity).build(),
      ScanResponse.builder().items(rowB).consumedCapacity(capacity).build()
    )
    val client: DynamoDbClient = Proxy
      .newProxyInstance(classOf[DynamoDbClient].getClassLoader, Array(classOf[DynamoDbClient]), this)
      .asInstanceOf[DynamoDbClient]

    def record(message: String): Unit = { notifications :+= requests.size -> message }

    override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
      val request = args(0).asInstanceOf[DynamoDbRequest]
      requests :+= request
      request match {
        case _: DescribeTableRequest                       => description
        case scan: ScanRequest if scan.indexName() == null => tablePages.next()
        case _: ScanRequest if indexTimesOut               => throw ApiCallTimeoutException.create(1L)
        case _: ScanRequest  => ScanResponse.builder().items(rowB).consumedCapacity(capacity).build()
        case _: QueryRequest => QueryResponse.builder().items(rowA).consumedCapacity(capacity).build()
        case _               => throw new AssertionError(s"unexpected SDK call: ${method.getName}")
      }
    }
  }

  private def expectedQuery(actual: QueryRequest): QueryRequest = {
    val name  = actual.expressionAttributeNames().keySet().asScala.head
    val value = actual.expressionAttributeValues().keySet().asScala.head
    QueryRequest
      .builder().tableName(table.tableName).indexName(index).returnConsumedCapacity(ReturnConsumedCapacity.TOTAL)
      .keyConditionExpression(s"$name = $value")
      .expressionAttributeNames(Map(name -> "persistence-id").asJava)
      .expressionAttributeValues(Map(value -> string("A")).asJava)
      .build()
  }

  private def checkRequests(requests: Vector[DynamoDbRequest], indexTimesOut: Boolean): Unit = {
    val scan = ScanRequest
      .builder().tableName(table.tableName).limit(1).returnConsumedCapacity(ReturnConsumedCapacity.TOTAL).build()
    val tableScan = scan.toBuilder.consistentRead(true).build()
    val expected = Vector[DynamoDbRequest](
      DescribeTableRequest.builder().tableName(table.tableName).build(),
      tableScan,
      tableScan.toBuilder.exclusiveStartKey(cursor).build(),
      scan.toBuilder.indexName(index).build()
    ) ++ (if (indexTimesOut) Vector.empty else Vector(expectedQuery(requests.last.asInstanceOf[QueryRequest])))
    requests should have size expected.size.toLong
    requests.zip(expected).foreach { case (actual, wanted) =>
      val config  = actual.overrideConfiguration().get()
      val timeout = config.apiCallTimeout().get()
      timeout.compareTo(Duration.ofMillis(1)) should be >= 0
      timeout.compareTo(Duration.ofSeconds(settings.timeout.toSeconds)) should be <= 0
      config shouldBe AwsRequestOverrideConfiguration.builder().apiCallTimeout(timeout).build()
      val builder = wanted.toBuilder
      builder.overrideConfiguration(config)
      actual shouldBe builder.build()
    }
  }

  private def checkVerification(indexTimesOut: Boolean): Unit = {
    val silent   = new Fixture(indexTimesOut)
    val recorded = new Fixture(indexTimesOut)
    val throwing = new Fixture(indexTimesOut)
    val baseline = KeyVerification.run(silent.client, table, index, plan, settings)
    val observed = KeyVerification.run(recorded.client, table, index, plan, settings, recorded.record)
    val broken = KeyVerification.run(
      throwing.client,
      table,
      index,
      plan,
      settings,
      text => {
        throwing.record(text)
        throw new IllegalStateException("fixture-sink")
      }
    )

    silent.notifications shouldBe empty
    val notification = Vector(3 -> "phase=verify table rows=2 not-rows=0 ids=2")
    recorded.notifications shouldBe notification
    throwing.notifications shouldBe notification
    val completed = Map("DescribeTable" -> 1L, "Scan" -> 2L) ++
      (if (indexTimesOut) Map.empty[String, Long] else Map("Scan (index)" -> 1L, "Query" -> 1L))
    val expected = VerifyReport(
      tableName = table.tableName,
      indexName = index,
      scannedRows = 2,
      notRows = 0,
      persistenceIds = 2,
      toMove = 0,
      notMovable = 0,
      examples = Seq.empty,
      indexProblems = Seq.empty,
      indexMismatch = Seq.empty,
      indexErrors = Seq.empty,
      stoppedBy = if (indexTimesOut) Some("the scan of the index rows") else None,
      sharedKeyGroups = Seq.empty,
      usage = Usage(
        completed,
        completed.map { case (op, n) =>
          op -> (if (op == "DescribeTable") 0.0 else n.toDouble)
        }
      ),
      elapsedMillis = 0L
    )
    Seq(("silent", silent, baseline), ("record", recorded, observed), ("throw", throwing, broken)).foreach {
      case (label, fixture, report) =>
        withClue(label) {
          checkRequests(fixture.requests, indexTimesOut)
          report.elapsedMillis should be >= 0L
          report.copy(elapsedMillis = 0L) shouldBe expected
          report.verified shouldBe !indexTimesOut
        }
        val calls = fixture.requests.map(_.getClass.getSimpleName.stripSuffix("Request")).mkString(",")
        info(
          s"$label: requests=$calls progress=${fixture.notifications} verified=${report.verified} stoppedBy=${report.stoppedBy}"
        )
    }
  }

  "KeyVerification" should {
    "requery a missing index row after the table progress callback throws" in {
      checkVerification(indexTimesOut = false)
    }
    "report an index scan timeout without querying for any progress callback" in {
      checkVerification(indexTimesOut = true)
    }

    "warn once after the index requery or timeout when the observer throws" in {
      for {
        indexTimesOut <- Seq(false, true)
        throwProgress <- Seq(false, true)
      } {
        val fixture = new Fixture(indexTimesOut)
        val (result, events) = ProgressWarningLog.capture(fixture.requests.size) {
          KeyVerification.run(
            fixture.client,
            table,
            index,
            plan,
            settings,
            text => {
              fixture.record(text)
              if (throwProgress) throw new IllegalStateException("private fixture detail")
            }
          )
        }
        checkRequests(fixture.requests, indexTimesOut)
        result.verified shouldBe !indexTimesOut
        result.stoppedBy shouldBe (if (indexTimesOut) Some("the scan of the index rows") else None)
        val expected = ProgressWarningLog.expected("key_verification", "verify", fixture.requests.size)
        events shouldBe (if (throwProgress) Vector(expected) else Vector.empty)
      }
    }

  }
}
