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
package com.github.j5ik2o.pekko.persistence.dynamodb.ddb.v1

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB
import com.amazonaws.services.dynamodbv2.model.{ TransactWriteItemsRequest, TransactWriteItemsResult }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb._
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.internal.{
  HardDeleteColumns,
  HardDeleteExecutor,
  HardDeletePlan,
  HardDeleteSlot
}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.Sink
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.lang.reflect.{ InvocationHandler, Method, Proxy }
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

final class HardDeleteBoundarySpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {
  private implicit val system: ActorSystem = ActorSystem("hard-delete-boundary")
  private val table                        = TableName("journal")
  private val hash                         = AttributeName("hash")
  private val sort                         = AttributeName("sort")
  private val pid                          = AttributeName("pid")
  private val sequence                     = AttributeName("sequence")
  private val deleted                      = AttributeName("removed")
  private val message                      = AttributeName("payload")
  private val columns = HardDeleteColumns(
    hash,
    sort,
    pid,
    sequence,
    deleted,
    message,
    AttributeName("order"),
    AttributeName("labels"),
    AttributeName("token")
  )

  private def key(n: Int): RowKey =
    RowKey(table, AttributeMap.of(hash -> DdbValue.Str("p"), sort -> DdbValue.Str(n.toString)))

  private def live(k: RowKey): AttributeMap =
    k.values.merge(
      AttributeMap.of(
        pid      -> DdbValue.Str("a"),
        sequence -> DdbValue.Num(7),
        deleted  -> DdbValue.Bool(false),
        message  -> DdbValue.Bin(Vector(1.toByte))
      )
    )

  private val primary = key(1)
  private val other   = key(2)
  private val known   = Vector(primary, other)
  private type Observations = Vector[(RowKey, Option[AttributeMap])]
  private val reads: Observations = Vector(primary -> Some(live(primary)), other -> None)

  private class RecordingSdk(variant: ClientVariant = ClientVariant.V1) extends InvocationHandler {
    val calls        = new ConcurrentLinkedQueue[String]()
    val transactions = new ConcurrentLinkedQueue[TransactWriteItemsRequest]()
    private val client = Proxy
      .newProxyInstance(getClass.getClassLoader, Array(classOf[AmazonDynamoDB]), this)
      .asInstanceOf[AmazonDynamoDB]
    private val adapter = new V1ClientAdapter(variant, None, Some(client), system.dispatcher)

    override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
      calls.add(method.getName)
      method.getName match {
        case "transactWriteItems" =>
          transactions.add(args(0).asInstanceOf[TransactWriteItemsRequest])
          new TransactWriteItemsResult()
        case name => throw new AssertionError(s"unexpected SDK method $name")
      }
    }

    def confirm(keys: Vector[RowKey], observed: Observations): OperationResult = {
      val plan = HardDeletePlan.prepare(table, columns, "a", 7L, keys, observed).fold(e => throw e, identity)
      Await.result(HardDeleteExecutor.run(adapter.forHardDelete, plan).runWith(Sink.head), 5.seconds)
    }

