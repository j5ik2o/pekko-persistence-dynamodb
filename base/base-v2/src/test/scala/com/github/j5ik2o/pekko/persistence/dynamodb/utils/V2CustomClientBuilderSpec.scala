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
package com.github.j5ik2o.pekko.persistence.dynamodb.utils

import com.github.j5ik2o.pekko.persistence.dynamodb.client.v2.AwsCredentialsProviderProvider
import com.github.j5ik2o.pekko.persistence.dynamodb.config.PluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.DynamoDBClientConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.context.PluginContext
import com.typesafe.config.{ Config, ConfigFactory }
import org.apache.pekko.actor.ActorSystem
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import software.amazon.awssdk.auth.credentials.{
  AwsBasicCredentials,
  AwsCredentialsProvider,
  StaticCredentialsProvider
}
import software.amazon.awssdk.core.{ SdkPlugin, SdkServiceClientConfiguration }
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor
import software.amazon.awssdk.core.retry.{ RetryMode, RetryPolicy }
import software.amazon.awssdk.http.{ ExecutableHttpRequest, HttpExecuteRequest, SdkHttpClient }
import software.amazon.awssdk.http.apache.ApacheHttpClient
import software.amazon.awssdk.http.async.{ AsyncExecuteRequest, SdkAsyncHttpClient }
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient
import software.amazon.awssdk.metrics.{ MetricCollection, MetricPublisher }
import software.amazon.awssdk.services.dynamodb.{ DynamoDbAsyncClientBuilder, DynamoDbClientBuilder }
import software.amazon.awssdk.utils.AttributeMap

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.{ Consumer, Function => JFunction }
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.reflect.ClassTag
import scala.util.Try

object V2CustomClientBuilderSpec {

  private[utils] def runtimeCreds(tag: String): AwsBasicCredentials = {
    val ak = Seq("test", "v2", tag, "id").mkString("-")
    val sk = Seq("test", "v2", tag, "val").mkString("-")
    AwsBasicCredentials.create(ak, sk)
  }

  val syncHttpBuilds         = new AtomicInteger(0)
  val syncHttpCloses         = new AtomicInteger(0)
  val asyncHttpBuilds        = new AtomicInteger(0)
  val asyncHttpCloses        = new AtomicInteger(0)
  val syncCustomizerCalls    = new AtomicInteger(0)
  val asyncCustomizerCalls   = new AtomicInteger(0)
  val credentialsCalls       = new AtomicInteger(0)
  @volatile var fail2ndCreds = false

  def resetCounters(): Unit = {
    syncHttpBuilds.set(0)
    syncHttpCloses.set(0)
    asyncHttpBuilds.set(0)
    asyncHttpCloses.set(0)
    syncCustomizerCalls.set(0)
    asyncCustomizerCalls.set(0)
    credentialsCalls.set(0)
    fail2ndCreds = false
  }

  final class NoOpExecutionInterceptor extends ExecutionInterceptor

  final class NoOpMetricPublisher extends MetricPublisher {
    override def publish(metricCollection: MetricCollection): Unit = ()
    override def close(): Unit                                     = ()
  }

  final class CustomV2CredentialsProviderProvider extends AwsCredentialsProviderProvider {
    override def create: Option[AwsCredentialsProvider] = {
      val call = credentialsCalls.incrementAndGet()
      if (fail2ndCreds && call >= 2)
        throw new IllegalStateException("injected 2nd v2 credentials failure")
      Some(StaticCredentialsProvider.create(runtimeCreds("provider")))
    }
  }

  private final class CountingSyncHttpClient(delegate: SdkHttpClient) extends SdkHttpClient {
    override def prepareRequest(request: HttpExecuteRequest): ExecutableHttpRequest = delegate.prepareRequest(request)
    override def clientName(): String                                               = delegate.clientName()
    override def close(): Unit = {
      syncHttpCloses.incrementAndGet()
      delegate.close()
    }
  }

  private final class CountingAsyncHttpClient(delegate: SdkAsyncHttpClient) extends SdkAsyncHttpClient {
    override def execute(request: AsyncExecuteRequest): CompletableFuture[Void] = delegate.execute(request)
    override def clientName(): String                                           = delegate.clientName()
    override def close(): Unit = {
      asyncHttpCloses.incrementAndGet()
      delegate.close()
    }
  }

