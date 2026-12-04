/*
 * Copyright 2022 Junichi Kato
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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.v2

import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.ClientType
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.ClientVariant
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.v2.V2ClientAdapter
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.JournalRowWriteDriver
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{
  DaxJournalClients,
  JournalPluginContext,
  JournalRowWriteDriverFactory
}
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{
  V2AsyncClientFactory,
  V2DaxAsyncClientFactory,
  V2DaxSyncClientFactory,
  V2SyncClientFactory
}

@deprecated(
  "Use com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.JournalRowStore; this factory is a compatibility binding.",
  since = "1.2.0"
)
final class V2DaxJournalRowWriteDriverFactory(pluginContext: JournalPluginContext)
    extends JournalRowWriteDriverFactory {

  override def create: JournalRowWriteDriver = {
    val config = pluginContext.pluginConfig
    config.clientConfig.clientType match {
      case ClientType.Sync =>
        DaxJournalClients.create(
          pluginContext
            .newDynamicAccessor[V2DaxSyncClientFactory]().createThrow(config.v2DaxSyncClientFactoryClassName).create,
          pluginContext
            .newDynamicAccessor[V2SyncClientFactory]().createThrow(config.v2SyncClientFactoryClassName).create
        )(_.close()) { (dax, direct) =>
          val driver = new V2JournalRowWriteDriver(pluginContext, None, Some(dax))
          driver.arrangeDirectQueryAdapter(
            new V2ClientAdapter(ClientVariant.V2, None, Some(direct), pluginContext.pluginExecutor)
          )
          driver
        }
      case ClientType.Async =>
        DaxJournalClients.create(
          pluginContext
            .newDynamicAccessor[V2DaxAsyncClientFactory]().createThrow(config.v2DaxAsyncClientFactoryClassName).create,
          pluginContext
            .newDynamicAccessor[V2AsyncClientFactory]().createThrow(config.v2AsyncClientFactoryClassName).create
        )(_.close()) { (dax, direct) =>
          val driver = new V2JournalRowWriteDriver(pluginContext, Some(dax), None)
          driver.arrangeDirectQueryAdapter(
            new V2ClientAdapter(ClientVariant.V2, Some(direct), None, pluginContext.pluginExecutor)
          )
          driver
        }
    }
  }
}