    def generic(items: Vector[TransactItem]): OperationResult =
      Await.result(adapter.run(Operation.TransactWrite(items)).runWith(Sink.head), 5.seconds)
  }

  "no internal overload accepts caller-selected transaction slots" in {
    assertTypeError("def send(a: DdbClientAdapter, v: Vector[TransactItem]) = HardDeleteExecutor.run(a, v)")
    assertTypeError("def send(a: V1ClientAdapter, v: Vector[TransactItem]) = a.runHardDeleteTransactWrite(v)")
    assertTypeError("def forge(slots: Vector[HardDeleteSlot]) = new HardDeletePlan(slots)")
    assertTypeError("def forge(p: HardDeletePlan, slots: Vector[HardDeleteSlot]) = p.copy(slots = slots)")
    assertTypeError("def send(a: V1ClientAdapter, slots: Vector[HardDeleteSlot]) = HardDeleteExecutor.run(a, slots)")
  }

  "the compiled plan exposes no vector-only constructor to Java callers" in {
    // Scala private constructors used by a companion can acquire a public JVM bridge.
    val raw = classOf[HardDeletePlan].getConstructors.filter { ctor =>
      ctor.getParameterTypes.toList == List(classOf[Vector[_]])
    }
    raw.toList shouldBe empty
  }

  "ordinary v1 sends the certified pair and rejects generic transactions" in {
    val sdk = new RecordingSdk()
    sdk.confirm(known, reads) shouldBe OperationResult.TransactionCommitted(2)
    val items = sdk.transactions.element().getTransactItems.asScala
    items.flatMap(i => Option(i.getConditionCheck).map(_.getKey.get(sort.value).getS)) shouldBe Seq("2")
    items.flatMap(i => Option(i.getUpdate).map(_.getKey.get(sort.value).getS)) shouldBe Seq("1")
    val condition = Condition.AttributeNotExists(hash)
    intercept[IllegalArgumentException](
      sdk.generic(
        Vector(
          TransactItem.Delete(table, other, Some(condition)),
          TransactItem.Update(
            table,
            primary,
            Vector(AttributeUpdate.Set(deleted, DdbValue.Bool(true))),
            Some(condition)
          )
        )
      )
    )
    sdk.calls.asScala.toVector shouldBe Vector("transactWriteItems")
  }

  "emit slots in the frozen key order when the strong reads complete in reverse" in {
    val sdk = new RecordingSdk()
    sdk.confirm(known, reads.reverse) shouldBe OperationResult.TransactionCommitted(2)
    val actions = sdk.transactions.element().getTransactItems.asScala
    actions.map(action => Option(action.getUpdate).isDefined) shouldBe Seq(true, false)
    actions.map(action => Option(action.getConditionCheck).isDefined) shouldBe Seq(false, true)
  }

  private val reversedKey = RowKey(table, AttributeMap(primary.values.entries.reverse))
  private val foreign     = RowKey(TableName("other"), other.values)
  private val oversized = live(primary).updated(message, DdbValue.Bin(Vector.fill(ItemSize.MaxItemSizeBytes)(0.toByte)))

  private val invalid: Vector[(String, Vector[RowKey], Observations)] = Vector(
    ("one key", Vector(primary), reads.take(1)),
    ("three certified keys on v1", known :+ key(3), reads :+ (key(3) -> None)),
    ("duplicate key", Vector(primary, primary), Vector(reads.head, reads.head)),
    (
      "same physical key in a different attribute order",
      Vector(primary, reversedKey),
      Vector(reads.head, reversedKey -> None)
    ),
    ("different table", Vector(primary, foreign), Vector(reads.head, foreign -> None)),
    ("unapproved observed key", known, Vector(reads.head, key(3) -> None)),
    ("missing observation", known, reads.take(1)),
    ("duplicate observation", known, Vector(reads.head, reads.head)),
    ("image of a different key", known, Vector(primary -> Some(live(other)), other -> None)),
    ("foreign pid", known, Vector(primary -> Some(live(primary).updated(pid, DdbValue.Str("b"))), other -> None)),
    (
      "other sequence number",
      known,
      Vector(primary -> Some(live(primary).updated(sequence, DdbValue.Num(8))), other -> None)
    ),
    ("oversized image", known, Vector(primary -> Some(oversized), other -> None))
  )
  invalid.foreach { case (reason, keys, observed) =>
    s"reject $reason before the first SDK call" in {
      val sdk     = new RecordingSdk()
      val failure = intercept[RuntimeException](sdk.confirm(keys, observed))
      withClue(failure.toString) {
        (failure.isInstanceOf[IllegalArgumentException] || failure.isInstanceOf[IllegalStateException]) shouldBe true
      }
      sdk.calls.asScala.toVector shouldBe empty
    }
  }

  "reject an oversized aggregate of individually valid rows during plan construction" in {
    val keys   = Vector.tabulate(11)(i => key(i + 1))
    val body   = DdbValue.Bin(Vector.fill(390 * 1024)(1.toByte))
    val images = keys.map(k => k -> Some(live(k).updated(message, body)))
    HardDeletePlan.prepare(table, columns, "a", 7L, keys, keys.map(k => k -> Some(live(k)))).isRight shouldBe true
    HardDeletePlan.prepare(table, columns, "a", 7L, keys, images).swap.toOption.get.getMessage should include(
      "transaction size limit"
    )
  }

  "reject 101 distinct absent slots during plan construction" in {
    val keys = Vector.tabulate(101)(i => key(i + 1))
    HardDeletePlan.prepare(table, columns, "a", 7L, keys, keys.map(_ -> None)).isLeft shouldBe true
  }

  "reject even a certified pair on v1 DAX before the first SDK call" in {
    val sdk = new RecordingSdk(ClientVariant.V1Dax)
    intercept[UnsupportedOperationException](sdk.confirm(known, reads))
    sdk.calls.asScala.toVector shouldBe empty
  }

  override protected def afterAll(): Unit =
    try Await.result(system.terminate(), 10.seconds)
    finally super.afterAll()
}
