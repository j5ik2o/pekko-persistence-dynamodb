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
package com.github.j5ik2o.pekko.persistence.dynamodb.ddb.internal

import com.github.j5ik2o.pekko.persistence.dynamodb.ddb._
import org.apache.pekko.NotUsed
import org.apache.pekko.stream.scaladsl.Source

import scala.util.Try

/** The journal columns that the hard-delete plan of one event is derived from: the composite key, the event identity,
  * the deleted flag, the body, and the columns that emptying a live row rewrites or removes.
  */
private[dynamodb] final case class HardDeleteColumns(
    hash: AttributeName,
    sort: AttributeName,
    pid: AttributeName,
    seq: AttributeName,
    deleted: AttributeName,
    body: AttributeName,
    order: AttributeName,
    tags: AttributeName,
    token: AttributeName
)

/** One action of a hard-delete plan. The leaves are internal: a caller of the public transaction algebra never sees
  * them, and the check-only leaf exists only here.
  */
private[dynamodb] sealed trait HardDeleteSlot

private[dynamodb] object HardDeleteSlot {
  final case class ConditionCheck(key: RowKey, condition: Condition) extends HardDeleteSlot
  final case class PutTombstone(put: TransactItem.Put) extends HardDeleteSlot
  final case class EmptyLive(update: TransactItem.Update) extends HardDeleteSlot
  final case class DeleteCopy(delete: TransactItem.Delete) extends HardDeleteSlot
}

/** The validated, immutable plan of the one transaction that keeps the highest row of a hard delete (design 5.8, rule
  * M11.6 of PPD 2.0.0). Construction derives the slots from the frozen known keys and the strongly read image or
  * explicit absence of each key, and rejects anything that does not correspond exactly: a different table, a key
  * without exactly the two key attributes, a duplicate physical key, a missing or extra observation, an image whose key
  * attributes, persistence id or sequence number disagree, a row that is neither live, an empty tombstone nor a
  * body-carrying soft-deleted row, an image over the single-item bound, or a plan over the item count or aggregate size
  * bound. There is no constructor, copy or factory that takes caller-chosen slots.
  */
private[dynamodb] final class HardDeletePlan private (
    table: TableName,
    columns: HardDeleteColumns,
    pid: String,
    seq: Long,
    known: Vector[RowKey],
    observations: Vector[(RowKey, Option[AttributeMap])]
) {

  val slots: Vector[HardDeleteSlot] = HardDeletePlan.derive(table, columns, pid, seq, known, observations)
}

