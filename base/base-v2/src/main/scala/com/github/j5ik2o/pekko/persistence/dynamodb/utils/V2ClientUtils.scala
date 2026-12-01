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

import com.github.j5ik2o.pekko.persistence.dynamodb.client.v2.AwsCredentialsProviderProvider
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.ClientType
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.v2.{ AsyncClientConfig, SyncClientConfig }
import com.github.j5ik2o.pekko.persistence.dynamodb.context.PluginContext
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{ ClientVariant, DdbClientAdapter }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.v2.V2ClientAdapter

import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal
import software.amazon.awssdk.auth.credentials.{ AwsBasicCredentials, StaticCredentialsProvider }
import software.amazon.awssdk.core.retry.RetryPolicy
import software.amazon.awssdk.http.SdkHttpClient
import software.amazon.awssdk.http.async.SdkAsyncHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.{
  DynamoDbAsyncClient => JavaDynamoDbAsyncClient,
  DynamoDbAsyncClientBuilder,
  DynamoDbClient => JavaDynamoDbSyncClient,
  DynamoDbClientBuilder
}

import java.net.URI
import java.util.function.Consumer

object V2ClientUtils extends LoggingSupport {

  def createV2SyncClient(
      pluginContext: PluginContext,
      configRootPath: String
  ): JavaDynamoDbSyncClient = {
    if (pluginContext.pluginConfig.clientConfig.v2ClientConfig.dispatcherName.isEmpty)
      logger.warn(
        s"Please set a dispatcher name defined by you to `${configRootPath}.dynamo-db-client.v2.dispatcher-name` if you are using the AWS-SDK API for blocking I/O"
      )
    val javaSyncClientV2 = V2ClientBuilderUtils
      .setupSync(pluginContext)
      .build()
    javaSyncClientV2
  }

  def createV2AsyncClient(
      pluginContext: PluginContext
  ): JavaDynamoDbAsyncClient = {
    val javaAsyncClientV2 = V2ClientBuilderUtils
      .setupAsync(pluginContext)
      .build()
    javaAsyncClientV2
  }

  /** A dedicated client for the lower deletes of a journal hard delete, owned by the standard binding. It is built from
    * the same configured HTTP builder and builder customizer as the ordinary client, with automatic resends disabled.
    * The customizer runs first and the enforcement runs after it, so a customizer can neither re-enable retries nor
    * take over the ownership of the dedicated HTTP client. The HTTP client it was built with is returned with it: the
    * SDK does not close a supplied HTTP client, so the owner closes both.
    */
  private[dynamodb] def createV2SyncClientOneAttempt(
      pluginContext: PluginContext,
      configRootPath: String
  ): (JavaDynamoDbSyncClient, SdkHttpClient) = {
    if (pluginContext.pluginConfig.clientConfig.v2ClientConfig.dispatcherName.isEmpty)
      logger.warn(
        s"Please set a dispatcher name defined by you to `${configRootPath}.dynamo-db-client.v2.dispatcher-name` if you are using the AWS-SDK API for blocking I/O"
      )
    import pluginContext._
    val httpClient: SdkHttpClient = V2HttpClientBuilderUtils.resolveSyncHttpClientBuilder(pluginContext).build()
    V2HttpClientBuilderUtils.buildUnwinding(httpClient) {
      val builder = JavaDynamoDbSyncClient
        .builder().httpClient(httpClient)
        .overrideConfiguration(V2ClientOverrideConfigurationBuilderUtils.setup(pluginContext).build())
      (pluginConfig.clientConfig.accessKeyId, pluginConfig.clientConfig.secretAccessKey) match {
        case (Some(a), Some(s)) =>
          builder.credentialsProvider(
            StaticCredentialsProvider.create(AwsBasicCredentials.create(a, s))
          )
        case _ =>
          val awsCredentialsProviderProvider = AwsCredentialsProviderProvider.create(pluginContext)
          awsCredentialsProviderProvider.create.foreach { cp =>
            builder.credentialsProvider(cp)
          }
      }
      pluginConfig.clientConfig.endpoint.foreach { ep =>
        builder.endpointOverride(URI.create(ep))
      }
      pluginConfig.clientConfig.region.foreach { r =>
        builder.region(Region.of(r))
      }
      SyncClientConfig
        .clientBuilderCustomizerClassName(pluginConfig.clientConfig.v2ClientConfig.syncClientConfig.sourceConfig)
        .foreach { className =>
          pluginContext
            .newDynamicAccessor[Consumer[DynamoDbClientBuilder]]()
            .createThrow(className)
            .accept(builder)
        }
      if (!builder.plugins().isEmpty)
        throw new IllegalArgumentException(
          "A dedicated one-attempt client accepts no SdkPlugin, because a plugin can re-enable retries."
        )
      builder.httpClient(httpClient)
      val enforcedOverride = Option(builder.overrideConfiguration())
        .map(_.toBuilder)
        .getOrElse(V2ClientOverrideConfigurationBuilderUtils.setup(pluginContext))
        .retryPolicy(RetryPolicy.builder().numRetries(0).build())
        .build()
      builder.overrideConfiguration(enforcedOverride)
      (builder.build(), httpClient)
    }
  }

