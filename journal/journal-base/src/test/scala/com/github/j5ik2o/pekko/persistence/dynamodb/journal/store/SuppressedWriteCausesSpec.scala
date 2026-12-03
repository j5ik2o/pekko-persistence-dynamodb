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
  DdbValue,
  Operation,
  OperationResult,
  RowKey
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.DuplicateJournalEventsException
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.JournalTestSupport
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ PartitionKey, PartitionKeyResolver }
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.Await
import scala.concurrent.duration._

object SuppressedWriteCausesSpec {

  /** The PutItem of the row `sequenceNr` failed without reaching the table. */
  final class PutNotApplied(val sequenceNr: Long)
      extends RuntimeException(s"injected: the PutItem of sequence number $sequenceNr was not applied")

  /** The GetItem that classifies the refused row `sequenceNr` failed. */
  final class ReadNotAnswered(val sequenceNr: Long)
      extends RuntimeException(s"injected: the GetItem of sequence number $sequenceNr failed")

  /** The DeleteItem of the undo of the row `sequenceNr` failed without reaching the table. */
  final class UndoNotApplied(val sequenceNr: Long)
      extends RuntimeException(s"injected: the DeleteItem of sequence number $sequenceNr was not applied")
}

/** Review of #1055: when a write fails with `DuplicateJournalEventsException` or with a `KeyConflict`, which rank above
  * a plain failure, the failures of the other rows are still in the failure, suppressed: the cause of every `Failed`
  * row, and the failed read of every refused row whose key could not be read.
  */
final class SuppressedWriteCausesSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {

  import JournalTestSupport.{ disabledBackoff, row, schema, sortKeyResolver }
  import SuppressedWriteCausesSpec._

