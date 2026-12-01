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

sealed abstract class QueueOverflowStrategy(val name: String) {
  private[dynamodb] def toPekko: Option[OverflowStrategy]
}

object QueueOverflowStrategy {

  case object DropHead extends QueueOverflowStrategy("drophead") {
    override private[dynamodb] def toPekko: Option[OverflowStrategy] = Some(OverflowStrategy.dropHead)
  }

  case object DropTail extends QueueOverflowStrategy("droptail") {
    override private[dynamodb] def toPekko: Option[OverflowStrategy] = Some(OverflowStrategy.dropTail)
  }

  case object DropBuffer extends QueueOverflowStrategy("dropbuffer") {
    override private[dynamodb] def toPekko: Option[OverflowStrategy] = Some(OverflowStrategy.dropBuffer)
  }

  // Pekko 2.0 has no strategy for `dropnew`: `toPekko` is None and the DAO reads this value as
  // `Source.queue[A](n)`, which drops the new element when the buffer is full.
  case object DropNew extends QueueOverflowStrategy("dropnew") {
    override private[dynamodb] def toPekko: Option[OverflowStrategy] = None
  }

  case object Fail extends QueueOverflowStrategy("fail") {
    override private[dynamodb] def toPekko: Option[OverflowStrategy] = Some(OverflowStrategy.fail)
  }

  case object Backpressure extends QueueOverflowStrategy("backpressure") {
    override private[dynamodb] def toPekko: Option[OverflowStrategy] = Some(OverflowStrategy.backpressure)
  }

}
