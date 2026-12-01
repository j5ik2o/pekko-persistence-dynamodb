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

import com.github.j5ik2o.pekko.persistence.dynamodb.config.PluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.v2.{ AsyncClientConfig, SyncClientConfig }
import com.github.j5ik2o.pekko.persistence.dynamodb.context.PluginContext
import software.amazon.awssdk.http.{ Protocol, SdkHttpClient }
import software.amazon.awssdk.http.apache.ApacheHttpClient
import software.amazon.awssdk.http.async.SdkAsyncHttpClient
import software.amazon.awssdk.http.nio.netty.{ Http2Configuration, NettyNioAsyncHttpClient, SdkEventLoopGroup }

import java.net.InetAddress
import java.time.{ Duration => JavaDuration }
import java.util.function.{ Function => JFunction }
import scala.concurrent.duration.Duration
import scala.util.control.NonFatal

object V2HttpClientBuilderUtils {

  def setupSync(pluginConfig: PluginConfig): ApacheHttpClient.Builder = {
    import pluginConfig.clientConfig.v2ClientConfig.syncClientConfig._
    val result = ApacheHttpClient.builder()

    if (socketTimeout != Duration.Zero)
      result.socketTimeout(JavaDuration.ofMillis(socketTimeout.toMillis))
    if (connectionTimeout != Duration.Zero)
      result.connectionTimeout(JavaDuration.ofMillis(connectionTimeout.toMillis))
    if (connectionAcquisitionTimeout != Duration.Zero)
      result.connectionAcquisitionTimeout(JavaDuration.ofMillis(connectionAcquisitionTimeout.toMillis))

    result.maxConnections(maxConnections)

    localAddress.foreach { v => result.localAddress(InetAddress.getByName(v)) }
    expectContinueEnabled.foreach { v => result.expectContinueEnabled(v) }

    if (connectionTimeToLive != Duration.Zero)
      result.connectionTimeToLive(JavaDuration.ofMillis(connectionTimeToLive.toMillis))
    if (maxIdleConnectionTimeout != Duration.Zero)
      result.connectionMaxIdleTime(JavaDuration.ofMillis(maxIdleConnectionTimeout.toMillis))

    result.tcpKeepAlive(useTcpKeepAlive)
    result.useIdleConnectionReaper(useConnectionReaper)

    //    Builder httpRoutePlanner(HttpRoutePlanner proxyConfiguration);
    //    Builder credentialsProvider(CredentialsProvider credentialsProvider);
    //    Builder tlsKeyManagersProvider(TlsKeyManagersProvider tlsKeyManagersProvider);
    //    Builder tlsTrustManagersProvider(TlsTrustManagersProvider tlsTrustManagersProvider);
    result
  }

  def setupAsync(pluginConfig: PluginConfig): NettyNioAsyncHttpClient.Builder = {
    val result = NettyNioAsyncHttpClient.builder()
    import pluginConfig.clientConfig.v2ClientConfig.asyncClientConfig._
    result.maxConcurrency(maxConcurrency)
    result.maxPendingConnectionAcquires(maxPendingConnectionAcquires)

    if (readTimeout != Duration.Zero)
      result.readTimeout(JavaDuration.ofMillis(readTimeout.toMillis))
    if (writeTimeout != Duration.Zero)
      result.writeTimeout(JavaDuration.ofMillis(writeTimeout.toMillis))
    if (connectionTimeout != Duration.Zero)
      result.connectionTimeout(JavaDuration.ofMillis(connectionTimeout.toMillis))
    if (connectionAcquisitionTimeout != Duration.Zero)
      result.connectionAcquisitionTimeout(JavaDuration.ofMillis(connectionAcquisitionTimeout.toMillis))
    if (connectionTimeToLive != Duration.Zero)
      result.connectionTimeToLive(JavaDuration.ofMillis(connectionTimeToLive.toMillis))
    if (maxIdleConnectionTimeout != Duration.Zero)
      result.connectionMaxIdleTime(JavaDuration.ofMillis(maxIdleConnectionTimeout.toMillis))

    result.useIdleConnectionReaper(useConnectionReaper)
    if (useHttp2)
      result.protocol(Protocol.HTTP2)
    else
      result.protocol(Protocol.HTTP1_1)
    val http2Builder = Http2Configuration.builder()
    http2Builder.maxStreams(http2MaxStreams)
    http2Builder.initialWindowSize(http2InitialWindowSize)
    http2HealthCheckPingPeriod.foreach(v => http2Builder.healthCheckPingPeriod(JavaDuration.ofMillis(v.toMillis)))
    result.http2Configuration(http2Builder.build())
    // The group builder is handed to the HTTP client, not a built group: construction and lifecycle of the
    // group then belong to the HTTP client, and closing the HTTP client stops the group it built.
    threadsOfEventLoopGroup.foreach(v => result.eventLoopGroupBuilder(SdkEventLoopGroup.builder().numberOfThreads(v)))
    result

  }

