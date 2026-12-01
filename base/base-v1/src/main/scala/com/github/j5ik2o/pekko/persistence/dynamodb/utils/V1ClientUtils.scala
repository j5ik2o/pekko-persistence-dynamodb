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
package com.github.j5ik2o.pekko.persistence.dynamodb.utils

import com.amazonaws.ClientConfiguration
import com.amazonaws.retry.{ PredefinedRetryPolicies, RetryMode }
import com.amazonaws.services.dynamodbv2.{ AmazonDynamoDB, AmazonDynamoDBAsync }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.ClientType
import com.github.j5ik2o.pekko.persistence.dynamodb.context.PluginContext
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{ ClientVariant, DdbClientAdapter }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.v1.V1ClientAdapter

import scala.concurrent.ExecutionContext

object V1ClientUtils extends LoggingSupport {

  def createV1AsyncClient(pluginContext: PluginContext): AmazonDynamoDBAsync = {
    V1ClientBuilderUtils.setupAsync(pluginContext).build()
  }

  /** The client configuration of a dedicated one-attempt client: a defensive copy of the configuration the ordinary
    * builder is using, with every automatic resend disabled, so that a committed request whose response is lost
    * surfaces as a failure instead of being sent again. Endpoint, region, credentials, custom HTTP/TLS settings and the
    * executor factory stay exactly as the ordinary builder has them.
    */
  private def oneAttemptClientConfiguration(
      pluginContext: PluginContext,
      base: ClientConfiguration
  ): ClientConfiguration = {
    val result = if (base == null) V1ClientConfigurationUtils.setup(pluginContext) else new ClientConfiguration(base)
    result.setRetryPolicy(PredefinedRetryPolicies.NO_RETRY_POLICY)
    result.setMaxErrorRetry(0)
    result.setUseThrottleRetries(false)
    result.setRetryMode(RetryMode.LEGACY)
    result
  }

  /** A dedicated client for the lower deletes of a journal hard delete, owned by the standard binding. It is built from
    * the same configuration and builder customizer as the ordinary client, with automatic resends disabled. The
    * customizer runs first and the enforcement runs after it, so a customizer cannot re-enable retries.
    */
  private[dynamodb] def createV1SyncClientOneAttempt(
      pluginContext: PluginContext,
      configRootPath: String
  ): AmazonDynamoDB = {
    if (pluginContext.pluginConfig.clientConfig.v1ClientConfig.dispatcherName.isEmpty)
      logger.warn(
        s"Please set a dispatcher name defined by you to `${configRootPath}.dynamo-db-client.v1.dispatcher-name` if you are using the AWS-SDK API for blocking I/O"
      )
    val builder = V1ClientBuilderUtils.setupSync(pluginContext)
    builder
      .withClientConfiguration(oneAttemptClientConfiguration(pluginContext, builder.getClientConfiguration))
      .build()
  }

  private[dynamodb] def createV1AsyncClientOneAttempt(pluginContext: PluginContext): AmazonDynamoDBAsync = {
    val builder = V1ClientBuilderUtils.setupAsync(pluginContext)
    builder
      .withClientConfiguration(oneAttemptClientConfiguration(pluginContext, builder.getClientConfiguration))
      .build()
  }

  /** Builds the dedicated one-attempt transport of the lower deletes of a hard delete: an adapter over a dedicated
    * client, together with the release of the client the binding owns for it. Acquiring it is the caller's decision and
    * happens lazily, on the first lower delete; a failed build acquires nothing that outlives the failure.
    */
  private[dynamodb] def createV1OneAttemptAdapter(
      pluginContext: PluginContext,
      variant: ClientVariant,
      executionContext: ExecutionContext,
      configRootPath: String
  ): (DdbClientAdapter, () => Unit) =
    pluginContext.pluginConfig.clientConfig.clientType match {
      case ClientType.Sync =>
        val client = createV1SyncClientOneAttempt(pluginContext, configRootPath)
        (new V1ClientAdapter(variant, None, Some(client), executionContext), () => client.shutdown())
      case ClientType.Async =>
        val client = createV1AsyncClientOneAttempt(pluginContext)
        (new V1ClientAdapter(variant, Some(client), None, executionContext), () => client.shutdown())
    }

  def createV1SyncClient(
      pluginContext: PluginContext,
      configRootPath: String
  ): AmazonDynamoDB = {
    if (pluginContext.pluginConfig.clientConfig.v1ClientConfig.dispatcherName.isEmpty)
      logger.warn(
        s"Please set a dispatcher name defined by you to `${configRootPath}.dynamo-db-client.v1.dispatcher-name` if you are using the AWS-SDK API for blocking I/O"
      )
    V1ClientBuilderUtils.setupSync(pluginContext).build()
  }

  def createV1DaxSyncClient(
      pluginContext: PluginContext,
      configRootPath: String
  ): AmazonDynamoDB = {
    if (pluginContext.pluginConfig.clientConfig.v1DaxClientConfig.dispatcherName.isEmpty)
      logger.warn(
        s"Please set a dispatcher name defined by you to `${configRootPath}.dynamo-db-client.v1-dax.dispatcher-name` if you are using the AWS-SDK API for blocking I/O"
      )
    V1DaxClientBuilderUtils.setupSync(pluginContext).build()
  }

  def createV1DaxAsyncClient(pluginContext: PluginContext): AmazonDynamoDBAsync = {
    V1DaxClientBuilderUtils.setupAsync(pluginContext).build()
  }
}