  /** Closes the two resources of a dedicated client in order. Both closes are attempted; the first failure is thrown
    * and a distinct later failure is attached to it as suppressed, instead of replacing it, and the very instance of
    * the first failure is never suppressed into itself (the closing rule of PR #1077).
    */
  private def closePair(first: () => Unit, second: () => Unit): Unit = {
    var failure: Throwable = null
    try first()
    catch { case NonFatal(thrown) => failure = thrown }
    try second()
    catch {
      case NonFatal(thrown) =>
        if (failure == null) failure = thrown
        else if (thrown ne failure) failure.addSuppressed(thrown)
    }
    if (failure != null) throw failure
  }

  private[dynamodb] def createV2AsyncClientOneAttempt(
      pluginContext: PluginContext
  ): (JavaDynamoDbAsyncClient, SdkAsyncHttpClient) = {
    import pluginContext._
    val httpClient: SdkAsyncHttpClient = V2HttpClientBuilderUtils.resolveAsyncHttpClientBuilder(pluginContext).build()
    V2HttpClientBuilderUtils.buildUnwinding(httpClient) {
      val builder = JavaDynamoDbAsyncClient
        .builder().httpClient(httpClient)
        .overrideConfiguration(V2ClientOverrideConfigurationBuilderUtils.setup(pluginContext).build())
      (pluginConfig.clientConfig.accessKeyId, pluginConfig.clientConfig.secretAccessKey) match {
        case (Some(a), Some(s)) =>
          builder.credentialsProvider(
            StaticCredentialsProvider.create(AwsBasicCredentials.create(a, s))
          )
        case _ =>
          val awsCredentialsProviderProvider = AwsCredentialsProviderProvider.create(pluginContext)
          awsCredentialsProviderProvider.create.foreach { cp =>
            builder.credentialsProvider(cp)
          }
      }
      pluginConfig.clientConfig.endpoint.foreach { ep =>
        builder.endpointOverride(URI.create(ep))
      }
      pluginConfig.clientConfig.region.foreach { r =>
        builder.region(Region.of(r))
      }
      AsyncClientConfig
        .clientBuilderCustomizerClassName(pluginConfig.clientConfig.v2ClientConfig.asyncClientConfig.sourceConfig)
        .foreach { className =>
          pluginContext
            .newDynamicAccessor[Consumer[DynamoDbAsyncClientBuilder]]()
            .createThrow(className)
            .accept(builder)
        }
      if (!builder.plugins().isEmpty)
        throw new IllegalArgumentException(
          "A dedicated one-attempt client accepts no SdkPlugin, because a plugin can re-enable retries."
        )
      builder.httpClient(httpClient)
      val enforcedOverride = Option(builder.overrideConfiguration())
        .map(_.toBuilder)
        .getOrElse(V2ClientOverrideConfigurationBuilderUtils.setup(pluginContext))
        .retryPolicy(RetryPolicy.builder().numRetries(0).build())
        .build()
      builder.overrideConfiguration(enforcedOverride)
      (builder.build(), httpClient)
    }
  }

  /** Builds the dedicated one-attempt transport of the lower deletes of a hard delete: an adapter over a dedicated
    * client, together with the release of the resources the binding owns for it (the SDK client and the HTTP client it
    * was built with, which the SDK does not close). Acquiring it is the caller's decision and happens lazily, on the
    * first lower delete.
    */
  private[dynamodb] def createV2OneAttemptAdapter(
      pluginContext: PluginContext,
      variant: ClientVariant,
      executionContext: ExecutionContext,
      configRootPath: String
  ): (DdbClientAdapter, () => Unit) =
    pluginContext.pluginConfig.clientConfig.clientType match {
      case ClientType.Sync =>
        val (client, httpClient) = createV2SyncClientOneAttempt(pluginContext, configRootPath)
        (
          new V2ClientAdapter(variant, None, Some(client), executionContext),
          () => closePair(() => client.close(), () => httpClient.close())
        )
      case ClientType.Async =>
        val (client, httpClient) = createV2AsyncClientOneAttempt(pluginContext)
        (
          new V2ClientAdapter(variant, Some(client), None, executionContext),
          () => closePair(() => client.close(), () => httpClient.close())
        )
    }

  def createV2DaxSyncClient(
      pluginContext: PluginContext,
      configRootPath: String
  ): JavaDynamoDbSyncClient = {
    if (pluginContext.pluginConfig.clientConfig.v2DaxClientConfig.dispatcherName.isEmpty)
      logger.warn(
        s"Please set a dispatcher name defined by you to `${configRootPath}.dynamo-db-client.v2-dax.dispatcher-name` if you are using the AWS-SDK API for blocking I/O"
      )
    val javaSyncClientV2 = V2DaxClientBuilderUtils
      .setupSync(
        pluginContext
      )
      .build()
    javaSyncClientV2
  }

  def createV2DaxAsyncClient(
      pluginContext: PluginContext
  ): JavaDynamoDbAsyncClient = {
    val javaAsyncClientV2 = V2DaxClientBuilderUtils
      .setupAsync(pluginContext)
      .build()
    javaAsyncClientV2
  }

}
