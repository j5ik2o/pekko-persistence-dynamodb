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

import org.slf4j.{ Logger, LoggerFactory }

import java.util.concurrent.atomic.AtomicInteger
import scala.util.{ Failure, Success, Try }
import scala.util.control.NonFatal

private[dynamodb] final class ProgressWarning private[migration] (message: String, logger: () => Logger) {
  import ProgressWarning._

  def run[P, A](sink: P => Unit)(body: (P => Unit) => A): A = {
    val flags = new AtomicInteger()

    // A scan worker may deliver its last notification after the run has finished.
    // Whichever sets the second bit owns the one logging attempt, including when logging fails.
    def mark(bit: Int): Unit = {
      val previous = flags.getAndUpdate(_ | bit)
      if (previous != Ready && (previous | bit) == Ready) {
        try logger().warn(message)
        catch { case NonFatal(_) => () }
      }
    }

    val result = Try(body(event => deliver(sink, event)(mark(CallbackFailed))))
    // If the body failed, its exception stays primary even when the logger cannot finish.
    try mark(RunFinished)
    finally
      result match {
        case Failure(error) => throw error
        case Success(_)     => ()
      }
    result.get
  }
}

private[dynamodb] object ProgressWarning {
  private val CallbackFailed = 1
  private val RunFinished    = 2
  private val Ready          = CallbackFailed | RunFinished

  private def warning(operation: String, mode: String): ProgressWarning =
    new ProgressWarning(
      s"event=progress_callback_failed operation=$operation mode=$mode",
      () => LoggerFactory.getLogger("com.github.j5ik2o.pekko.persistence.dynamodb.migration.progress")
    )

  private val keyDryRun                = warning("key_migration", "dry_run")
  private val keyExecute               = warning("key_migration", "execute")
  val keyVerification: ProgressWarning = warning("key_verification", "verify")
  private val headDryRun               = warning("journal_head_migration", "dry_run")
  private val headExecute              = warning("journal_head_migration", "execute")

  def keyMigration(execute: Boolean): ProgressWarning = if (execute) keyExecute else keyDryRun
  def journalHead(execute: Boolean): ProgressWarning  = if (execute) headExecute else headDryRun

  def deliver[P](sink: P => Unit, event: P)(onFailure: => Unit): Unit =
    try sink(event)
    catch { case NonFatal(_) => onFailure }
}