  /** Resolves the builder of the ordinary sync HTTP client: the configured builder, or the builder the configured
    * provider returns. The provider sees the configured builder, so it can add TLS, proxy or DNS settings, or return a
    * builder of another HTTP implementation. A provider that returns null is rejected before any HTTP client is built,
    * so an unusable configuration acquires nothing.
    */
  private[dynamodb] def resolveSyncHttpClientBuilder(pluginContext: PluginContext): SdkHttpClient.Builder[_] = {
    val clientConfig = pluginContext.pluginConfig.clientConfig.v2ClientConfig
    val base         = setupSync(pluginContext.pluginConfig)
    SyncClientConfig.httpClientBuilderProviderClassName(clientConfig.syncClientConfig.sourceConfig) match {
      case None => base
      case Some(className) =>
        val provider = pluginContext
          .newDynamicAccessor[JFunction[ApacheHttpClient.Builder, SdkHttpClient.Builder[_]]]()
          .createThrow(className)
        val resolved = provider.apply(base)
        if (resolved == null)
          throw new IllegalArgumentException(s"`$className` returned null instead of a sync HTTP client builder")
        resolved
    }
  }

  /** Resolves the builder of the ordinary async HTTP client in the same way as [[resolveSyncHttpClientBuilder]]. */
  private[dynamodb] def resolveAsyncHttpClientBuilder(pluginContext: PluginContext): SdkAsyncHttpClient.Builder[_] = {
    val clientConfig = pluginContext.pluginConfig.clientConfig.v2ClientConfig
    val base         = setupAsync(pluginContext.pluginConfig)
    AsyncClientConfig.httpClientBuilderProviderClassName(clientConfig.asyncClientConfig.sourceConfig) match {
      case None => base
      case Some(className) =>
        val provider = pluginContext
          .newDynamicAccessor[JFunction[NettyNioAsyncHttpClient.Builder, SdkAsyncHttpClient.Builder[_]]]()
          .createThrow(className)
        val resolved = provider.apply(base)
        if (resolved == null)
          throw new IllegalArgumentException(s"`$className` returned null instead of an async HTTP client builder")
        resolved
    }
  }

  /** Runs the construction of a client after its HTTP client was built. The rollback scope starts at the HTTP
    * acquisition and covers every following step: extension callbacks such as a credentials provider or a builder
    * customizer, the remaining configuration and the SDK build. When any of them fails, the HTTP client is closed
    * before the failure propagates, so a partially acquired client leaves nothing behind.
    */
  private[dynamodb] def buildUnwinding[A](httpClient: SdkHttpClient)(build: => A): A =
    try build
    catch {
      case failure: Throwable =>
        try httpClient.close()
        catch {
          case NonFatal(closeFailure) =>
            if (closeFailure ne failure) failure.addSuppressed(closeFailure)
        }
        throw failure
    }

  private[dynamodb] def buildUnwinding[A](httpClient: SdkAsyncHttpClient)(build: => A): A =
    try build
    catch {
      case failure: Throwable =>
        try httpClient.close()
        catch {
          case NonFatal(closeFailure) =>
            if (closeFailure ne failure) failure.addSuppressed(closeFailure)
        }
        throw failure
    }

}
