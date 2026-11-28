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

private[config] object ReplayBatchSizeSetting {

  def parse(value: Int): Either[String, Int] =
    if (value > 0) Right(value)
    else
      Left(
        s"replay-batch-size must be greater than 0, but was $value. With 0 a replay never finishes, and with a negative value a replay can end without the events that exist. Pekko 2.0 also refuses this value. Set a positive value such as 512."
      )
}
