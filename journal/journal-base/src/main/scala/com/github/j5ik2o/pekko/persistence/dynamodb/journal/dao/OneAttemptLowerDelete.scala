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

import org.apache.pekko.NotUsed
import org.apache.pekko.stream.scaladsl.Source
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{
  AttributeMap,
  CapabilityProfile,
  DdbClientAdapter,
  Operation,
  OperationResult
}
import scala.util.control.NonFatal

/** The dedicated one-attempt transport of the lower deletes of a hard delete (the lower-delete decision of PR #1077),
  * built lazily: the dedicated client and the resources it owns are acquired on the first lower delete that actually
  * runs, so a binding that never deletes a lower row never allocates them. A failed acquisition is not kept: the
  * creation function unwinds whatever it had acquired before it throws, and the next lower delete tries again. Only a
  * standard binding that owns the ordinary client it created arranges this transport, through the internal construction
  * path of its driver factory; the public driver constructor cannot establish that provenance and never installs it.
  * Acquisition and closure are resolved under the same synchronization boundary: the transport distinguishes never
  * acquired, acquired and permanently closed. A lower delete that was admitted before disposal but reaches the
  * acquisition only after it fails instead of building a new client, and an acquisition that won the race is released
  * exactly once.
  */
private[dynamodb] final class OneAttemptLowerDelete(create: () => (DdbClientAdapter, () => Unit))
    extends DdbClientAdapter {

  private var acquired: Option[(DdbClientAdapter, () => Unit)] = None
  private var closed                                           = false

  private def underlying: DdbClientAdapter = synchronized {
    if (closed)
      throw new IllegalStateException(
        "the dedicated one-attempt transport of the lower deletes is already closed"
      )
    acquired match {
      case Some((adapter, _)) => adapter
      case None =>
        val pair = create()
        acquired = Some(pair)
        pair._1
    }
  }

  override def capabilities: CapabilityProfile = underlying.capabilities

  override def run(operation: Operation): Source[OperationResult, NotUsed] =
    try underlying.run(operation)
    catch { case NonFatal(failure) => Source.failed(failure) }

  override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] =
    try underlying.queryAll(query)
    catch { case NonFatal(failure) => Source.failed(failure) }

  override def close(): Unit = closeAcquired()

  /** Closes the resources the dedicated client owns, if it was built, and closes the transport permanently: a first
    * acquisition or a reacquisition after this point fails instead of building a new client. A transport that was never
    * used closes nothing, and closing twice releases nothing the second time.
    */
  def closeAcquired(): Unit = {
    val pair = synchronized {
      if (closed) None
      else {
        closed = true
        val current = acquired
        acquired = None
        current
      }
    }
    pair.foreach { case (_, release) => release() }
  }
}

private[dynamodb] object OneAttemptLowerDelete {

  /** Runs every close step even when one of them fails, then rethrows the first failure with the others suppressed into
    * it: disposing a driver must release the dedicated resources and the ordinary client alike, also when releasing one
    * of them throws.
    */
  def closeAll(steps: (() => Unit)*): Unit = {
    var failure: Throwable = null
    steps.foreach { step =>
      try step()
      catch {
        case NonFatal(thrown) =>
          if (failure == null) failure = thrown
          // A later step that fails with the very instance already kept must not suppress it into itself,
          // and a distinct failure is attached only once; either way the remaining steps still run (the
          // closing rule of PR #1077).
          else if ((thrown ne failure) && !failure.getSuppressed.exists(_ eq thrown))
            failure.addSuppressed(thrown)
      }
    }
    if (failure != null) throw failure
  }
}
