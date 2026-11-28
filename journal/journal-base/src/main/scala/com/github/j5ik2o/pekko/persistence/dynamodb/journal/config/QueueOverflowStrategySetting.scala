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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.config

import org.apache.pekko.stream.OverflowStrategy

import java.util.Locale
import scala.annotation.nowarn

private[config] object QueueOverflowStrategySetting {

  /** The notice that `JournalPluginConfig.fromConfig` logs for `dropnew` (design of 1.5.0, section 3.4). */
  val DropNewNotice: String =
    "queue-overflow-strategy = \"dropnew\" keeps the same meaning in pekko-persistence-dynamodb 2.0.0, so you do not need to change this setting. Pekko deprecates OverflowStrategy.dropNew, which 1.x uses for this value, and 2.0.0 uses Source.queue(n), which Pekko documents as having the same semantics."

  private val Values: Seq[String] = Seq("drophead", "droptail", "dropbuffer", "dropnew", "fail", "backpressure")

  def parse(value: String): Either[String, (OverflowStrategy, Option[String])] =
    value.toLowerCase(Locale.ROOT) match {
      case "drophead"   => Right((OverflowStrategy.dropHead, None))
      case "droptail"   => Right((OverflowStrategy.dropTail, None))
      case "dropbuffer" => Right((OverflowStrategy.dropBuffer, None))
      case "dropnew"    =>
        // Pekko 1.x `dropNew`; in 2.0.0 this value moves to `Source.queue(n)` (design of 1.5.0, section 12).
        @nowarn("cat=deprecation") val strategy = OverflowStrategy.dropNew
        Right((strategy, Some(DropNewNotice)))
      case "fail"         => Right((OverflowStrategy.fail, None))
      case "backpressure" => Right((OverflowStrategy.backpressure, None))
      case _ =>
        Left(
          s"""queue-overflow-strategy is invalid: "$value" is not one of ${Values.mkString(", ")}"""
        )
    }
}
