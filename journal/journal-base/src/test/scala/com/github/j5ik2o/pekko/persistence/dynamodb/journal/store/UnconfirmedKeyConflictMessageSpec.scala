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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.store

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{
  AttributeMap,
  CapabilityProfile,
  DdbClientAdapter,
  Operation,
  OperationResult
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.JournalTestSupport
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{
  PartitionKey,
  PartitionKeyResolver,
  SortKey,
  SortKeyResolver
}
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.Await
import scala.concurrent.duration._

object UnconfirmedKeyConflictMessageSpec {

  /** What the GetItem that classifies the refused row answers. */
  sealed trait ReadAfterRefusal
  object ReadAfterRefusal {

    /** The row of the other persistence id, as the table holds it. */
    case object TheOtherRow extends ReadAfterRefusal

    /** No row: the row that refused the write was deleted before the read. */
    case object NoRow extends ReadAfterRefusal

    /** A failure, without reaching the table. */
    case object Failure extends ReadAfterRefusal
  }

  final class ReadNotAnswered extends RuntimeException("injected: the GetItem of the refused row failed")
}

/** Review of #1055 (CodeRabbit, the third review): a write refused under its key reads the key again to tell why. Only
  * when that read finds the row of another persistence id does the `KeyConflict` say that the two ids resolve to the
  * same key, and tell how to change them (#1009). When the read finds no row, or fails, the plugin does not know what
  * refused the write, and the message says that the row under the key after the refusal could not be confirmed, without
  * claiming that another id holds the key. A failed read stays suppressed in the failure.
  */
final class UnconfirmedKeyConflictMessageSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {

  import JournalTestSupport.{ disabledBackoff, row, schema, sortKeyResolver }
  import UnconfirmedKeyConflictMessageSpec._

  private implicit val system: ActorSystem = ActorSystem("unconfirmed-key-conflict-message-spec")

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds)
    super.afterAll()
  }

  private val idA = PersistenceId("account-a")
  private val idB = PersistenceId("account-b")

  /** The claim that the message makes only when the read found the row of another id. */
  private val sameKeyClaim = "resolve to the same key"

  /** The claim that another persistence id holds the key, made without knowing which. */
  private val unknownIdClaim = "an event of another persistence id"

  /** What the message says when the row after the refusal is not known. */
  private val notConfirmed = "could not confirm"

  /** Every persistence id shares the key of each sequence number, so a row of `account-b` refuses one of `account-a`.
    */
  private val sharedPartitionKey: PartitionKeyResolver = new PartitionKeyResolver {
    override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
      PartitionKey("shared")
  }

  /** Ignores the sequence number so different sequence numbers of the same persistence id collide on one key (#1063).
    */
  private val constantSortKey: SortKeyResolver = new SortKeyResolver {
    override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): SortKey =
      SortKey("constant")
  }

  /** Answers every GetItem as `read` says, and passes every other request to the table. */
  private final class ReadingAfterRefusal(delegate: InMemoryDdbAdapter, read: ReadAfterRefusal, failure: Throwable)
      extends DdbClientAdapter {
    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = (operation, read) match {
      case (_: Operation.Get, ReadAfterRefusal.NoRow)   => Source.single(OperationResult.Item(None))
      case (_: Operation.Get, ReadAfterRefusal.Failure) => Source.failed(failure)
      case _                                            => delegate.run(operation)
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = ()
  }

  private def storeOver(
      adapter: DdbClientAdapter,
      sortResolver: SortKeyResolver = sortKeyResolver
  ): JournalRowStore =
    new JournalRowStore(
      schema = schema,
      partitionKeyResolver = sharedPartitionKey,
      sortKeyResolver = sortResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = disabledBackoff,
      headConfig = None
    )

  /** Seeds the row 1 of `account-b`, then writes the row 1 of `account-a`, which its key refuses, through an adapter
    * whose GetItem answers as `read` says.
    */
  private def conflictOf(
      read: ReadAfterRefusal,
      failure: Throwable = new ReadNotAnswered
  ): JournalRowStoreException.KeyConflict = {
    val table = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    Await.result(storeOver(table).write(Seq(row(idB, 1L, "b1"))).runWith(Sink.ignore), 10.seconds)
    val refused = Await.result(
      storeOver(new ReadingAfterRefusal(table, read, failure))
        .write(Seq(row(idA, 1L, "a1"))).runWith(Sink.ignore).failed,
      10.seconds
    )
    refused match {
      case conflict: JournalRowStoreException.KeyConflict =>
        conflict.persistenceId shouldBe idA.asString
        conflict.sequenceNr shouldBe 1L
        conflict
      case other => fail(s"expected the KeyConflict of the row 1, got $other")
    }
  }

  private def messageOf(conflict: Throwable): String = Option(conflict.getMessage).getOrElse("")

  private def expectNotConfirmed(conflict: JournalRowStoreException.KeyConflict): Unit = {
    val message = messageOf(conflict)
    conflict.conflictingPersistenceId shouldBe None
    withClue(s"the message <$message> does not claim that two ids resolve to the same key: ") {
      message should not include sameKeyClaim
    }
    withClue(s"the message <$message> does not claim that another persistence id holds the key: ") {
      message should not include unknownIdClaim
    }
    withClue(s"the message <$message> says that the row under the key after the refusal could not be confirmed: ") {
      message should include(notConfirmed)
    }
  }

  "the KeyConflict of a write refused under its key" - {

    "says that two ids resolve to the same key when the read after the refusal finds the row of another id" in {
      val conflict = conflictOf(ReadAfterRefusal.TheOtherRow)
      conflict.conflictingPersistenceId shouldBe Some(idB.asString)
      conflict.getCause shouldBe null
      messageOf(conflict) should include("The two ids resolve to the same key")
      messageOf(conflict) should include("issues/1009")
      messageOf(conflict) should include(s"persistenceId=[${idB.asString}]")
    }

    "says that another sequence number of the same persistence id holds the key when a custom SortKeyResolver collides (#1063)" in {
      val table = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
      val store = storeOver(table, constantSortKey)
      Await.result(store.write(Seq(row(idA, 1L, "a1"))).runWith(Sink.ignore), 10.seconds)

      val refused = Await.result(
        store.write(Seq(row(idA, 2L, "a2"))).runWith(Sink.ignore).failed,
        10.seconds
      )

      refused shouldBe a[JournalRowStoreException.KeyConflict]
      val conflict = refused.asInstanceOf[JournalRowStoreException.KeyConflict]
      conflict.persistenceId shouldBe idA.asString
      conflict.sequenceNr shouldBe 2L
      conflict.conflictingPersistenceId shouldBe Some(idA.asString)
      conflict.getCause shouldBe null
      val message = messageOf(conflict)
      message should not include "The two ids resolve to the same key"
      message should not include "issues/1009"
      message should include("sequence number 2 was not written")
      message should include("same persistenceId at another sequence number")
      message should include("SortKeyResolver")
    }

    "says that the row after the refusal could not be confirmed when the read finds no row" in {
      val conflict = conflictOf(ReadAfterRefusal.NoRow)
      expectNotConfirmed(conflict)
      conflict.getSuppressed shouldBe empty
    }

    "says that the row after the refusal could not be confirmed when the read fails, and keeps the failure" in {
      val failure  = new ReadNotAnswered
      val conflict = conflictOf(ReadAfterRefusal.Failure, failure)
      expectNotConfirmed(conflict)
      conflict.getSuppressed.toSeq.filter(_ eq failure) should have size 1
    }
  }
}