  final class CountingSyncHttpBuilderProvider extends JFunction[ApacheHttpClient.Builder, SdkHttpClient.Builder[_]] {
    override def apply(base: ApacheHttpClient.Builder): SdkHttpClient.Builder[_] =
      new SdkHttpClient.Builder[ApacheHttpClient.Builder] {
        override def buildWithDefaults(serviceDefaults: AttributeMap): SdkHttpClient = {
          syncHttpBuilds.incrementAndGet()
          new CountingSyncHttpClient(base.buildWithDefaults(serviceDefaults))
        }
      }
  }

  final class CountingAsyncHttpBuilderProvider
      extends JFunction[NettyNioAsyncHttpClient.Builder, SdkAsyncHttpClient.Builder[_]] {
    override def apply(base: NettyNioAsyncHttpClient.Builder): SdkAsyncHttpClient.Builder[_] =
      new SdkAsyncHttpClient.Builder[NettyNioAsyncHttpClient.Builder] {
        override def buildWithDefaults(serviceDefaults: AttributeMap): SdkAsyncHttpClient = {
          asyncHttpBuilds.incrementAndGet()
          new CountingAsyncHttpClient(base.buildWithDefaults(serviceDefaults))
        }
      }
  }

  final class NullSyncHttpBuilderProvider extends JFunction[ApacheHttpClient.Builder, SdkHttpClient.Builder[_]] {
    override def apply(base: ApacheHttpClient.Builder): SdkHttpClient.Builder[_] = null
  }

  final class NullAsyncHttpBuilderProvider
      extends JFunction[NettyNioAsyncHttpClient.Builder, SdkAsyncHttpClient.Builder[_]] {
    override def apply(base: NettyNioAsyncHttpClient.Builder): SdkAsyncHttpClient.Builder[_] = null
  }

  /** Customizer that injects custom headers AND tries to sabotage retry=0 via both retryPolicy and retryStrategy. */
  final class RetrySabotagingV2SyncCustomizer extends Consumer[DynamoDbClientBuilder] {
    override def accept(builder: DynamoDbClientBuilder): Unit = {
      syncCustomizerCalls.incrementAndGet()
      builder.overrideConfiguration(
        builder
          .overrideConfiguration()
          .toBuilder
          .putHeader("X-Ppd-V2-Customizer", "applied")
          .retryStrategy(RetryMode.STANDARD)
          .build()
      )
    }
  }

  final class RetrySabotagingV2AsyncCustomizer extends Consumer[DynamoDbAsyncClientBuilder] {
    override def accept(builder: DynamoDbAsyncClientBuilder): Unit = {
      asyncCustomizerCalls.incrementAndGet()
      builder.overrideConfiguration(
        builder
          .overrideConfiguration()
          .toBuilder
          .putHeader("X-Ppd-V2-Async-Customizer", "applied")
          .retryPolicy(RetryPolicy.builder().numRetries(5).build())
          .build()
      )
    }
  }

  private object RetryEnablingPlugin extends SdkPlugin {
    override def configureClient(config: SdkServiceClientConfiguration.Builder): Unit = ()
  }

  final class PluginInjectingV2SyncCustomizer extends Consumer[DynamoDbClientBuilder] {
    override def accept(builder: DynamoDbClientBuilder): Unit = {
      syncCustomizerCalls.incrementAndGet()
      builder.addPlugin(RetryEnablingPlugin)
    }
  }

  final class PluginInjectingV2AsyncCustomizer extends Consumer[DynamoDbAsyncClientBuilder] {
    override def accept(builder: DynamoDbAsyncClientBuilder): Unit = {
      asyncCustomizerCalls.incrementAndGet()
      builder.addPlugin(RetryEnablingPlugin)
    }
  }

  final class BuildFailingV2SyncCustomizer extends Consumer[DynamoDbClientBuilder] {
    override def accept(builder: DynamoDbClientBuilder): Unit = {
      syncCustomizerCalls.incrementAndGet()
      builder.httpClientBuilder(ApacheHttpClient.builder())
    }
  }

