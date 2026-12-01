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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal

import org.apache.pekko.persistence.CapabilityFlag
import org.apache.pekko.persistence.journal.JournalSpec
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ConfigHelper, DockerAssignedPort, DynamoDBContainerHelper }

object DynamoDBJournalV1HardDeleteSyncSpec extends DockerAssignedPort
object DynamoDBJournalV1HardDeleteAsyncSpec extends DockerAssignedPort

abstract class DynamoDBJournalV1HardDeleteTck(
    endpoint: DockerAssignedPort,
    clientType: ClientType.Value
) extends JournalSpec(
      ConfigHelper.config(
        Some("journal-reference"),
        legacyConfigFormat = false,
        legacyJournalMode = false,
        dynamoDBHost = "localhost",
        dynamoDBPort = endpoint.dynamoDBPort,
        clientVersion = ClientVersion.V1.toString,
        clientType = clientType.toString,
        softDelete = false
      )
    )
    with DynamoDBContainerHelper {
  override protected def supportsRejectingNonSerializableObjects: CapabilityFlag   = CapabilityFlag.on()
  override protected def supportsReplayWindowSpanningDeletedPrefix: CapabilityFlag = CapabilityFlag.on()
  override lazy val dynamoDBPort: Int                                              = endpoint.dynamoDBPort
  override lazy val controller                                                     = endpoint.controller
  override val legacyJournalTable: Boolean                                         = false

  override def afterStartContainers(): Unit = {
    super.afterStartContainers()
    createTable()
  }

  override def beforeStopContainers(): Unit = {
    deleteTable()
    super.beforeStopContainers()
  }
}

final class DynamoDBJournalV1HardDeleteSyncSpec
    extends DynamoDBJournalV1HardDeleteTck(DynamoDBJournalV1HardDeleteSyncSpec, ClientType.Sync)

final class DynamoDBJournalV1HardDeleteAsyncSpec
    extends DynamoDBJournalV1HardDeleteTck(DynamoDBJournalV1HardDeleteAsyncSpec, ClientType.Async)
