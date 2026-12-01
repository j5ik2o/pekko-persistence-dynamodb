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

  private val Values: Seq[String] = Seq("drophead", "droptail", "dropbuffer", "dropnew", "fail", "backpressure")

  def parse(value: String): Either[String, QueueOverflowStrategy] =
    value.toLowerCase(Locale.ROOT) match {
      case "drophead"     => Right(QueueOverflowStrategy.DropHead)
      case "droptail"     => Right(QueueOverflowStrategy.DropTail)
      case "dropbuffer"   => Right(QueueOverflowStrategy.DropBuffer)
      case "dropnew"      => Right(QueueOverflowStrategy.DropNew)
      case "fail"         => Right(QueueOverflowStrategy.Fail)
      case "backpressure" => Right(QueueOverflowStrategy.Backpressure)
      case _ =>
        Left(
          s"""queue-overflow-strategy is invalid: "$value" is not one of ${Values.mkString(", ")}"""
        )
    }
}
