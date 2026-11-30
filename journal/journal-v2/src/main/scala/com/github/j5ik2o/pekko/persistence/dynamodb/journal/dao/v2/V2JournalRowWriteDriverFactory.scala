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
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.JournalRowWriteDriver
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ JournalPluginContext, JournalRowWriteDriverFactory }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ V2AsyncClientFactory, V2SyncClientFactory }
import scala.util.control.NonFatal

@deprecated(
  "Use com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.JournalRowStore; this factory is a compatibility binding.",
  since = "1.2.0"
)
final class V2JournalRowWriteDriverFactory(pluginContext: JournalPluginContext) extends JournalRowWriteDriverFactory {

  override def create: JournalRowWriteDriver = {
    val (maybeSyncClient, maybeAsyncClient, defaultClientFactory) =
      pluginContext.pluginConfig.clientConfig.clientType match {
        case ClientType.Sync =>
          val f = pluginContext
            .newDynamicAccessor[V2SyncClientFactory]().createThrow(
              pluginContext.pluginConfig.v2SyncClientFactoryClassName
            )
          (Some(f.create), None, f.getClass == classOf[V2SyncClientFactory.Default])
        case ClientType.Async =>
          val f = pluginContext
            .newDynamicAccessor[V2AsyncClientFactory]().createThrow(
              pluginContext.pluginConfig.v2AsyncClientFactoryClassName
            )
          (None, Some(f.create), f.getClass == classOf[V2AsyncClientFactory.Default])
      }
    try {
      val driver = new V2JournalRowWriteDriver(
        pluginContext,
        maybeAsyncClient,
        maybeSyncClient
      )
      // Only this construction path proves that the binding owns the ordinary client it created (the client
      // came from the default client factory), so only here may the driver arrange the dedicated one-attempt
      // transport of the lower deletes.
      if (defaultClientFactory) driver.arrangeOneAttemptLowerDelete()
      driver
    } catch {
      case failure: Throwable =>
        // A factory that cannot return a driver unwinds the ordinary client it created.
        try maybeAsyncClient.foreach(_.close())
        catch {
          case NonFatal(closeFailure) =>
            if (closeFailure ne failure) failure.addSuppressed(closeFailure)
        }
        try maybeSyncClient.foreach(_.close())
        catch {
          case NonFatal(closeFailure) =>
            if (closeFailure ne failure) failure.addSuppressed(closeFailure)
        }
        throw failure
    }
  }

}
