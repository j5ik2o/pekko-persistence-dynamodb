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

import ch.qos.logback.classic.{ Level, Logger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters._

private[migration] object ProgressWarningLog {
  final case class Entry(message: String, position: Int, level: Level, hasArguments: Boolean, hasThrowable: Boolean)

  def capture[A](position: => Int)(run: => A): (A, Vector[Entry]) = {
    val logger =
      LoggerFactory.getLogger("com.github.j5ik2o.pekko.persistence.dynamodb.migration.progress").asInstanceOf[Logger]
    val entries = new ConcurrentLinkedQueue[Entry]()
    val appender = new AppenderBase[ILoggingEvent] {
      override def append(event: ILoggingEvent): Unit = {
        entries.add(
          Entry(
            event.getFormattedMessage,
            position,
            event.getLevel,
            Option(event.getArgumentArray).exists(_.nonEmpty),
            event.getThrowableProxy != null
          )
        )
        ()
      }
    }
    appender.start()
    logger.addAppender(appender)
    try {
      val result = run
      (result, entries.iterator().asScala.toVector)
    } finally {
      logger.detachAppender(appender)
      appender.stop()
    }
  }

  def expected(operation: String, mode: String, position: Int): Entry =
    Entry(
      s"event=progress_callback_failed operation=$operation mode=$mode",
      position,
      Level.WARN,
      hasArguments = false,
      hasThrowable = false
    )
}
