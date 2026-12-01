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

/** Base class of the failures the journal write queue raises before a write reaches its row driver.
  *
  * The queue is a bounded buffer, so it can refuse a write without sending anything to DynamoDB. Each subclass is a
  * distinct reason, so that a caller can tell "the buffer is full" apart from "the queue is closed" or "too many offers
  * are waiting". Pekko still fails the write and stops the actor through `onPersistFailure`; the type is available to
  * the log and to that callback.
  */
sealed abstract class JournalWriteQueueException(message: String, cause: Throwable)
    extends RuntimeException(message, cause)

/** The write was refused because the queue buffer was full.
  *
  * Nothing was sent to DynamoDB. With a drop overflow strategy the queue keeps running, so a retry after the buffer
  * drains can succeed. With the default fail strategy the queue stops, so the plugin must restart.
  */
final class JournalWriteQueueFullException(val bufferSize: Int, cause: Throwable = null)
    extends JournalWriteQueueException(JournalWriteQueueFullException.message(bufferSize), cause)

private[dynamodb] object JournalWriteQueueFullException {

  private val SettingsGuidance: String =
    "check the queue-buffer-size and queue-overflow-strategy settings"

  /** The 2.0.0 wording for `queue-buffer-size = 0`, which a `BoundedSourceQueue` cannot hold, so `dropnew` reads it as 1.
    */
  private[dynamodb] val DropNewZeroBuffer: String =
    "queue-buffer-size = 0, which pekko-persistence-dynamodb 2.0.0 reads as 1 with " +
    "queue-overflow-strategy = \"dropnew\""

  /** The note of the exception that this thread is building, set only by [[forDropNewZeroBuffer]].
    *
    * The constructor signature, the public surface and the binary compatibility of 1.5.0 are fixed, so the wording is
    * chosen while `message` runs and the exception cannot take it afterwards. A thread-local keeps the note of one
    * factory call out of an exception that another thread builds at the same time.
    */
  private val noteForTheExceptionBeingBuilt: ThreadLocal[String] = new ThreadLocal[String]

  def message(bufferSize: Int): String = {
    val base =
      s"Failed to enqueue journal row batch write, the queue buffer was full ($bufferSize elements); $SettingsGuidance"
    val note = noteForTheExceptionBeingBuilt.get()
    if (bufferSize == 0 && note != null) s"$base; $note" else base
  }

  /** Builds the exception with the 2.0.0 wording of `dropnew` and `queue-buffer-size = 0`. Only that pair uses it: a
    * size of 0 with `fail` or any other strategy keeps the base wording.
    */
  def forDropNewZeroBuffer(): JournalWriteQueueFullException = {
    noteForTheExceptionBeingBuilt.set(DropNewZeroBuffer)
    try new JournalWriteQueueFullException(0)
    finally noteForTheExceptionBeingBuilt.remove()
  }
}

/** The write was refused because the queue is closed.
  *
  * The queue was disposed, or its stream terminated abnormally. The cause holds the `StreamDetachedException` when the
  * queue was detached. The write succeeds only after the plugin restarts.
  */
final class JournalWriteQueueClosedException(cause: Throwable = null)
    extends JournalWriteQueueException("Failed to enqueue journal row batch write, the queue was closed", cause)

/** The write was refused because too many writes were already waiting for the queue to accept them.
  *
  * With the backpressure overflow strategy a full buffer holds an offer back instead of refusing it, and the queue
  * accepts only a bounded number of such concurrent offers. Nothing was sent to DynamoDB and the queue keeps running,
  * so a retry after the in-flight writes drain can succeed. The cause holds the `IllegalStateException` from Pekko.
  */
final class JournalWriteQueueBusyException(cause: Throwable = null)
    extends JournalWriteQueueException(
      "Failed to enqueue journal row batch write, too many writes were waiting for the queue (backpressure); " +
      "retry after the in-flight writes complete",
      cause
    )
