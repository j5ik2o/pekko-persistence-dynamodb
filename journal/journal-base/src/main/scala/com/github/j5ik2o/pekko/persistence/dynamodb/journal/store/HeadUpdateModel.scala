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

import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{ AttributeMap, AttributeName, ConditionFailure, DdbValue }

import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ Revision, SequenceNumber }

import scala.util.Try

/** A JournalHead item that was read, with every attribute the update needs already checked.
  *
  * An item that does not have this shape was not written by the plugin or the migration tool, so `parse` reports it as
  * a plain message that the caller turns into an illegal state instead of guessing a value.
  */
private[store] final case class ObservedHead(
    item: AttributeMap,
    sequenceNr: SequenceNumber,
    revision: Option[Revision],
    events: Vector[ObservedHead.Event]
) {

  def revisionOrZero: Revision = revision.getOrElse(Revision.MinValue)

  /** The head only moves forward: a write raises `sequence-nr` and an update raises `revision`. */
  def isBehind(previous: ObservedHead): Boolean =
    sequenceNr < previous.sequenceNr || (sequenceNr == previous.sequenceNr && revisionOrZero < previous.revisionOrZero)

}

private[store] object ObservedHead {

  final case class Event(sequenceNr: SequenceNumber, entries: Vector[(String, DdbValue)], message: Vector[Byte]) {

    def withMessage(messageName: String, value: Vector[Byte]): Event =
      copy(
        entries = entries.map {
          case (name, _) if name == messageName => name -> DdbValue.Bin(value)
          case entry                            => entry
        },
        message = value
      )

    def toValue: DdbValue = DdbValue.M(entries)

  }

  final case class Names(
      sequenceNr: AttributeName,
      events: AttributeName,
      revision: AttributeName,
      eventSequenceNr: String,
      eventMessage: String
  )

  private def nonNegativeLong(value: BigDecimal, field: String): Either[String, Long] = {
    if (value < 0 || value > Long.MaxValue) Left(s"`$field` is outside the non-negative Long range")
    else Try(value.toLongExact).toEither.left.map(_ => s"`$field` is not a whole number")
  }

  def parse(item: AttributeMap, names: Names): Either[String, ObservedHead] =
    for {
      sequenceNr <- item.get(names.sequenceNr) match {
        case Some(DdbValue.Num(value)) =>
          nonNegativeLong(value, names.sequenceNr.value).flatMap(SequenceNumber.fromLong)
        case Some(other) => Left(s"`${names.sequenceNr.value}` is not a number: $other")
        case None        => Left(s"`${names.sequenceNr.value}` is missing")
      }
      revision <- item.get(names.revision) match {
        case Some(DdbValue.Num(value)) =>
          nonNegativeLong(value, names.revision.value).flatMap(Revision.fromLong).map(Some(_))
        case Some(other) => Left(s"`${names.revision.value}` is not a number: $other")
        case None        => Right(None)
      }
      rawEvents <- item.get(names.events) match {
        case Some(DdbValue.L(values)) => Right(values)
        case Some(other)              => Left(s"`${names.events.value}` is not a list: $other")
        case None                     => Left(s"`${names.events.value}` is missing")
      }
      events <- rawEvents.foldLeft[Either[String, Vector[Event]]](Right(Vector.empty)) { (acc, raw) =>
        acc.flatMap(events => parseEvent(raw, names).map(events :+ _))
      }
    } yield ObservedHead(item, sequenceNr, revision, events)

  private def parseEvent(raw: DdbValue, names: Names): Either[String, Event] =
    raw match {
      case DdbValue.M(entries) =>
        val sequenceNr = entries.collectFirst {
          case (name, DdbValue.Num(value)) if name == names.eventSequenceNr => value
        }
        val message = entries.collectFirst { case (name, DdbValue.Bin(value)) if name == names.eventMessage => value }
        (sequenceNr, message) match {
          case (Some(value), Some(bytes)) =>
            nonNegativeLong(value, s"${names.events.value}.${names.eventSequenceNr}")
              .flatMap(SequenceNumber.fromLong).map(Event(_, entries, bytes))
          case _ =>
            Left(
              s"an element of `${names.events.value}` has no numeric `${names.eventSequenceNr}` or binary `${names.eventMessage}`"
            )
        }
      case other =>
        Left(s"an element of `${names.events.value}` is not a map: $other")
    }

}

/** The cancellation reason codes that the update path and the write path of a JournalHead act on. */
private[dynamodb] object CancellationCodes {

  val ConditionalCheckFailed = "ConditionalCheckFailed"

  /** Other transactions touch the same items, or DynamoDB throttled the request. Trying again later can succeed. */
  val Contention: Set[String] = Set("TransactionConflict", "ThrottlingError", "ProvisionedThroughputExceeded")

}

/** Why DynamoDB cancelled the transaction of an update, as the store acts on it.
  *
  * Index 0 of the transaction is the journal row and index 1 is the JournalHead item.
  */
private[store] sealed trait UpdateCancellation

private[store] object UpdateCancellation {

  /** The journal row does not exist or is deleted. The store reads the row to tell which. */
  case object RowConditionFailed extends UpdateCancellation

  /** The `sequence-nr` or the `revision` of the head is not the one that was read. */
  case object HeadChanged extends UpdateCancellation

  /** Other transactions touch the same items, or DynamoDB throttled the request. Trying again later can succeed. */
  final case class Contended(code: String) extends UpdateCancellation

  /** A reason that this code does not know how to recover from. */
  final case class Unknown(reasons: Vector[ConditionFailure]) extends UpdateCancellation

  private val ConditionalCheckFailed = CancellationCodes.ConditionalCheckFailed
  private val JournalRowIndex        = 0
  private val HeadIndex              = 1

  def classify(reasons: Vector[ConditionFailure]): UpdateCancellation = {
    val failed = reasons.collect { case ConditionFailure(index, code) if code != "None" => (index, code) }
    if (failed.contains((JournalRowIndex, ConditionalCheckFailed))) RowConditionFailed
    else if (failed.contains((HeadIndex, ConditionalCheckFailed))) HeadChanged
    else
      failed
        .collectFirst { case (_, code) if CancellationCodes.Contention.contains(code) => Contended(code) }
        .getOrElse(Unknown(reasons.filter(_.code != "None")))
  }

}
