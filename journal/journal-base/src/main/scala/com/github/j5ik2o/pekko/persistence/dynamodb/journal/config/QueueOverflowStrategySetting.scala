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

import java.util.Locale

private[config] object QueueOverflowStrategySetting {

  /** The notice that `JournalPluginConfig.fromConfig` logs for `dropnew` (design of 1.5.0, section 3.4). */
  val DropNewNotice: String =
    "queue-overflow-strategy = \"dropnew\" keeps the same meaning in pekko-persistence-dynamodb 2.0.0, so you do not need to change this setting. Pekko deprecates OverflowStrategy.dropNew, which 1.x uses for this value, and 2.0.0 uses Source.queue(n), which Pekko documents as having the same semantics."

  private val Values: Seq[String] = Seq("drophead", "droptail", "dropbuffer", "dropnew", "fail", "backpressure")

  def parse(value: String): Either[String, (QueueOverflowStrategy, Option[String])] =
    value.toLowerCase(Locale.ROOT) match {
      case "drophead"     => Right((QueueOverflowStrategy.DropHead, None))
      case "droptail"     => Right((QueueOverflowStrategy.DropTail, None))
      case "dropbuffer"   => Right((QueueOverflowStrategy.DropBuffer, None))
      case "dropnew"      => Right((QueueOverflowStrategy.DropNew, Some(DropNewNotice)))
      case "fail"         => Right((QueueOverflowStrategy.Fail, None))
      case "backpressure" => Right((QueueOverflowStrategy.Backpressure, None))
      case _ =>
        Left(
          s"""queue-overflow-strategy is invalid: "$value" is not one of ${Values.mkString(", ")}"""
        )
    }
}