  private implicit val system: ActorSystem = ActorSystem("suppressed-write-causes-spec")

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds)
    super.afterAll()
  }

  private val idA = PersistenceId("account-a")
  private val idB = PersistenceId("account-b")

  /** Every persistence id shares the key of each sequence number, so a row of `account-b` refuses one of `account-a`.
    */
  private val sharedPartitionKey: PartitionKeyResolver = new PartitionKeyResolver {
    override def resolve(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): PartitionKey =
      PartitionKey("shared")
  }

  /** Fails the PutItem of each sequence number in `putFailures` with its mapped throwable, the GetItem of each one in
    * `readFails`, and the DeleteItem of each one in `deleteFails`.
    */
  private final class FailingAdapter(
      delegate: InMemoryDdbAdapter,
      putFailures: Map[Long, () => Throwable],
      readFails: Set[Long],
      deleteFails: Set[Long] = Set.empty
  ) extends DdbClientAdapter {
    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = operation match {
      case put: Operation.Put =>
        put.item.get(schema.sequenceNr).collect { case DdbValue.Num(value) => value.toLong } match {
          case Some(seq) if putFailures.contains(seq) => Source.failed(putFailures(seq)())
          case _                                      => delegate.run(put)
        }
      case get: Operation.Get =>
        readFails.find(seq => keyOf(seq) == get.key) match {
          case Some(seq) => Source.failed(new ReadNotAnswered(seq))
          case None      => delegate.run(get)
        }
      case delete: Operation.Delete =>
        deleteFails.find(seq => keyOf(seq) == delete.key) match {
          case Some(seq) => Source.failed(new UndoNotApplied(seq))
          case None      => delegate.run(delete)
        }
      case other => delegate.run(other)
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = ()
  }

  private def storeOver(adapter: DdbClientAdapter): JournalRowStore =
    new JournalRowStore(
      schema = schema,
      partitionKeyResolver = sharedPartitionKey,
      sortKeyResolver = sortKeyResolver,
      adapter = adapter,
      queryBatchSize = 2,
      consistentRead = false,
      batchWriteLimit = 25,
      readBackoffConfig = disabledBackoff,
      writeBackoffConfig = disabledBackoff,
      headConfig = None
    )

  private def keyOf(sequenceNr: Long): RowKey =
    storeOver(new InMemoryDdbAdapter(Map.empty)).keyCodec
      .keyOf(idA, SequenceNumber(sequenceNr), sharedPartitionKey, sortKeyResolver)
      .toOption
      .get

  /** Seeds the rows, then writes the rows `sequenceNrs` (1 and 2 unless told) of `account-a` through an adapter that
    * fails as told.
    */
  private def failureOf(
      seeded: Seq[(PersistenceId, Long)],
      putFails: Set[Long],
      readFails: Set[Long],
      deleteFails: Set[Long] = Set.empty,
      sequenceNrs: Seq[Long] = Seq(1L, 2L)
  ): Throwable = {
    val table = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    seeded.foreach { case (id, seq) =>
      Await.result(storeOver(table).write(Seq(row(id, seq, s"another-write-$seq"))).runWith(Sink.ignore), 10.seconds)
    }
    Await.result(
      storeOver(
        new FailingAdapter(
          table,
          putFails.map(seq => seq -> (() => new PutNotApplied(seq))).toMap,
          readFails,
          deleteFails
        )
      )
        .write(sequenceNrs.map(seq => row(idA, seq, s"a$seq")))
        .runWith(Sink.ignore)
        .failed,
      10.seconds
    )
  }

  private def failureWithCustomPuts(
      seeded: Seq[(PersistenceId, Long)],
      putFailures: Map[Long, () => Throwable],
      deleteFails: Set[Long] = Set.empty,
      sequenceNrs: Seq[Long]
  ): Throwable = {
    val table = new InMemoryDdbAdapter(Map(schema.table -> Vector(schema.partitionKey, schema.sortKey)))
    seeded.foreach { case (id, seq) =>
      Await.result(storeOver(table).write(Seq(row(id, seq, s"another-write-$seq"))).runWith(Sink.ignore), 10.seconds)
    }
    Await.result(
      storeOver(new FailingAdapter(table, putFailures, Set.empty, deleteFails))
        .write(sequenceNrs.map(seq => row(idA, seq, s"a$seq")))
        .runWith(Sink.ignore)
        .failed,
      10.seconds
    )
  }

  private def suppressedPutFailures(failure: Throwable): Set[Long] =
    failure.getSuppressed.toSeq.collect { case put: PutNotApplied => put.sequenceNr }.toSet

  private def suppressedReadFailures(failure: Throwable): Set[Long] =
    failure.getSuppressed.toSeq.collect { case read: ReadNotAnswered => read.sequenceNr }.toSet

  "a write that fails with DuplicateJournalEventsException keeps in it, suppressed," - {

    "the cause of a row whose PutItem failed" in {
      val failure = failureOf(seeded = Seq(idA -> 1L), putFails = Set(2L), readFails = Set.empty)
      failure match {
        case duplicate: DuplicateJournalEventsException => duplicate.sequenceNrs shouldBe Seq(1L)
        case other                                      => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      suppressedPutFailures(failure) shouldBe Set(2L)
    }

    "the failed read of a refused row whose key could not be read" in {
      val failure = failureOf(seeded = Seq(idA -> 1L, idB -> 2L), putFails = Set.empty, readFails = Set(2L))
      failure match {
        case duplicate: DuplicateJournalEventsException => duplicate.sequenceNrs shouldBe Seq(1L)
        case other                                      => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      suppressedReadFailures(failure) shouldBe Set(2L)
    }
  }

  "a write that fails with the KeyConflict of its lowest refused row keeps in it, suppressed," - {

    "the cause of a row whose PutItem failed" in {
      val failure = failureOf(seeded = Seq(idB -> 1L), putFails = Set(2L), readFails = Set.empty)
      failure match {
        case conflict: JournalRowStoreException.KeyConflict =>
          conflict.sequenceNr shouldBe 1L
          conflict.conflictingPersistenceId shouldBe Some(idB.asString)
        case other => fail(s"expected the KeyConflict of 1, got $other")
      }
      suppressedPutFailures(failure) shouldBe Set(2L)
    }

    "the failed read of another refused row whose key could not be read" in {
      val failure = failureOf(seeded = Seq(idB -> 1L, idB -> 2L), putFails = Set.empty, readFails = Set(2L))
      failure match {
        case conflict: JournalRowStoreException.KeyConflict =>
          conflict.sequenceNr shouldBe 1L
          conflict.conflictingPersistenceId shouldBe Some(idB.asString)
        case other => fail(s"expected the KeyConflict of 1, got $other")
      }
      suppressedReadFailures(failure) shouldBe Set(2L)
    }
  }

  // --- exactly the failures of the other rows (S3 of the design, review of #1055) ----------------------------------

  /** One suppressed failure, by what failed and for which row. */
  private def described(failure: Throwable): (String, Long) = failure match {
    case put: PutNotApplied    => "PutItem"    -> put.sequenceNr
    case read: ReadNotAnswered => "GetItem"    -> read.sequenceNr
    case undo: UndoNotApplied  => "DeleteItem" -> undo.sequenceNr
    case other                 => fail(s"unexpected suppressed failure $other")
  }

  /** The suppressed failures are exactly `causes`, in any order, each once, and then exactly `undoFailures`: the set E
    * of S3 (the cause of every `Failed` row and the failed read of every `Unread` row, less the failure returned), and
    * after it the failures of the undo.
    */
  private def expectSuppressedExactly(
      failure: Throwable,
      causes: Set[(String, Long)],
      undoFailures: Set[(String, Long)] = Set.empty
  ): Unit = {
    val suppressed = failure.getSuppressed.toVector.map(described)
    withClue(s"the suppressed failures $suppressed: ") {
      suppressed.size shouldBe causes.size + undoFailures.size
      suppressed.take(causes.size).toSet shouldBe causes
      suppressed.drop(causes.size).toSet shouldBe undoFailures
    }
  }

  "a write that fails with DuplicateJournalEventsException suppresses exactly" - {

    "the cause of every Failed row and the failed read of every Unread row, and nothing else" in {
      val failure = failureOf(
        seeded = Seq(idA -> 1L, idB -> 2L, idB -> 3L),
        putFails = Set(4L, 5L),
        readFails = Set(2L),
        sequenceNrs = 1L to 6L
      )
      failure match {
        case duplicate: DuplicateJournalEventsException => duplicate.sequenceNrs shouldBe Seq(1L)
        case other                                      => fail(s"expected DuplicateJournalEventsException, got $other")
      }
      // The row of another id under 3 is a KeyConflict that ranks below the duplicate; it adds no failure of its own.
      expectSuppressedExactly(failure, Set("GetItem" -> 2L, "PutItem" -> 4L, "PutItem" -> 5L))
    }

    "the failures of the other rows first, and then the failures of the undo" in {
      val failure = failureOf(
        seeded = Seq(idA -> 1L),
        putFails = Set(2L),
        readFails = Set.empty,
        deleteFails = Set(3L, 4L),
        sequenceNrs = 1L to 4L
      )
      failure shouldBe a[DuplicateJournalEventsException]
      expectSuppressedExactly(failure, Set("PutItem" -> 2L), undoFailures = Set("DeleteItem" -> 3L, "DeleteItem" -> 4L))
    }
  }

  "a write that fails with the KeyConflict of its lowest refused row suppresses exactly" - {

    "the cause of every Failed row and the failed read of every Unread row, and nothing else" in {
      val failure = failureOf(
        seeded = Seq(idB -> 1L, idB -> 2L, idB -> 3L),
        putFails = Set(4L),
        readFails = Set(3L),
        sequenceNrs = 1L to 5L
      )
      failure match {
        case conflict: JournalRowStoreException.KeyConflict =>
          conflict.sequenceNr shouldBe 1L
          conflict.conflictingPersistenceId shouldBe Some(idB.asString)
        case other => fail(s"expected the KeyConflict of 1, got $other")
      }
      // The row of another id under 2 is a KeyConflict too; it adds no failure of its own.
      expectSuppressedExactly(failure, Set("GetItem" -> 3L, "PutItem" -> 4L))
    }

    "the failed read of the returned row itself when that row is Unread" in {
      val failure = failureOf(
        seeded = Seq(idB -> 1L, idB -> 2L),
        putFails = Set(3L),
        readFails = Set(1L, 2L),
        sequenceNrs = 1L to 4L
      )
      failure match {
        case conflict: JournalRowStoreException.KeyConflict =>
          conflict.sequenceNr shouldBe 1L
          conflict.conflictingPersistenceId shouldBe None
        case other => fail(s"expected the KeyConflict of 1, got $other")
      }
      expectSuppressedExactly(failure, Set("GetItem" -> 1L, "GetItem" -> 2L, "PutItem" -> 3L))
    }

    "nothing when every other refused row is a row of another id and no row failed" in {
      val failure = failureOf(seeded = Seq(idB -> 1L, idB -> 2L), putFails = Set.empty, readFails = Set.empty)
      failure match {
        case conflict: JournalRowStoreException.KeyConflict => conflict.sequenceNr shouldBe 1L
        case other                                          => fail(s"expected the KeyConflict of 1, got $other")
      }
      expectSuppressedExactly(failure, Set.empty)
    }

    "the failures of the other rows first, and then the failures of the undo" in {
      val failure = failureOf(
        seeded = Seq(idB -> 1L),
        putFails = Set.empty,
        readFails = Set.empty,
        deleteFails = Set(3L),
        sequenceNrs = 1L to 3L
      )
      failure shouldBe a[JournalRowStoreException.KeyConflict]
      expectSuppressedExactly(failure, Set.empty, undoFailures = Set("DeleteItem" -> 3L))
    }
  }

  "a write that fails with the cause of its lowest Failed row suppresses exactly" - {

    "the causes of the other Failed rows, and then the failures of the undo" in {
      val failure = failureOf(
        seeded = Seq.empty,
        putFails = Set(2L, 3L, 5L),
        readFails = Set.empty,
        deleteFails = Set(4L),
        sequenceNrs = 1L to 5L
      )
      failure.getCause match {
        case put: PutNotApplied =>
          put.sequenceNr shouldBe 2L
          put.getSuppressed shouldBe empty
        case other => fail(s"expected the failure of the PutItem of 2 as cause, got $other")
      }
      expectSuppressedExactly(failure, Set("PutItem" -> 3L, "PutItem" -> 5L), undoFailures = Set("DeleteItem" -> 4L))
    }
  }

  // --- reused failure exceptions (#1059) ---------------------------------------------------------------------------

  "a write that fails with a reused exception instance" - {

    "does not mutate the reused exception or leak other-row failures across writes" in {
      val shared = new PutNotApplied(1L)

      val failure1 = failureWithCustomPuts(
        seeded = Seq.empty,
        putFailures = Map(1L -> (() => shared), 2L -> (() => new PutNotApplied(2L))),
        sequenceNrs = Seq(1L, 2L)
      )
      (failure1.getCause eq shared) shouldBe true
      expectSuppressedExactly(failure1, Set("PutItem" -> 2L))
      shared.getSuppressed shouldBe empty

      val failure2 = failureWithCustomPuts(
        seeded = Seq.empty,
        putFailures = Map(1L -> (() => shared)),
        sequenceNrs = Seq(1L)
      )
      (failure2 eq shared) shouldBe true
      failure2.getSuppressed shouldBe empty

      val failure3 = failureWithCustomPuts(
        seeded = Seq.empty,
        putFailures = Map(1L -> (() => shared), 2L -> (() => new PutNotApplied(3L))),
        sequenceNrs = Seq(1L, 2L)
      )
      (failure3.getCause eq shared) shouldBe true
      expectSuppressedExactly(failure3, Set("PutItem" -> 3L))
      shared.getSuppressed shouldBe empty
    }

    "does not mutate the reused exception or leak undo failures across writes" in {
      val shared = new PutNotApplied(1L)

      val failure1 = failureWithCustomPuts(
        seeded = Seq.empty,
        putFailures = Map(1L -> (() => shared)),
        deleteFails = Set(1L),
        sequenceNrs = Seq(1L)
      )
      (failure1.getCause eq shared) shouldBe true
      expectSuppressedExactly(failure1, Set.empty, undoFailures = Set("DeleteItem" -> 1L))
      shared.getSuppressed shouldBe empty

      val failure2 = failureWithCustomPuts(
        seeded = Seq.empty,
        putFailures = Map(1L -> (() => shared)),
        deleteFails = Set.empty,
        sequenceNrs = Seq(1L)
      )
      (failure2 eq shared) shouldBe true
      failure2.getSuppressed shouldBe empty
    }

    "returns the reused exception unwrapped when every failed row shares it and undo succeeds" in {
      val shared = new PutNotApplied(1L)

      val failure = failureWithCustomPuts(
        seeded = Seq.empty,
        putFailures = Map(1L -> (() => shared), 2L -> (() => shared)),
        sequenceNrs = Seq(1L, 2L)
      )
      (failure eq shared) shouldBe true
      shared.getSuppressed shouldBe empty
    }

    "preserves DuplicateJournalEventsException and KeyConflict without mutating a reused suppressed exception" in {
      val shared = new PutNotApplied(2L)

      val dup1 = failureWithCustomPuts(
        seeded = Seq(idA -> 1L),
        putFailures = Map(2L -> (() => shared)),
        deleteFails = Set(3L),
        sequenceNrs = Seq(1L, 2L, 3L)
      )
      dup1 shouldBe a[DuplicateJournalEventsException]
      expectSuppressedExactly(dup1, Set("PutItem" -> 2L), undoFailures = Set("DeleteItem" -> 3L))
      shared.getSuppressed shouldBe empty

      val dup2 = failureWithCustomPuts(
        seeded = Seq(idA -> 1L),
        putFailures = Map(2L -> (() => shared)),
        deleteFails = Set.empty,
        sequenceNrs = Seq(1L, 2L, 3L)
      )
      dup2 shouldBe a[DuplicateJournalEventsException]
      (dup2 ne dup1) shouldBe true
      expectSuppressedExactly(dup2, Set("PutItem" -> 2L))
      shared.getSuppressed shouldBe empty

      val conflict1 = failureWithCustomPuts(
        seeded = Seq(idB -> 1L),
        putFailures = Map(2L -> (() => shared)),
        deleteFails = Set(3L),
        sequenceNrs = Seq(1L, 2L, 3L)
      )
      conflict1 shouldBe a[JournalRowStoreException.KeyConflict]
      expectSuppressedExactly(conflict1, Set("PutItem" -> 2L), undoFailures = Set("DeleteItem" -> 3L))
      shared.getSuppressed shouldBe empty

      val conflict2 = failureWithCustomPuts(
        seeded = Seq(idB -> 1L),
        putFailures = Map(2L -> (() => shared)),
        deleteFails = Set.empty,
        sequenceNrs = Seq(1L, 2L, 3L)
      )
      conflict2 shouldBe a[JournalRowStoreException.KeyConflict]
      (conflict2 ne conflict1) shouldBe true
      expectSuppressedExactly(conflict2, Set("PutItem" -> 2L))
      shared.getSuppressed shouldBe empty
    }

    "retains suppressed causes even when the reused exception has suppression disabled" in {
      val shared = new RuntimeException("no-suppression", null, false, false) {}

      val failure = failureWithCustomPuts(
        seeded = Seq.empty,
        putFailures = Map(1L -> (() => shared), 2L -> (() => new PutNotApplied(2L))),
        sequenceNrs = Seq(1L, 2L)
      )
      (failure.getCause eq shared) shouldBe true
      expectSuppressedExactly(failure, Set("PutItem" -> 2L))
      shared.getSuppressed shouldBe empty
    }
  }
}
