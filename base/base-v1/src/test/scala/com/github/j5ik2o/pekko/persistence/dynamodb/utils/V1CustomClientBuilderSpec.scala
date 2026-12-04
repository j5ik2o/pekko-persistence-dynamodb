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

import com.amazonaws.{ ClientConfiguration, Protocol }
import com.amazonaws.auth.{ AWSCredentialsProvider, AWSStaticCredentialsProvider, BasicAWSCredentials }
import com.amazonaws.client.builder.ExecutorFactory
import com.amazonaws.retry.{ PredefinedRetryPolicies, RetryMode }
import com.amazonaws.services.dynamodbv2.{
  AmazonDynamoDBAsyncClient,
  AmazonDynamoDBAsyncClientBuilder,
  AmazonDynamoDBClientBuilder
}
import com.github.j5ik2o.pekko.persistence.dynamodb.client.v1.AWSCredentialsProviderProvider
import com.github.j5ik2o.pekko.persistence.dynamodb.config.PluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.DynamoDBClientConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.context.PluginContext
import com.typesafe.config.{ Config, ConfigFactory }
import org.apache.pekko.actor.ActorSystem
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{ ExecutorService, Executors }
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.reflect.ClassTag
import scala.util.Try

object V1CustomClientBuilderSpec {

  private[utils] def runtimeCreds(tag: String): BasicAWSCredentials = {
    val ak = Seq("test", "v1", tag, "id").mkString("-")
    val sk = Seq("test", "v1", tag, "val").mkString("-")
    new BasicAWSCredentials(ak, sk)
  }

  val syncCustomizerCalls                                    = new AtomicInteger(0)
  val asyncCustomizerCalls                                   = new AtomicInteger(0)
  val executorFactoryCalls                                   = new AtomicInteger(0)
  @volatile var lastCreatedExecutor: Option[ExecutorService] = None

  def resetCounters(): Unit = {
    syncCustomizerCalls.set(0)
    asyncCustomizerCalls.set(0)
    executorFactoryCalls.set(0)
    lastCreatedExecutor = None
  }

  final class CustomV1CredentialsProviderProvider extends AWSCredentialsProviderProvider {
    override def create: Option[AWSCredentialsProvider] =
      Some(new AWSStaticCredentialsProvider(runtimeCreds("provider")))
  }

  /** Customizer that injects non-standard HTTP/TLS/header settings AND deliberately tries to re-enable retries. */
  final class RetrySabotagingV1SyncCustomizer extends Consumer[AmazonDynamoDBClientBuilder] {
    override def accept(builder: AmazonDynamoDBClientBuilder): Unit = {
      syncCustomizerCalls.incrementAndGet()
      val cc = Option(builder.getClientConfiguration).getOrElse(new ClientConfiguration())
      cc.setPreemptiveBasicProxyAuth(true)
      cc.addHeader("X-Ppd-V1-Customizer", "applied")
      // Deliberate retry sabotage: the dedicated one-attempt client must override all of these back to retry=0.
      cc.setRetryPolicy(PredefinedRetryPolicies.getDynamoDBDefaultRetryPolicyWithCustomMaxRetries(5))
      cc.setMaxErrorRetry(5)
      cc.setUseThrottleRetries(true)
      cc.setRetryMode(RetryMode.STANDARD)
      builder.setClientConfiguration(cc)
    }
  }

  final class RetrySabotagingV1AsyncCustomizer extends Consumer[AmazonDynamoDBAsyncClientBuilder] {
    override def accept(builder: AmazonDynamoDBAsyncClientBuilder): Unit = {
      asyncCustomizerCalls.incrementAndGet()
      val cc = Option(builder.getClientConfiguration).getOrElse(new ClientConfiguration())
      cc.setPreemptiveBasicProxyAuth(true)
      cc.addHeader("X-Ppd-V1-Async-Customizer", "applied")
      cc.setRetryPolicy(PredefinedRetryPolicies.getDynamoDBDefaultRetryPolicyWithCustomMaxRetries(5))
      cc.setMaxErrorRetry(5)
      cc.setUseThrottleRetries(true)
      cc.setRetryMode(RetryMode.STANDARD)
      builder.setClientConfiguration(cc)
      builder.setExecutorFactory(new ExecutorFactory {
        override def newExecutor(): ExecutorService = {
          executorFactoryCalls.incrementAndGet()
          val exec = Executors.newFixedThreadPool(1)
          lastCreatedExecutor = Some(exec)
          exec
        }
      })
    }
  }
}

final class V1CustomClientBuilderSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {
  import V1CustomClientBuilderSpec._