private[dynamodb] object HardDeletePlan {

  def prepare(
      table: TableName,
      columns: HardDeleteColumns,
      pid: String,
      seq: Long,
      known: Vector[RowKey],
      observations: Vector[(RowKey, Option[AttributeMap])]
  ): Either[Throwable, HardDeletePlan] =
    Try(new HardDeletePlan(table, columns, pid, seq, known, observations)).toEither

  private sealed trait Observed
  private case object Absent extends Observed
  private case object Live extends Observed
  private case object EmptyTombstone extends Observed
  private case object SoftWithBody extends Observed

  private def physical(key: RowKey): (TableName, AttributeMap) = key.table -> key.values.sorted

  private def derive(
      table: TableName,
      columns: HardDeleteColumns,
      pid: String,
      seq: Long,
      known: Vector[RowKey],
      observations: Vector[(RowKey, Option[AttributeMap])]
  ): Vector[HardDeleteSlot] = {
    if (known.size < 2 || known.size > ItemSize.MaxItemsPerTransaction) {
      throw new IllegalArgumentException(
        s"a hard-delete plan carries ${known.size} known keys, outside the range of 2 to ${ItemSize.MaxItemsPerTransaction}"
      )
    }
    known.foreach { key =>
      if (key.table != table) {
        throw new IllegalArgumentException(s"a known key belongs to table '${key.table.value}', not '${table.value}'")
      }
      if (key.values.names.toSet != Set(columns.hash, columns.sort)) {
        throw new IllegalArgumentException("a known key does not carry exactly the journal key attributes")
      }
    }
    if (known.map(physical).distinct.size != known.size) {
      throw new IllegalArgumentException("the known keys of a hard-delete plan contain a duplicate physical key")
    }
    if (
      observations.size != known.size || observations.map { case (key, _) => physical(key) }.toSet != known
        .map(physical).toSet
    ) {
      throw new IllegalArgumentException("the observations of a hard-delete plan do not correspond to its known keys")
    }
    val byKey = observations.map { case (key, image) => physical(key) -> image }.toMap

    def eqColumn(name: AttributeName, value: DdbValue): Condition =
      Condition.Compare(Operand.Column(name), CompareOp.Eq, Operand.Literal(value))

    def sameEvent: Condition =
      Condition.And(eqColumn(columns.pid, DdbValue.Str(pid)), eqColumn(columns.seq, DdbValue.Num(BigDecimal(seq))))

    def deletedIs(flag: Boolean): Condition = eqColumn(columns.deleted, DdbValue.Bool(flag))

    def bodyEmpty: Condition =
      Condition.Compare(Operand.Column(columns.body), CompareOp.Eq, Operand.Literal(DdbValue.Bin(Vector.empty)))

    def bodyNonEmpty: Condition =
      Condition.Compare(Operand.Column(columns.body), CompareOp.Gt, Operand.Literal(DdbValue.Bin(Vector.empty)))

    def stateCondition(observed: Observed): Condition = observed match {
      case Absent         => Condition.AttributeNotExists(columns.hash)
      case Live           => Condition.And(Condition.And(sameEvent, deletedIs(false)), bodyNonEmpty)
      case EmptyTombstone => Condition.And(Condition.And(sameEvent, deletedIs(true)), bodyEmpty)
      case SoftWithBody   => Condition.And(Condition.And(sameEvent, deletedIs(true)), bodyNonEmpty)
    }

    val classified: Vector[(RowKey, Observed, Option[AttributeMap])] = known.map { key =>
      val image = byKey(physical(key))
      image match {
        case None => (key, Absent, None)
        case Some(item) =>
          val keyAgrees = key.values.entries.forall { case (name, value) => item.get(name).contains(value) }
          if (!keyAgrees) {
            throw new IllegalStateException("the observed image does not belong to its known key")
          }
          if (
            !item.get(columns.pid).contains(DdbValue.Str(pid)) || !item
              .get(columns.seq).contains(DdbValue.Num(BigDecimal(seq)))
          ) {
            throw new IllegalStateException("the observed image belongs to a different event than the hard-delete plan")
          }
          val observed = (item.get(columns.deleted), item.get(columns.body)) match {
            case (Some(DdbValue.Bool(false)), Some(DdbValue.Bin(bytes))) if bytes.nonEmpty => Live
            case (Some(DdbValue.Bool(true)), Some(DdbValue.Bin(bytes))) if bytes.isEmpty   => EmptyTombstone
            case (Some(DdbValue.Bool(true)), Some(DdbValue.Bin(bytes))) if bytes.nonEmpty  => SoftWithBody
            case _ =>
              throw new IllegalStateException(
                "the observed image is neither a live row, an empty tombstone nor a soft-deleted row"
              )
          }
          (key, observed, image)
      }
    }

    val tombstoneItem: AttributeMap =
      AttributeMap.of(
        columns.pid     -> DdbValue.Str(pid),
        columns.seq     -> DdbValue.Num(BigDecimal(seq)),
        columns.deleted -> DdbValue.Bool(true),
        columns.body    -> DdbValue.Bin(Vector.empty),
        columns.order   -> DdbValue.Num(BigDecimal(0))
      )

    def tombstoneFor(key: RowKey): AttributeMap =
      AttributeMap(key.values.entries ++ tombstoneItem.entries.filterNot { case (name, _) =>
        key.values.contains(name)
      })

    val emptyingUpdates: Vector[AttributeUpdate] = Vector(
      AttributeUpdate.Set(columns.deleted, DdbValue.Bool(true)),
      AttributeUpdate.Set(columns.body, DdbValue.Bin(Vector.empty)),
      AttributeUpdate.Remove(columns.tags),
      AttributeUpdate.Remove(columns.token)
    )

    def emptied(item: AttributeMap): AttributeMap =
      item
        .updated(columns.deleted, DdbValue.Bool(true))
        .updated(columns.body, DdbValue.Bin(Vector.empty))
        .removed(columns.tags)
        .removed(columns.token)

    val softKeys      = classified.collect { case (key, SoftWithBody, _) => key }
    val tombstoneKeys = classified.collect { case (key, EmptyTombstone, _) => key }
    val liveKeys      = classified.collect { case (key, Live, _) => key }

    val slots: Vector[HardDeleteSlot] =
      if (softKeys.nonEmpty || tombstoneKeys.nonEmpty) {
        val keeper = if (softKeys.nonEmpty) softKeys.head else tombstoneKeys.head
        classified.map { case (key, observed, _) =>
          if (key == keeper || observed == SoftWithBody || observed == Absent) {
            HardDeleteSlot.ConditionCheck(key, stateCondition(observed))
          } else {
            HardDeleteSlot.DeleteCopy(TransactItem.Delete(table, key, Some(stateCondition(observed))))
          }
        }
      } else if (liveKeys.nonEmpty) {
        val keeper = liveKeys.head
        classified.map { case (key, observed, _) =>
          if (key == keeper) {
            HardDeleteSlot.EmptyLive(TransactItem.Update(table, key, emptyingUpdates, Some(stateCondition(Live))))
          } else {
            HardDeleteSlot.ConditionCheck(key, stateCondition(observed))
          }
        }
      } else {
        val current = known.head
        classified.map { case (key, _, _) =>
          if (key == current) {
            HardDeleteSlot.PutTombstone(
              TransactItem.Put(table, tombstoneFor(key), Some(Condition.AttributeNotExists(columns.hash)))
            )
          } else {
            HardDeleteSlot.ConditionCheck(key, Condition.AttributeNotExists(columns.hash))
          }
        }
      }

    val imageByKey = classified.map { case (key, _, image) => key -> image }.toMap
    var totalSize  = 0L
    slots.foreach {
      case HardDeleteSlot.PutTombstone(put) =>
        val size = ItemSize.of(put.item).toLong
        if (size > ItemSize.MaxItemSizeBytes) {
          throw new IllegalStateException(
            s"the tombstone item of a hard-delete plan has a size of $size bytes, more than the limit of ${ItemSize.MaxItemSizeBytes} bytes"
          )
        }
        totalSize += size
      case HardDeleteSlot.EmptyLive(update) =>
        val image = imageByKey(update.key).getOrElse(AttributeMap.empty)
        val size  = math.max(ItemSize.of(image), ItemSize.of(emptied(image))).toLong
        totalSize += size
      case HardDeleteSlot.DeleteCopy(delete) =>
        totalSize += imageByKey(delete.key).map(item => ItemSize.of(item).toLong).getOrElse(0L)
      case HardDeleteSlot.ConditionCheck(key, _) =>
        totalSize += imageByKey(key).map(item => ItemSize.of(item).toLong).getOrElse(0L)
    }
    classified.foreach { case (_, _, image) =>
      image.foreach { item =>
        val size = ItemSize.of(item)
        if (size > ItemSize.MaxItemSizeBytes) {
          throw new IllegalStateException(
            s"a known row of a hard-delete plan has a size of $size bytes, more than the limit of ${ItemSize.MaxItemSizeBytes} bytes"
          )
        }
      }
    }
    if (totalSize > ItemSize.MaxTransactionSizeBytes) {
      throw new IllegalStateException(
        s"the known rows of a hard-delete plan have a total size of $totalSize bytes, more than the transaction size limit of ${ItemSize.MaxTransactionSizeBytes} bytes"
      )
    }
    slots
  }
}

/** The internal transport that sends one validated hard-delete plan. Only the standard v1 and v2 journal bindings
  * provide it, through the `forHardDelete` wrapper of their client adapters.
  */
private[dynamodb] trait HardDeleteTransport {
  private[dynamodb] def confirm(plan: HardDeletePlan): Source[OperationResult, NotUsed]
}

/** Sends a hard-delete plan through the internal transport of the adapter the journal binding wrapped. An adapter
  * without that transport fails before anything is sent.
  */
private[dynamodb] object HardDeleteExecutor {

  def run(adapter: DdbClientAdapter, plan: HardDeletePlan): Source[OperationResult, NotUsed] = adapter match {
    case transport: HardDeleteTransport => transport.confirm(plan)
    case _ =>
      Source.failed(
        new UnsupportedOperationException(
          "this client does not support the hard-delete transaction that keeps the highest sequence number"
        )
      )
  }
}
