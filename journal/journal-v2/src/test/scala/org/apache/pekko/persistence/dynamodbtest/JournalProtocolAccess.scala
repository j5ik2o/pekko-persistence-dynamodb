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
package org.apache.pekko.persistence.dynamodbtest

import org.apache.pekko.actor.{ ActorRef, ActorSystem }
import org.apache.pekko.persistence.{ AtomicWrite, DeleteMessagesSuccess, JournalProtocol, Persistence, PersistentRepr }

/** `JournalProtocol` is private to `org.apache.pekko.persistence`, so a test of the journal plugin reaches it here. */
object JournalProtocolAccess {

  /** The journal plugin actor of the default journal of `system`, started if it is not running yet. */
  def journalOf(system: ActorSystem): ActorRef = Persistence(system).journalFor(null)

  def write(persistenceId: String, sequenceNr: Long, payload: Any, replyTo: ActorRef): Any =
    JournalProtocol.WriteMessages(
      Vector(AtomicWrite(PersistentRepr(payload, sequenceNr, persistenceId, writerUuid = "headless-writer"))),
      replyTo,
      1
    )

  def writeSuccessful: Any = JournalProtocol.WriteMessagesSuccessful

  /** One `WriteMessages` with one `AtomicWrite` of `events`, all of one writer. */
  def writeAtomically(persistenceId: String, events: Seq[(Long, Any)], writerUuid: String, replyTo: ActorRef): Any =
    JournalProtocol.WriteMessages(
      Vector(AtomicWrite(events.map { case (sequenceNr, payload) =>
        PersistentRepr(payload, sequenceNr, persistenceId, writerUuid = writerUuid)
      }.toVector)),
      replyTo,
      1
    )

  /** One `WriteMessages` with one `AtomicWrite` for each element of `atomicWrites`, all of one writer. */
  def writeMessages(
      persistenceId: String,
      atomicWrites: Seq[Seq[(Long, Any)]],
      writerUuid: String,
      replyTo: ActorRef
  ): Any =
    JournalProtocol.WriteMessages(
      atomicWrites.map { events =>
        AtomicWrite(events.map { case (sequenceNr, payload) =>
          PersistentRepr(payload, sequenceNr, persistenceId, writerUuid = writerUuid)
        }.toVector)
      }.toVector,
      replyTo,
      1
    )

  /** The cause of a `WriteMessagesFailed`, the failure of the whole write. */
  def writeFailure(message: Any): Option[Throwable] = message match {
    case JournalProtocol.WriteMessagesFailed(cause, _) => Some(cause)
    case _                                             => None
  }

  /** Whether `message` is the reply of one event that failed to be stored, not of one that was rejected. */
  def isWriteMessageFailure(message: Any): Boolean = message.isInstanceOf[JournalProtocol.WriteMessageFailure]

  def isWriteMessageSuccess(message: Any): Boolean = message.isInstanceOf[JournalProtocol.WriteMessageSuccess]

  def replay(persistenceId: String, to: ActorRef): Any =
    JournalProtocol.ReplayMessages(1L, Long.MaxValue, Long.MaxValue, persistenceId, to)

  def deleteTo(persistenceId: String, toSequenceNr: Long, to: ActorRef): Any =
    JournalProtocol.DeleteMessagesTo(persistenceId, toSequenceNr, to)

  def deleteSuccess(toSequenceNr: Long): Any = DeleteMessagesSuccess(toSequenceNr)

  def recoverySuccess(highestSequenceNr: Long): Any = JournalProtocol.RecoverySuccess(highestSequenceNr)

  /** The cause of a `ReplayMessagesFailure`, the failure of a replay. */
  def replayFailure(message: Any): Option[Throwable] = message match {
    case JournalProtocol.ReplayMessagesFailure(cause) => Some(cause)
    case _                                            => None
  }

  def replayedPayload(message: Any): Option[Any] = message match {
    case JournalProtocol.ReplayedMessage(repr) => Some(repr.payload)
    case _                                     => None
  }
}
