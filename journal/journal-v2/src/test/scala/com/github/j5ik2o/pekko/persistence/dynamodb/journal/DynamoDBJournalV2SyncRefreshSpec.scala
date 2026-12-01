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
import com.typesafe.config.ConfigFactory
import org.scalatest.concurrent.ScalaFutures

import scala.concurrent.duration._

object DynamoDBJournalV2SyncRefreshSpec extends DockerAssignedPort

/** The TCK of the v2 sync journal with `replay-batch-refresh-interval` set (design 10.1, stage 4). Without the fix, the
  * test "not reset highestSequenceNr after journal cleanup" never gets its replay: the soft delete leaves no live row,
  * and the loop waits for one without a bound (G2).
  */
final class DynamoDBJournalV2SyncRefreshSpec
    extends JournalSpec(
      ConfigFactory
        .parseString(
          """
            |j5ik2o.dynamo-db-journal.replay-batch-refresh-interval = 100ms
            |pekko.test.single-expect-default = 10s
            |""".stripMargin
        )
        .withFallback(
          ConfigHelper.config(
            Some("journal-reference"),
            legacyConfigFormat = false,
            legacyJournalMode = false,
            dynamoDBHost = "localhost",
            dynamoDBPort = DynamoDBJournalV2SyncRefreshSpec.dynamoDBPort,
            clientVersion = ClientVersion.V2.toString,
            clientType = ClientType.Sync.toString
          )
        )
    )
    with ScalaFutures
    with DynamoDBContainerHelper {

  override protected def supportsRejectingNonSerializableObjects: CapabilityFlag = CapabilityFlag.on()

  override protected def supportsReplayWindowSpanningDeletedPrefix: CapabilityFlag = CapabilityFlag.on()

  implicit val pc: PatienceConfig = PatienceConfig(30.seconds, 1.seconds)

  override lazy val dynamoDBPort: Int = DynamoDBJournalV2SyncRefreshSpec.dynamoDBPort

  override lazy val controller = DynamoDBJournalV2SyncRefreshSpec.controller

  override val legacyJournalTable: Boolean = false

  override def afterStartContainers(): Unit = {
    super.afterStartContainers()
    createTable()
  }

  override def beforeStopContainers(): Unit = {
    deleteTable()
    super.beforeStopContainers()
  }
}