  private val system = ActorSystem("v1-custom-client-builder-spec")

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
    override def system: ActorSystem = V1CustomClientBuilderSpec.this.system
    override val pluginConfig: PluginConfig = new PluginConfig {
      override val configRootPath: String                         = "j5ik2o.dynamo-db-journal"
      override val plugInLifecycleHandlerFactoryClassName: String = ""
      override val plugInLifecycleHandlerClassName: String        = ""
      override val v1AsyncClientFactoryClassName: String          = classOf[V1AsyncClientFactory.Default].getName
      override val v1SyncClientFactoryClassName: String           = classOf[V1SyncClientFactory.Default].getName
      override val v1DaxAsyncClientFactoryClassName: String       = ""
      override val v1DaxSyncClientFactoryClassName: String        = ""
      override val v2AsyncClientFactoryClassName: String          = ""
      override val v2SyncClientFactoryClassName: String           = ""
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

  private def readPrivateClientConfiguration(client: AnyRef): ClientConfiguration = {
    def findField(cls: Class[_]): Option[java.lang.reflect.Field] =
      if (cls == null) None
      else
        cls.getDeclaredFields
          .find(_.getName == "clientConfiguration")
          .orElse(findField(cls.getSuperclass))
    val field = findField(client.getClass).getOrElse(fail(s"clientConfiguration field not found on ${client.getClass}"))
    field.setAccessible(true)
    field.get(client).asInstanceOf[ClientConfiguration]
  }

  "ordinary builders in a v1-dax journal use its region and credentials without its cluster endpoint" in {
    val daxProvider   = classOf[com.amazonaws.auth.EnvironmentVariableCredentialsProvider]
    val plainProvider = classOf[com.amazonaws.auth.SystemPropertiesCredentialsProvider]
    for {
      endpoint <- Seq("cluster:8111", "dax://cluster:8111", "a:8111,b:8111", "https://example.invalid")
      overrideCredentials <- Seq(true, false)
    } {
      val cc = parseClientConfig(s"""
           |client-version = v1-dax
           |endpoint = "$endpoint"
           |region = "ap-northeast-1"
           |v1.aws-credentials-provider-class-name = "${plainProvider.getName}"
           |v1-dax.aws-credentials-provider-class-name = ${if (overrideCredentials) "\"" + daxProvider.getName + "\""
                                   else "null"}
           |""".stripMargin)
      val ctx   = new TestPluginContext(cc)
      val sync  = V1ClientBuilderUtils.setupSync(ctx)
      val async = V1ClientBuilderUtils.setupAsync(ctx)
      Seq(sync.getEndpoint, async.getEndpoint) shouldBe Seq(null, null)
      Seq(sync.getRegion, async.getRegion) shouldBe Seq.fill(2)("ap-northeast-1")
      val provider = if (overrideCredentials) daxProvider else plainProvider
      Seq(sync.getCredentials.getClass, async.getCredentials.getClass) shouldBe Seq.fill(2)(provider)
    }
  }

  "Design (A) standard v1 config" - {
    "applies standard HTTP settings and custom AWSCredentialsProviderProvider" in {
      val cc = parseClientConfig(
        s"""
           |client-version = "v1"
           |client-type = "sync"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v1 {
           |  aws-credentials-provider-provider-class-name = "${classOf[CustomV1CredentialsProviderProvider].getName}"
           |  client-configuration {
           |    max-connections = 77
           |    connection-timeout = 3456ms
           |    socket-timeout = 12345ms
           |    proxy-host = "127.0.0.1"
           |    proxy-port = 18080
           |    headers { "X-Control" = "v1-std" }
           |  }
           |}
           |""".stripMargin
      )
      val ctx     = new TestPluginContext(cc)
      val builder = V1ClientBuilderUtils.setupSync(ctx)
      val cfg     = builder.getClientConfiguration
      cfg.getMaxConnections shouldBe 77
      cfg.getConnectionTimeout shouldBe 3456
      cfg.getSocketTimeout shouldBe 12345
      cfg.getProxyHost shouldBe "127.0.0.1"
      cfg.getProxyPort shouldBe 18080
      cfg.getHeaders.get("X-Control") shouldBe "v1-std"
      builder.getCredentials.getCredentials.getAWSAccessKeyId shouldBe runtimeCreds("provider").getAWSAccessKeyId
    }

    "preserves endpoint protocol HTTPS when proxy-protocol is set to HTTP (existing bug regression)" in {
      val cc = parseClientConfig(
        """
          |client-version = "v1"
          |client-type = "sync"
          |v1.client-configuration {
          |  protocol = "HTTPS"
          |  proxy-protocol = "HTTP"
          |  proxy-host = "127.0.0.1"
          |  proxy-port = 18080
          |}
          |""".stripMargin
      )
      val ctx = new TestPluginContext(cc)
      val cfg = V1ClientConfigurationUtils.setup(ctx)
      cfg.getProtocol shouldBe Protocol.HTTPS
      cfg.getProxyProtocol shouldBe Protocol.HTTP
    }
  }

  "Design (B) v1 builder customizer SPI and retry=0 enforcement" - {
    "applies sync-client-builder-customizer on ordinary and one-attempt clients while forcing retry=0 on one-attempt" in {
      resetCounters()
      val cc = parseClientConfig(
        s"""
           |client-version = "v1"
           |client-type = "sync"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v1 {
           |  sync-client-builder-customizer-class-name = "${classOf[RetrySabotagingV1SyncCustomizer].getName}"
           |}
           |""".stripMargin
      )
      val ctx = new TestPluginContext(cc)

      val ordinaryBuilder = V1ClientBuilderUtils.setupSync(ctx)
      syncCustomizerCalls.get() shouldBe 1
      ordinaryBuilder.getClientConfiguration.isPreemptiveBasicProxyAuth shouldBe true
      ordinaryBuilder.getClientConfiguration.getHeaders.get("X-Ppd-V1-Customizer") shouldBe "applied"
      ordinaryBuilder.getClientConfiguration.getMaxErrorRetry shouldBe 5

      val oneAttempt = V1ClientUtils.createV1SyncClientOneAttempt(ctx, "j5ik2o.dynamo-db-journal")
      try {
        syncCustomizerCalls.get() shouldBe 2
        val effective = readPrivateClientConfiguration(oneAttempt)
        effective.isPreemptiveBasicProxyAuth shouldBe true
        effective.getHeaders.get("X-Ppd-V1-Customizer") shouldBe "applied"
        effective.getRetryPolicy shouldBe PredefinedRetryPolicies.NO_RETRY_POLICY
        effective.getMaxErrorRetry shouldBe 0
        effective.useThrottledRetries() shouldBe false
        effective.getRetryMode shouldBe RetryMode.LEGACY
      } finally oneAttempt.shutdown()
    }

    "applies async-client-builder-customizer including ExecutorFactory, forces retry=0, and shuts down executor" in {
      resetCounters()
      val cc = parseClientConfig(
        s"""
           |client-version = "v1"
           |client-type = "async"
           |endpoint = "http://127.0.0.1:8000/"
           |region = "ap-northeast-1"
           |v1 {
           |  async-client-builder-customizer-class-name = "${classOf[RetrySabotagingV1AsyncCustomizer].getName}"
           |}
           |""".stripMargin
      )
      val ctx        = new TestPluginContext(cc)
      val oneAttempt = V1ClientUtils.createV1AsyncClientOneAttempt(ctx)
      val exec =
        try {
          asyncCustomizerCalls.get() shouldBe 1
          executorFactoryCalls.get() shouldBe 1
          val effective = readPrivateClientConfiguration(oneAttempt)
          effective.isPreemptiveBasicProxyAuth shouldBe true
          effective.getHeaders.get("X-Ppd-V1-Async-Customizer") shouldBe "applied"
          effective.getRetryPolicy shouldBe PredefinedRetryPolicies.NO_RETRY_POLICY
          effective.getMaxErrorRetry shouldBe 0
          effective.useThrottledRetries() shouldBe false
          effective.getRetryMode shouldBe RetryMode.LEGACY
          val asyncImpl = oneAttempt.asInstanceOf[AmazonDynamoDBAsyncClient]
          asyncImpl.getExecutorService shouldBe lastCreatedExecutor.get
          asyncImpl.getExecutorService
        } finally oneAttempt.shutdown()
      exec.isShutdown shouldBe true
    }

    "validates v1 customizer class names only when client-version is v1" in {
      an[IllegalArgumentException] should be thrownBy {
        parseClientConfig(
          """
            |client-version = "v1"
            |v1.sync-client-builder-customizer-class-name = "java.lang.String"
            |""".stripMargin
        )
      }
      a[ClassNotFoundException] should be thrownBy {
        parseClientConfig(
          """
            |client-version = "v1"
            |v1.async-client-builder-customizer-class-name = "com.example.NoSuchV1Customizer"
            |""".stripMargin
        )
      }
      noException should be thrownBy {
        parseClientConfig(
          """
            |client-version = "v2"
            |v1.sync-client-builder-customizer-class-name = "com.example.NoSuchV1Customizer"
            |""".stripMargin
        )
      }
    }
  }
}
