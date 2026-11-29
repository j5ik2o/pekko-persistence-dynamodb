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
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }

private[dynamodb] sealed trait StrongRowState

private[dynamodb] object StrongRowState {
  case object Live extends StrongRowState
  case object Absent extends StrongRowState
  case object Unknown extends StrongRowState
}

private[dynamodb] trait StrongRowReads {
  private[dynamodb] def readRowStrongly(
      persistenceId: PersistenceId,
      sequenceNumber: SequenceNumber
  ): Source[StrongRowState, NotUsed]
}