  final class BuildFailingV2AsyncCustomizer extends Consumer[DynamoDbAsyncClientBuilder] {
    override def accept(builder: DynamoDbAsyncClientBuilder): Unit = {
      asyncCustomizerCalls.incrementAndGet()
      builder.httpClientBuilder(NettyNioAsyncHttpClient.builder())
    }
  }
}

final class V2CustomClientBuilderSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {
  import V2CustomClientBuilderSpec._

  private val system = ActorSystem("v2-custom-client-builder-spec")

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 10.seconds)
    super.afterAll()
  }

  private val defaults: Config =
    ConfigFactory.load().getConfig("j5ik2o.dynamo-db-defaults.dynamo-db-client")

  private def parseClientConfig(hocon: String): DynamoDBClientConfig = {
    val cfg = ConfigFactory.parseString(hocon).withFallback(defaults).resolve()
    DynamoDBClientConfig.fromConfig(cfg, legacyConfigFormat = false)
  }

  private final class TestDynamicAccessor[A: ClassTag](ctx: TestPluginContext)
      extends DynamicAccessor[A, TestPluginContext](ctx) {
    override def create(className: String): Try[A] =
      createInstanceFor_None(className, ctx.dynamicAccess)
        .recoverWith { case _ => createInstanceFor_DA(className, ctx.dynamicAccess) }
        .recoverWith { case _ =>
          createInstanceFor_PC(className, ctx.dynamicAccess, ctx.pluginConfig, Vector(classOf[PluginConfig]))
        }
        .recoverWith { case _ =>
          createInstanceFor_CTX(className, ctx.dynamicAccess, ctx, Vector(classOf[PluginContext]))
        }
  }

  private final class TestPluginContext(val clientConfigValue: DynamoDBClientConfig) extends PluginContext {
    override type This = TestPluginContext
    override def system: ActorSystem = V2CustomClientBuilderSpec.this.system
    override val pluginConfig: PluginConfig = new PluginConfig {
      override val configRootPath: String                         = "j5ik2o.dynamo-db-journal"
      override val plugInLifecycleHandlerFactoryClassName: String = ""
      override val plugInLifecycleHandlerClassName: String        = ""
      override val v1AsyncClientFactoryClassName: String          = ""
      override val v1SyncClientFactoryClassName: String           = ""
      override val v1DaxAsyncClientFactoryClassName: String       = ""
      override val v1DaxSyncClientFactoryClassName: String        = ""
      override val v2AsyncClientFactoryClassName: String          = classOf[V2AsyncClientFactory.Default].getName
      override val v2SyncClientFactoryClassName: String           = classOf[V2SyncClientFactory.Default].getName
      override val tableName: String                              = "Journal"
      override val metricsReporterProviderClassName: String       = ""
      override val metricsReporterClassName: Option[String]       = None
      override val traceReporterProviderClassName: String         = ""
      override val traceReporterClassName: Option[String]         = None
      override val clientConfig: DynamoDBClientConfig             = clientConfigValue
    }
    override def newDynamicAccessor[A: ClassTag](): DynamicAccessor[A, This] =
      new TestDynamicAccessor[A](this)
  }

  "ordinary clients in a v2-dax journal accept only HTTP DynamoDB endpoints" in {
    val endpoints = Seq(
      "dax://cluster:8111",
      "daxs://cluster:9111",
      "a:8111,b:8111",
      "cluster:8111",
      "http://example.invalid",
      "https://example.invalid"
    )
    endpoints.foreach { endpoint =>
      val ctx = new TestPluginContext(parseClientConfig(s"""
        |client-version = v2-dax
        |region = "ap-northeast-1"
        |endpoint = "$endpoint"
        |""".stripMargin))
      val expected = Option.when(endpoint.startsWith("http"))(java.net.URI.create(endpoint))
      val sync     = V2ClientBuilderUtils.buildSync(ctx)
      try Option(sync.serviceClientConfiguration().endpointOverride().orElse(null)) shouldBe expected
      finally sync.close()
      val async = V2ClientBuilderUtils.buildAsync(ctx)
      try Option(async.serviceClientConfiguration().endpointOverride().orElse(null)) shouldBe expected
      finally async.close()
    }
  }

  "Design (A) standard v2 config" - {
    "applies standard HTTP/override settings and custom AwsCredentialsProviderProvider" in {
      resetCounters()
      val cc = parseClientConfig(
        s"""
           |client-version = "v2"
           |client-type = "sync"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v2 {
           |  aws-credentials-provider-provider-class-name = "${classOf[CustomV2CredentialsProviderProvider].getName}"
           |  api-call-timeout = 9s
           |  headers { "X-Control" = ["v2-std"] }
           |  sync { max-connections = 33 }
           |}
           |""".stripMargin
      )
      val ctx            = new TestPluginContext(cc)
      val (client, http) = V2ClientUtils.createV2SyncClientOneAttempt(ctx, "j5ik2o.dynamo-db-journal")
      try {
        credentialsCalls.get() shouldBe 1
        client.serviceClientConfiguration().overrideConfiguration().headers().get("X-Control").get(0) shouldBe "v2-std"
        client.serviceClientConfiguration().overrideConfiguration().apiCallTimeout().get().toMillis shouldBe 9000L
        client
          .serviceClientConfiguration()
          .overrideConfiguration()
          .retryPolicy()
          .get()
          .numRetries() shouldBe 0
      } finally {
        client.close()
        http.close()
      }
    }

    "does not pass zero connection-timeout to ApacheHttpClient when socket-timeout is positive (existing bug regression)" in {
      val cc = parseClientConfig(
        """
          |client-version = "v2"
          |client-type = "sync"
          |v2.sync {
          |  socket-timeout = 5000ms
          |  connection-timeout = 0s
          |  connection-acquisition-timeout = 0s
          |}
          |""".stripMargin
      )
      val ctx = new TestPluginContext(cc)
      noException should be thrownBy {
        val http = V2HttpClientBuilderUtils.setupSync(ctx.pluginConfig).build()
        http.close()
      }
    }

    "accepts an ExecutionInterceptor class in execution-interceptor-class-names (existing bug regression)" in {
      noException should be thrownBy {
        parseClientConfig(
          s"""
             |client-version = "v2"
             |v2.execution-interceptor-class-names = ["${classOf[NoOpExecutionInterceptor].getName}"]
             |""".stripMargin
        )
      }
    }

    "rejects non-ExecutionInterceptor classes in execution-interceptor-class-names" in {
      an[IllegalArgumentException] should be thrownBy {
        parseClientConfig(
          s"""
             |client-version = "v2"
             |v2.execution-interceptor-class-names = ["${classOf[NoOpMetricPublisher].getName}"]
             |""".stripMargin
        )
      }
      an[IllegalArgumentException] should be thrownBy {
        parseClientConfig(
          """
            |client-version = "v2"
            |v2.execution-interceptor-class-names = ["java.lang.String"]
            |""".stripMargin
        )
      }
    }
  }

  "Design (B) v2 HTTP builder provider & client builder customizer SPI" - {
    "applies sync http-client-builder-provider and client-builder-customizer while forcing retry=0 and owning HTTP close" in {
      resetCounters()
      val cc = parseClientConfig(
        s"""
           |client-version = "v2"
           |client-type = "sync"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v2 {
           |  aws-credentials-provider-provider-class-name = "${classOf[CustomV2CredentialsProviderProvider].getName}"
           |  sync {
           |    http-client-builder-provider-class-name = "${classOf[CountingSyncHttpBuilderProvider].getName}"
           |    client-builder-customizer-class-name = "${classOf[RetrySabotagingV2SyncCustomizer].getName}"
           |  }
           |}
           |""".stripMargin
      )
      val ctx            = new TestPluginContext(cc)
      val (client, http) = V2ClientUtils.createV2SyncClientOneAttempt(ctx, "j5ik2o.dynamo-db-journal")
      try {
        syncHttpBuilds.get() shouldBe 1
        syncHttpCloses.get() shouldBe 0
        syncCustomizerCalls.get() shouldBe 1
        val overrideCfg = client.serviceClientConfiguration().overrideConfiguration()
        overrideCfg.headers().get("X-Ppd-V2-Customizer").get(0) shouldBe "applied"
        overrideCfg.retryPolicy().get().numRetries() shouldBe 0
      } finally {
        client.close()
        http.close()
      }
      syncHttpCloses.get() shouldBe 1
    }

    "applies async http-client-builder-provider and client-builder-customizer while forcing retry=0 and owning HTTP close" in {
      resetCounters()
      val cc = parseClientConfig(
        s"""
           |client-version = "v2"
           |client-type = "async"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v2 {
           |  aws-credentials-provider-provider-class-name = "${classOf[CustomV2CredentialsProviderProvider].getName}"
           |  async {
           |    http-client-builder-provider-class-name = "${classOf[CountingAsyncHttpBuilderProvider].getName}"
           |    client-builder-customizer-class-name = "${classOf[RetrySabotagingV2AsyncCustomizer].getName}"
           |  }
           |}
           |""".stripMargin
      )
      val ctx            = new TestPluginContext(cc)
      val (client, http) = V2ClientUtils.createV2AsyncClientOneAttempt(ctx)
      try {
        asyncHttpBuilds.get() shouldBe 1
        asyncHttpCloses.get() shouldBe 0
        asyncCustomizerCalls.get() shouldBe 1
        val overrideCfg = client.serviceClientConfiguration().overrideConfiguration()
        overrideCfg.headers().get("X-Ppd-V2-Async-Customizer").get(0) shouldBe "applied"
        overrideCfg.retryPolicy().get().numRetries() shouldBe 0
      } finally {
        client.close()
        http.close()
      }
      asyncHttpCloses.get() shouldBe 1
    }

    "rejects SdkPlugin on one-attempt sync and async clients and unwinds the dedicated HTTP client immediately" in {
      resetCounters()
      val syncCfg = parseClientConfig(
        s"""
           |client-version = "v2"
           |client-type = "sync"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v2 {
           |  aws-credentials-provider-provider-class-name = "${classOf[CustomV2CredentialsProviderProvider].getName}"
           |  sync {
           |    http-client-builder-provider-class-name = "${classOf[CountingSyncHttpBuilderProvider].getName}"
           |    client-builder-customizer-class-name = "${classOf[PluginInjectingV2SyncCustomizer].getName}"
           |  }
           |}
           |""".stripMargin
      )
      an[IllegalArgumentException] should be thrownBy {
        val (c, h) =
          V2ClientUtils.createV2SyncClientOneAttempt(new TestPluginContext(syncCfg), "j5ik2o.dynamo-db-journal")
        try c.close()
        finally h.close()
      }
      syncHttpBuilds.get() shouldBe 1
      syncHttpCloses.get() shouldBe 1

      val asyncCfg = parseClientConfig(
        s"""
           |client-version = "v2"
           |client-type = "async"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v2 {
           |  aws-credentials-provider-provider-class-name = "${classOf[CustomV2CredentialsProviderProvider].getName}"
           |  async {
           |    http-client-builder-provider-class-name = "${classOf[CountingAsyncHttpBuilderProvider].getName}"
           |    client-builder-customizer-class-name = "${classOf[PluginInjectingV2AsyncCustomizer].getName}"
           |  }
           |}
           |""".stripMargin
      )
      an[IllegalArgumentException] should be thrownBy {
        val (c, h) = V2ClientUtils.createV2AsyncClientOneAttempt(new TestPluginContext(asyncCfg))
        try c.close()
        finally h.close()
      }
      asyncHttpBuilds.get() shouldBe 1
      asyncHttpCloses.get() shouldBe 1
    }

    "rejects null returned by http-client-builder-provider before building any HTTP client" in {
      val syncCfg = parseClientConfig(
        s"""
           |client-version = "v2"
           |client-type = "sync"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v2.sync.http-client-builder-provider-class-name = "${classOf[NullSyncHttpBuilderProvider].getName}"
           |""".stripMargin
      )
      an[IllegalArgumentException] should be thrownBy {
        val (c, h) =
          V2ClientUtils.createV2SyncClientOneAttempt(new TestPluginContext(syncCfg), "j5ik2o.dynamo-db-journal")
        try c.close()
        finally h.close()
      }

      val asyncCfg = parseClientConfig(
        s"""
           |client-version = "v2"
           |client-type = "async"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v2.async.http-client-builder-provider-class-name = "${classOf[NullAsyncHttpBuilderProvider].getName}"
           |""".stripMargin
      )
      an[IllegalArgumentException] should be thrownBy {
        val (c, h) = V2ClientUtils.createV2AsyncClientOneAttempt(new TestPluginContext(asyncCfg))
        try c.close()
        finally h.close()
      }
    }

    "unwinds the dedicated HTTP client immediately when credentials provider fails on the 2nd acquisition" in {
      resetCounters()
      fail2ndCreds = true
      val syncCfg = parseClientConfig(
        s"""
           |client-version = "v2"
           |client-type = "sync"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v2 {
           |  aws-credentials-provider-provider-class-name = "${classOf[CustomV2CredentialsProviderProvider].getName}"
           |  sync.http-client-builder-provider-class-name = "${classOf[CountingSyncHttpBuilderProvider].getName}"
           |}
           |""".stripMargin
      )
      val ctx      = new TestPluginContext(syncCfg)
      val ordinary = V2ClientUtils.createV2SyncClient(ctx, "j5ik2o.dynamo-db-journal")
      try {
        syncHttpBuilds.get() shouldBe 1
        an[IllegalStateException] should be thrownBy {
          V2ClientUtils.createV2SyncClientOneAttempt(ctx, "j5ik2o.dynamo-db-journal")
        }
        syncHttpBuilds.get() shouldBe 2
        syncHttpCloses.get() shouldBe 1
      } finally ordinary.close()
    }

    "validates v2 provider and customizer class names only when client-version is v2" in {
      an[IllegalArgumentException] should be thrownBy {
        parseClientConfig(
          """
            |client-version = "v2"
            |v2.sync.http-client-builder-provider-class-name = "java.lang.String"
            |""".stripMargin
        )
      }
      a[ClassNotFoundException] should be thrownBy {
        parseClientConfig(
          """
            |client-version = "v2"
            |v2.async.client-builder-customizer-class-name = "com.example.NoSuchV2Customizer"
            |""".stripMargin
        )
      }
      noException should be thrownBy {
        parseClientConfig(
          """
            |client-version = "v1"
            |v2.sync.http-client-builder-provider-class-name = "com.example.NoSuchV2Provider"
            |""".stripMargin
        )
      }
    }

    "unwinds the ordinary sync HTTP client when builder.build() fails after customizer runs" in {
      resetCounters()
      val syncCfg = parseClientConfig(
        s"""
           |client-version = "v2"
           |client-type = "sync"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v2 {
           |  aws-credentials-provider-provider-class-name = "${classOf[CustomV2CredentialsProviderProvider].getName}"
           |  sync {
           |    http-client-builder-provider-class-name = "${classOf[CountingSyncHttpBuilderProvider].getName}"
           |    client-builder-customizer-class-name = "${classOf[BuildFailingV2SyncCustomizer].getName}"
           |  }
           |}
           |""".stripMargin
      )
      an[IllegalArgumentException] should be thrownBy {
        val client = V2ClientUtils.createV2SyncClient(new TestPluginContext(syncCfg), "j5ik2o.dynamo-db-journal")
        client.close()
      }
      syncCustomizerCalls.get() shouldBe 1
      syncHttpBuilds.get() shouldBe 1
      syncHttpCloses.get() shouldBe 1
    }

    "unwinds the ordinary async HTTP client when builder.build() fails after customizer runs" in {
      resetCounters()
      val asyncCfg = parseClientConfig(
        s"""
           |client-version = "v2"
           |client-type = "async"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v2 {
           |  aws-credentials-provider-provider-class-name = "${classOf[CustomV2CredentialsProviderProvider].getName}"
           |  async {
           |    http-client-builder-provider-class-name = "${classOf[CountingAsyncHttpBuilderProvider].getName}"
           |    client-builder-customizer-class-name = "${classOf[BuildFailingV2AsyncCustomizer].getName}"
           |  }
           |}
           |""".stripMargin
      )
      an[IllegalArgumentException] should be thrownBy {
        val client = V2ClientUtils.createV2AsyncClient(new TestPluginContext(asyncCfg))
        client.close()
      }
      asyncCustomizerCalls.get() shouldBe 1
      asyncHttpBuilds.get() shouldBe 1
      asyncHttpCloses.get() shouldBe 1
    }
  }
}
