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
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientVersion, DynamoDBClientConfig }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.v2.{ AsyncClientConfig, SyncClientConfig }
import com.github.j5ik2o.pekko.persistence.dynamodb.context.PluginContext
import software.amazon.awssdk.auth.credentials.{ AwsBasicCredentials, StaticCredentialsProvider }
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.http.SdkHttpClient
import software.amazon.awssdk.http.async.SdkAsyncHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.{
  DynamoDbAsyncClient,
  DynamoDbAsyncClientBuilder,
  DynamoDbClient,
  DynamoDbClientBuilder
}

import java.net.URI
import java.util.function.Consumer

object V2ClientBuilderUtils {

  private def directEndpoint(config: DynamoDBClientConfig): Option[URI] = config.endpoint.flatMap { value =>
    if (config.clientVersion != ClientVersion.V2Dax) Some(URI.create(value))
    else {
      val endpoint = scala.util.Try(URI.create(value)).toOption.filter { uri =>
        ("http".equalsIgnoreCase(uri.getScheme) || "https".equalsIgnoreCase(uri.getScheme)) && uri.getHost != null
      }
      if (endpoint.isEmpty)
        org.slf4j.LoggerFactory
          .getLogger(getClass).warn("Ignoring a non-HTTP DynamoDB endpoint for direct DAX journal queries")
      endpoint
    }
  }

  def setupSync(
      pluginContext: PluginContext
  ): DynamoDbClientBuilder = {
    val httpClient: SdkHttpClient = V2HttpClientBuilderUtils.resolveSyncHttpClientBuilder(pluginContext).build()
    V2HttpClientBuilderUtils.buildUnwinding(httpClient) {
      configureSync(pluginContext, httpClient)
    }
  }

  def setupAsync(pluginContext: PluginContext): DynamoDbAsyncClientBuilder = {
    val httpClient: SdkAsyncHttpClient = V2HttpClientBuilderUtils.resolveAsyncHttpClientBuilder(pluginContext).build()
    V2HttpClientBuilderUtils.buildUnwinding(httpClient) {
      configureAsync(pluginContext, httpClient)
    }
  }

  /** Builds the ordinary sync client. The SDK build runs inside the rollback scope of its HTTP client, so a failure of
    * `build()` — for example a customizer that supplies a second HTTP client, or a plugin the SDK rejects — closes the
    * HTTP client it was built with instead of leaking it. A successful build transfers the ownership of the HTTP client
    * to the returned client, which the SDK closes when the client is closed.
    */
  private[dynamodb] def buildSync(pluginContext: PluginContext): DynamoDbClient = {
    val httpClient: SdkHttpClient = V2HttpClientBuilderUtils.resolveSyncHttpClientBuilder(pluginContext).build()
    V2HttpClientBuilderUtils.buildUnwinding(httpClient) {
      configureSync(pluginContext, httpClient).build()
    }
  }

  /** Builds the ordinary async client in the same way as [[buildSync]]. */
  private[dynamodb] def buildAsync(pluginContext: PluginContext): DynamoDbAsyncClient = {
    val httpClient: SdkAsyncHttpClient = V2HttpClientBuilderUtils.resolveAsyncHttpClientBuilder(pluginContext).build()
    V2HttpClientBuilderUtils.buildUnwinding(httpClient) {
      configureAsync(pluginContext, httpClient).build()
    }
  }

  private def configureSync(pluginContext: PluginContext, httpClient: SdkHttpClient): DynamoDbClientBuilder = {
    import pluginContext._
    val clientOverrideConfiguration: ClientOverrideConfiguration =
      V2ClientOverrideConfigurationBuilderUtils.setup(pluginContext).build()

    val builder = DynamoDbClient.builder().httpClient(httpClient).overrideConfiguration(clientOverrideConfiguration)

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
    directEndpoint(pluginConfig.clientConfig).foreach(builder.endpointOverride)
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
    builder
  }

  private def configureAsync(
      pluginContext: PluginContext,
      httpClient: SdkAsyncHttpClient
  ): DynamoDbAsyncClientBuilder = {
    import pluginContext._
    val clientOverrideConfiguration: ClientOverrideConfiguration = V2ClientOverrideConfigurationBuilderUtils
      .setup(pluginContext)
      .build()

    val builder =
      DynamoDbAsyncClient.builder().httpClient(httpClient).overrideConfiguration(clientOverrideConfiguration)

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
    directEndpoint(pluginConfig.clientConfig).foreach(builder.endpointOverride)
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
    builder
  }

}
