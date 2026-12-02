package com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced

import org.apache.pekko.actor.{ ActorRef, ActorSystem }
import org.apache.pekko.testkit.{ ImplicitSender, TestKit, TestProbe }
import com.amazonaws.services.dynamodbv2.model.{ AttributeValue, QueryRequest, QueryResult }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced.CounterProtocol.GetValueReply
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalPluginContext
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.{ JournalRowWriteDriver, WriteJournalDaoImpl }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization.ByteArrayJournalSerializer
import org.apache.pekko.serialization.SerializationExtension
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ConfigHelper, DockerAssignedPort, DynamoDBContainerHelper }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.freespec.AnyFreeSpecLike

import com.amazonaws.ClientConfiguration
import com.amazonaws.auth.{ AWSCredentialsProvider, AWSStaticCredentialsProvider, BasicSessionCredentials }
import com.amazonaws.client.builder.ExecutorFactory
import com.amazonaws.retry.{ PredefinedRetryPolicies, RetryMode => V1RetryMode }
import com.amazonaws.services.dynamodbv2.{
  AmazonDynamoDB,
  AmazonDynamoDBAsync,
  AmazonDynamoDBAsyncClientBuilder,
  AmazonDynamoDBClientBuilder
}
import com.github.j5ik2o.pekko.persistence.dynamodb.client.v1.AWSCredentialsProviderProvider
import com.github.j5ik2o.pekko.persistence.dynamodb.client.v2.AwsCredentialsProviderProvider
import com.github.j5ik2o.pekko.persistence.dynamodb.context.PluginContext
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{
  V1AsyncClientFactory,
  V1SyncClientFactory,
  V2AsyncClientFactory,
  V2SyncClientFactory
}
import software.amazon.awssdk.auth.credentials.{
  AwsCredentialsProvider,
  AwsSessionCredentials,
  StaticCredentialsProvider
}
import software.amazon.awssdk.core.retry.{ RetryMode => V2RetryMode, RetryPolicy => V2RetryPolicy }
import software.amazon.awssdk.http.{ ExecutableHttpRequest, HttpExecuteRequest, SdkHttpClient }
import software.amazon.awssdk.http.apache.{ ApacheHttpClient, ProxyConfiguration => ApacheProxyConfiguration }
import software.amazon.awssdk.http.async.{ AsyncExecuteRequest, SdkAsyncHttpClient }
import software.amazon.awssdk.http.nio.netty.{ NettyNioAsyncHttpClient, ProxyConfiguration => NettyProxyConfiguration }
import software.amazon.awssdk.services.dynamodb.{
  DynamoDbAsyncClient,
  DynamoDbAsyncClientBuilder,
  DynamoDbClient,
  DynamoDbClientBuilder
}
import software.amazon.awssdk.utils.AttributeMap

import java.net.URI
import java.util.UUID
import java.util.concurrent.{ CompletableFuture, ConcurrentLinkedQueue, ExecutorService, Executors }
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.{ Consumer, Function => JFunction }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

object CounterSpec {

  val legacyJournalMode = false

  private[eventsourced] def withResource[A, B](value: A)(release: A => Unit)(use: A => B): B =
    try use(value)
    finally release(value)
}

final class RecordingV1SyncFactory(ctx: PluginContext) extends V1SyncClientFactory {
  override def create: AmazonDynamoDB = RecordingJournalClients.record(ctx, new V1SyncClientFactory.Default(ctx).create)
}

final class RecordingV1AsyncFactory(ctx: PluginContext) extends V1AsyncClientFactory {
  override def create: AmazonDynamoDBAsync =
    RecordingJournalClients.record(ctx, new V1AsyncClientFactory.Default(ctx).create)
}

final class RecordingV2SyncFactory(ctx: PluginContext) extends V2SyncClientFactory {
  override def create: DynamoDbClient = RecordingJournalClients.record(ctx, new V2SyncClientFactory.Default(ctx).create)
}

final class RecordingV2AsyncFactory(ctx: PluginContext) extends V2AsyncClientFactory {
  override def create: DynamoDbAsyncClient =
    RecordingJournalClients.record(ctx, new V2AsyncClientFactory.Default(ctx).create)
}

private[eventsourced] object CustomTransportState {
  @volatile var proxyPort: Int        = 0
  @volatile var authTag: String       = "std"
  @volatile var fail2ndCreds: Boolean = false
  val credCalls                       = new AtomicInteger(0)
  val httpBuilds                      = new AtomicInteger(0)
  val dedicatedHttpCloses             = new AtomicInteger(0)
  val v1Executors                     = new ConcurrentLinkedQueue[ExecutorService]()

  def sessionTokenFor(tag: String): String   = Seq("tok", tag, "ppd").mkString("-")
  private def secretFor(tag: String): String = Seq("x", tag).mkString

  def reset(port: Int, tag: String, fail2nd: Boolean = false): Unit = {
    proxyPort = port; authTag = tag; fail2ndCreds = fail2nd
    credCalls.set(0); httpBuilds.set(0); dedicatedHttpCloses.set(0); v1Executors.clear()
  }

  def nextV1Creds(): AWSCredentialsProvider = {
    if (fail2ndCreds && credCalls.incrementAndGet() >= 2)
      throw new IllegalStateException("injected 2nd v1 credentials failure")
    new AWSStaticCredentialsProvider(new BasicSessionCredentials("x", secretFor(authTag), sessionTokenFor(authTag)))
  }

  def nextV2Creds(): AwsCredentialsProvider = {
    if (fail2ndCreds && credCalls.incrementAndGet() >= 2)
      throw new IllegalStateException("injected 2nd v2 credentials failure")
    StaticCredentialsProvider.create(AwsSessionCredentials.create("x", secretFor(authTag), sessionTokenFor(authTag)))
  }

  def configureV1Sabotage(cc: ClientConfiguration): ClientConfiguration = {
    if (proxyPort > 0) { cc.setProxyHost("127.0.0.1"); cc.setProxyPort(proxyPort) }
    cc.addHeader("X-Ppd-Spi", "spi-applied")
    cc.setRetryPolicy(PredefinedRetryPolicies.getDynamoDBDefaultRetryPolicyWithCustomMaxRetries(5))
    cc.setMaxErrorRetry(5); cc.setUseThrottleRetries(true); cc.setRetryMode(V1RetryMode.STANDARD)
    cc
  }

  def wrapSyncHttp(delegate: SdkHttpClient): SdkHttpClient = {
    val index = httpBuilds.incrementAndGet()
    new SdkHttpClient {
      override def prepareRequest(r: HttpExecuteRequest): ExecutableHttpRequest = delegate.prepareRequest(r)
      override def clientName(): String                                         = delegate.clientName()
      override def close(): Unit = { if (index >= 2) dedicatedHttpCloses.incrementAndGet(); delegate.close() }
    }
  }

  def wrapAsyncHttp(delegate: SdkAsyncHttpClient): SdkAsyncHttpClient = {
    val index = httpBuilds.incrementAndGet()
    new SdkAsyncHttpClient {
      override def execute(r: AsyncExecuteRequest): CompletableFuture[Void] = delegate.execute(r)
      override def clientName(): String                                     = delegate.clientName()
      override def close(): Unit = { if (index >= 2) dedicatedHttpCloses.incrementAndGet(); delegate.close() }
    }
  }
}

final class CustomV1CredsProvider extends AWSCredentialsProviderProvider {
  override def create: Option[AWSCredentialsProvider] = Some(CustomTransportState.nextV1Creds())
}
final class CustomV2CredsProvider extends AwsCredentialsProviderProvider {
  override def create: Option[AwsCredentialsProvider] = Some(CustomTransportState.nextV2Creds())
}
final class SpiV1SyncBuilderCustomizer extends Consumer[AmazonDynamoDBClientBuilder] {
  override def accept(b: AmazonDynamoDBClientBuilder): Unit =
    b.setClientConfiguration(
      CustomTransportState.configureV1Sabotage(Option(b.getClientConfiguration).getOrElse(new ClientConfiguration()))
    )
}
final class SpiV1AsyncBuilderCustomizer extends Consumer[AmazonDynamoDBAsyncClientBuilder] {
  override def accept(b: AmazonDynamoDBAsyncClientBuilder): Unit = {
    b.setClientConfiguration(
      CustomTransportState.configureV1Sabotage(Option(b.getClientConfiguration).getOrElse(new ClientConfiguration()))
    )
    b.setExecutorFactory(new ExecutorFactory {
      override def newExecutor(): ExecutorService = {
        val exec = Executors.newFixedThreadPool(1); CustomTransportState.v1Executors.add(exec); exec
      }
    })
  }
}
final class SpiV2SyncHttpBuilderProvider extends JFunction[ApacheHttpClient.Builder, SdkHttpClient.Builder[_]] {
  override def apply(base: ApacheHttpClient.Builder): SdkHttpClient.Builder[_] = {
    if (CustomTransportState.proxyPort > 0)
      base.proxyConfiguration(
        ApacheProxyConfiguration
          .builder().endpoint(URI.create(s"http://127.0.0.1:${CustomTransportState.proxyPort}"))
          .useSystemPropertyValues(false).useEnvironmentVariableValues(false).build()
      )
    new SdkHttpClient.Builder[ApacheHttpClient.Builder] {
      override def buildWithDefaults(d: AttributeMap): SdkHttpClient =
        CustomTransportState.wrapSyncHttp(base.buildWithDefaults(d))
    }
  }
}
final class SpiV2AsyncHttpBuilderProvider
    extends JFunction[NettyNioAsyncHttpClient.Builder, SdkAsyncHttpClient.Builder[_]] {
  override def apply(base: NettyNioAsyncHttpClient.Builder): SdkAsyncHttpClient.Builder[_] = {
    if (CustomTransportState.proxyPort > 0)
      base.proxyConfiguration(
        NettyProxyConfiguration
          .builder().host("127.0.0.1").port(CustomTransportState.proxyPort).scheme("http")
          .useSystemPropertyValues(false).useEnvironmentVariableValues(false).build()
      )
    new SdkAsyncHttpClient.Builder[NettyNioAsyncHttpClient.Builder] {
      override def buildWithDefaults(d: AttributeMap): SdkAsyncHttpClient =
        CustomTransportState.wrapAsyncHttp(base.buildWithDefaults(d))
    }
  }
}
final class SpiV2SyncBuilderCustomizer extends Consumer[DynamoDbClientBuilder] {
  override def accept(b: DynamoDbClientBuilder): Unit =
    b.overrideConfiguration(
      b.overrideConfiguration().toBuilder.putHeader("X-Ppd-Spi", "spi-applied").retryStrategy(
          V2RetryMode.STANDARD
        ).build()
    )
}
final class SpiV2AsyncBuilderCustomizer extends Consumer[DynamoDbAsyncClientBuilder] {
  override def accept(b: DynamoDbAsyncClientBuilder): Unit =
    b.overrideConfiguration(
      b.overrideConfiguration().toBuilder
        .putHeader("X-Ppd-Spi", "spi-applied").retryPolicy(V2RetryPolicy.builder().numRetries(5).build()).build()
    )
}

abstract class BaseCounterSpec(
    _dynamoDBPort: Int,
    softDelete: Boolean,
    clientVersion: ClientVersion.Value,
    clientType: ClientType.Value
) extends TestKit(
      ActorSystem(
        "CounterSpec",
        ConfigHelper
          .config(
            Some("persistence-reference"),
            legacyConfigFormat = false,
            legacyJournalMode = CounterSpec.legacyJournalMode,
            dynamoDBHost = "127.0.0.1",
            dynamoDBPort = _dynamoDBPort,
            clientVersion = clientVersion.toString,
            clientType = clientType.toString,
            softDelete = softDelete
          )
      )
    )
    with AnyFreeSpecLike
    with BeforeAndAfterAll
    with ImplicitSender
    with ScalaFutures
    with DynamoDBContainerHelper {

  import CounterSpec.withResource

  implicit val pc: PatienceConfig = PatienceConfig(30.seconds, 1.seconds)

  override lazy val dynamoDBPort: Int = _dynamoDBPort

  override val legacyJournalTable: Boolean = CounterSpec.legacyJournalMode

  override def afterStartContainers(): Unit = {
    super.afterStartContainers()
    createTable()
  }

  override def beforeStopContainers(): Unit = {
    deleteTable()
    super.beforeStopContainers()
  }

  private def baseImage(key: (String, String)): Option[java.util.Map[String, AttributeValue]] = {
    val attributes =
      Map("pkey" -> new AttributeValue().withS(key._1), "skey" -> new AttributeValue().withS(key._2)).asJava
    Option(
      dynamoDBClient
        .getItem(
          new com.amazonaws.services.dynamodbv2.model.GetItemRequest(journalTableName, attributes)
            .withConsistentRead(true)
        ).getItem
    )
  }

  private def withDao[A](ctx: JournalPluginContext)(use: (JournalRowWriteDriver, WriteJournalDaoImpl) => A): A =
    withResource(ctx.journalRowWriteDriver)(_.dispose()) { driver =>
      val serializer = new ByteArrayJournalSerializer(
        SerializationExtension(system),
        ctx.pluginConfig.tagSeparator,
        ctx.metricsReporter,
        ctx.traceReporter
      )
      withResource(new WriteJournalDaoImpl(ctx, driver, serializer)(ctx.pluginExecutor, system))(_.dispose())(dao =>
        use(driver, dao)
      )
    }

  private def clientFactorySetting = {
    val factories = Map(
      (ClientVersion.V1, ClientType.Sync)  -> classOf[RecordingV1SyncFactory],
      (ClientVersion.V1, ClientType.Async) -> classOf[RecordingV1AsyncFactory],
      (ClientVersion.V2, ClientType.Sync)  -> classOf[RecordingV2SyncFactory],
      (ClientVersion.V2, ClientType.Async) -> classOf[RecordingV2AsyncFactory]
    )
    s"$clientVersion-$clientType-client-factory-class-name" -> factories(clientVersion -> clientType).getName
  }

  if (!softDelete) {
    for ((pluginBackoff, dropReply) <- Seq(false -> false, false -> true, true -> true)) {
      s"surface a committed lower Delete's missing HTTP response (plugin backoff=$pluginBackoff drop=$dropReply)" in {
        import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
        import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
        import org.apache.pekko.stream.scaladsl.{ Sink, Source }
        import scala.concurrent.Await
        import scala.util.Try

        withResource(new LowerDeleteReplyProxy(_dynamoDBPort))(_.close()) { proxy =>
          val journalConfig = com.typesafe.config.ConfigFactory
            .parseString(s"""
          |dynamo-db-client.endpoint = "http://127.0.0.1:${proxy.port}/"
          |legacy-keys-enabled = false
          |write-backoff { enabled = $pluginBackoff, min-backoff = 10ms, max-backoff = 20ms }
          |""".stripMargin).withFallback(system.settings.config.getConfig("j5ik2o.dynamo-db-journal"))
          val cfg = JournalPluginConfig.fromConfig(journalConfig)
          val ctx = JournalPluginContext(system, cfg)
          withDao(ctx) { (driver, dao) =>
            val pid = PersistenceId(s"wire-$clientVersion-$clientType-$pluginBackoff-$dropReply")
            def key(n: Int) = {
              val seq = SequenceNumber(n.toLong)
              ctx.partitionKeyResolver.resolve(pid, seq).asString -> ctx.sortKeyResolver.resolve(pid, seq).asString
            }
            def image(n: Int) = baseImage(key(n))
            def delete() =
              Try(Await.result(dao.deleteMessages(pid, SequenceNumber(10)).runWith(Sink.head), 60.seconds))
            Seq(5, 6, 10).foreach { n =>
              val row = JournalRow(pid, SequenceNumber(n.toLong), deleted = false, Array(n.toByte), n.toLong)
              Await.result(Source.single(row).via(driver.singlePutJournalRowFlow).runWith(Sink.head), 30.seconds)
            }
            val initial = image(6).get
            proxy.arm(if (dropReply) Some(key(5)) else None)
            val response   = delete()
            val first      = proxy.trace
            val after5     = image(5)
            val after6     = image(6)
            val after10    = image(10)
            val retry      = delete()
            val retryTrace = proxy.trace.drop(first.size)
            info(
              s"wire version=$clientVersion type=$clientType backoff=$pluginBackoff drop=$dropReply result=$response retry=$retry first=$first retryTrace=$retryTrace firstPresent=${after5.isDefined} nextPresent=${after6.isDefined} highestPresent=${after10.isDefined}"
            )
            val deletes = first.filter(_.operation == "DeleteItem").map(r => r.key -> r.status)
            assert(proxy.lost == dropReply)
            assert(after5.isEmpty)
            assert(after10.exists(row => row.get("deleted").getBOOL && row.get("message").getB.remaining() == 0))
            if (dropReply) {
              assert(deletes == Vector(Some(key(5)) -> 200))
              assert(response.isFailure && after6.contains(initial))
              assert(retryTrace.filter(_.operation == "DeleteItem").map(_.key) == Vector(Some(key(6))))
            } else {
              assert(deletes == Vector(Some(key(5)) -> 200, Some(key(6)) -> 200))
              assert(response.isSuccess && after6.isEmpty)
            }
            assert(retry == scala.util.Success(if (dropReply) 1L else 0L))
            assert(image(6).isEmpty && image(10) == after10)
          }
        }
      }
    }
  }

  if (!softDelete) {
    for (
      (custom, numbers, callEmpty) <- Seq(
        (false, Vector(5, 10), false),
        (true, Vector(5, 10), false),
        (true, Vector(10), false),
        (true, Vector.empty[Int], false),
        (true, Vector.empty[Int], true)
      )
    ) {
      s"keep ordinary SDK retries and release journal clients (custom factory=$custom rows=${numbers.mkString(",")} empty DAO=$callEmpty)" in {
        import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
        import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
        import com.typesafe.config.{ ConfigFactory, ConfigValueFactory }
        import org.apache.pekko.stream.scaladsl.{ Sink, Source }
        import scala.concurrent.Await
        import scala.util.Try

        withResource(new LowerDeleteReplyProxy(_dynamoDBPort))(_.close()) { proxy =>
          withResource(new JournalClientConnections(proxy.port))(_.close()) { sockets =>
            RecordingJournalClients.withClients(system) { calls =>
              val base = ConfigFactory
                .parseString(s"""
            |dynamo-db-client.endpoint = "http://127.0.0.1:${sockets.port}/"
            |legacy-keys-enabled = false
            |write-backoff.enabled = false
            |read-backoff.enabled = false
            |""".stripMargin).withFallback(system.settings.config.getConfig("j5ik2o.dynamo-db-journal"))
              val (setting, factory) = clientFactorySetting
              val configured = if (custom) base.withValue(setting, ConfigValueFactory.fromAnyRef(factory)) else base
              val cfg        = JournalPluginConfig.fromConfig(configured)
              val ctx        = JournalPluginContext(system, cfg)
              val (deletion, requests, before, after) = withDao(ctx) { (driver, dao) =>
                val pid = PersistenceId(s"factory-$clientVersion-$clientType-$custom-${numbers.mkString("-")}")
                def put(n: Int): Unit = {
                  val row = JournalRow(pid, SequenceNumber(n.toLong), deleted = false, Array(n.toByte), n.toLong)
                  Await.result(Source.single(row).via(driver.singlePutJournalRowFlow).runWith(Sink.head), 30.seconds)
                  ()
                }
                def assertRetried(op: String): Unit = {
                  val attempts = proxy.trace.filter(_.operation == op)
                  assert(attempts.map(_.status) == Vector(503, 200), attempts)
                  assert(
                    attempts.head.invocation.nonEmpty && attempts.head.invocation == attempts.last.invocation,
                    attempts
                  )
                }
                def key(n: Int): (String, String) = {
                  val seq = SequenceNumber(n.toLong)
                  ctx.partitionKeyResolver.resolve(pid, seq).asString -> ctx.sortKeyResolver
                    .resolve(pid, seq).asString
                }
                def images = numbers.map(n => baseImage(key(n)))
                numbers.foreach { n =>
                  put(n)
                  val row = baseImage(key(n)).get
                  row.put(
                    "write-token",
                    new AttributeValue().withB(java.nio.ByteBuffer.wrap(Array.fill[Byte](16)(n.toByte)))
                  )
                  row.put("fixture-marker", new AttributeValue().withS(s"full-image-$n"))
                  dynamoDBClient.putItem(journalTableName, row)
                }
                val before = images
                assert(before.forall(_.nonEmpty))
                proxy.arm(None)
                val upper = if (callEmpty) Some(10) else numbers.lastOption
                val deletion = upper.map { n =>
                  Try(Await.result(dao.deleteMessages(pid, SequenceNumber(n.toLong)).runWith(Sink.head), 30.seconds))
                }
                val requests = proxy.trace.map(_.operation)
                val after    = images
                proxy.refuseNext("PutItem")
                put(11)
                assertRetried("PutItem")
                proxy.refuseNext("Query")
                val highest = Await.result(driver.highestSequenceNr(pid, None, None).runWith(Sink.head), 30.seconds)
                assert(highest.contains(11L))
                assertRetried("Query")
                if (custom) {
                  val invoked = calls().flatten
                  assert(invoked.exists(_.startsWith("putItem")) && invoked.exists(_.startsWith("query")), invoked)
                }
                assert(sockets.openConnections > 0)
                (deletion, requests, before, after)
              }
              val remaining = sockets.remainingPortsAfterDispose(4.seconds)
              info(
                s"${if (callEmpty) "empty DAO " else ""}custom=$custom rows=$numbers deletion=$deletion requests=$requests unchanged=${before == after} present=${after.map(_.isDefined)} clientCalls=${calls()} remainingConnections=${remaining.size} ordinaryWritePorts=${proxy.ordinaryWritePorts} remainingPorts=$remaining"
              )
              // At the fixed PR head the ordinary v2 HTTP pool retains one socket after SDK close.
              // A new lower-only socket must close even if the ordinary socket happened to close first.
              val ordinaryLimit = if (clientVersion == ClientVersion.V2) 1 else 0
              assert(remaining.size <= ordinaryLimit && remaining.subsetOf(proxy.ordinaryWritePorts), remaining)
              if (custom) {
                val clients = calls()
                assert(clients.nonEmpty && clients.forall(_.count(n => n == "close" || n == "shutdown") == 1), clients)
              }
              val writes = requests.filterNot(op => op == "Query" || op == "GetItem" || op == "BatchGetItem")
              if (custom && numbers.size > 1) {
                assert(deletion.exists(_.isFailure) && writes.isEmpty && after == before, s"$deletion, $writes, $after")
              } else if (numbers.nonEmpty) {
                assert(deletion.exists(_.isSuccess), deletion)
                assert(writes.count(_ == "DeleteItem") == numbers.size - 1, writes)
                assert(after.dropRight(1).forall(_.isEmpty))
                assert(after.last.exists(r => r.get("deleted").getBOOL && r.get("message").getB.remaining() == 0))
              } else if (callEmpty) {
                assert(deletion.exists(_.toOption.contains(0L)), deletion)
                // #1070: empty GSI triggers read-only strong batch lag checks; zero mutations are issued.
                assert(
                  requests.headOption.contains("Query") &&
                  requests.forall(op => op == "Query" || op == "GetItem" || op == "BatchGetItem"),
                  requests
                )
              } else assert(requests.isEmpty)
            }
          }
        }
      }
    }
  }

  if (!softDelete) {
    "report a custom factory lower-delete refusal to the persistent actor before any mutation" in {
      import com.typesafe.config.ConfigValueFactory
      import org.apache.pekko.actor.Props
      import org.apache.pekko.persistence.{ DeleteMessagesFailure, DeleteMessagesSuccess, PersistentActor }
      withResource(new LowerDeleteReplyProxy(_dynamoDBPort))(_.close()) { proxy =>
        val prefix             = "j5ik2o.dynamo-db-journal."
        val (setting, factory) = clientFactorySetting
        val config = system.settings.config
          .withValue(prefix + setting, ConfigValueFactory.fromAnyRef(factory))
          .withValue(prefix + "legacy-keys-enabled", ConfigValueFactory.fromAnyRef(false))
          .withValue(
            prefix + "dynamo-db-client.endpoint",
            ConfigValueFactory.fromAnyRef(s"http://127.0.0.1:${proxy.port}/")
          )
        withResource(ActorSystem("FactoryDeleteReply", config))(a => TestKit.shutdownActorSystem(a)) { actors =>
          RecordingJournalClients.withClients(actors) { _ =>
            val replies = TestProbe()(actors)
            val id      = s"factory-actor-$clientVersion-$clientType"
            val ref = actors.actorOf(Props(new PersistentActor {
              override val persistenceId: String   = id
              override def receiveRecover: Receive = { case _ => () }
              override def receiveCommand: Receive = {
                case "append"                      => persist("event")(_ => replies.ref ! lastSequenceNr)
                case "delete"                      => deleteMessages(2)
                case result: DeleteMessagesSuccess => replies.ref ! result
                case result: DeleteMessagesFailure => replies.ref ! result
              }
            }))
            ref ! "append"
            replies.expectMsg(20.seconds, 1L)
            ref ! "append"
            replies.expectMsg(20.seconds, 2L)
            proxy.arm(None)
            ref ! "delete"
            val result =
              replies.expectMsgAnyClassOf(20.seconds, classOf[DeleteMessagesFailure], classOf[DeleteMessagesSuccess])
            val requests = proxy.trace.map(_.operation)
            info(s"custom actor $clientVersion/$clientType result=$result requests=$requests")
            result match {
              case DeleteMessagesFailure(cause, upper) => assert(upper == 2 && cause != null)
              case other                               => fail(s"expected DeleteMessagesFailure for 2, received $other")
            }
            assert(requests.nonEmpty && requests.forall(op => op == "Query" || op == "GetItem"), requests)
          }
        }
      }
    }
  }

  if (!softDelete) {
    "use the same configured endpoint and journal after removing a recording-only SDK factory" in {
      import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
      import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
      import com.typesafe.config.ConfigValueFactory
      import org.apache.pekko.stream.scaladsl.{ Sink, Source }
      import scala.concurrent.Await
      import scala.util.Try

      withResource(new LowerDeleteReplyProxy(_dynamoDBPort))(_.close()) { proxy =>
        val ordinary = system.settings.config
          .getConfig("j5ik2o.dynamo-db-journal")
          .withValue("dynamo-db-client.endpoint", ConfigValueFactory.fromAnyRef(s"http://127.0.0.1:${proxy.port}/"))
          .withValue("legacy-keys-enabled", ConfigValueFactory.fromAnyRef(false))
        val (setting, factory) = clientFactorySetting
        val custom             = ordinary.withValue(setting, ConfigValueFactory.fromAnyRef(factory))
        val pid                = PersistenceId(s"switch-$clientVersion-$clientType")
        val upper              = SequenceNumber(10)
        def run(config: com.typesafe.config.Config, seed: Boolean) = {
          val ctx = JournalPluginContext(system, JournalPluginConfig.fromConfig(config))
          withDao(ctx) { (driver, dao) =>
            for (n <- Vector(5, 10) if seed) {
              val row = JournalRow(pid, SequenceNumber(n.toLong), deleted = false, Array(n.toByte), n.toLong)
              Await.result(Source.single(row).via(driver.singlePutJournalRowFlow).runWith(Sink.head), 30.seconds)
            }
            val keys = Vector(5, 10).map { n =>
              val seq = SequenceNumber(n.toLong)
              ctx.partitionKeyResolver.resolve(pid, seq).asString -> ctx.sortKeyResolver.resolve(pid, seq).asString
            }
            val images = keys.map(baseImage)
            assert(images.forall(_.isDefined))
            assert(Await.result(driver.highestSequenceNr(pid, None, None).runWith(Sink.head), 30.seconds).contains(10L))
            proxy.arm(None)
            val result = Try(Await.result(dao.deleteMessages(pid, upper).runWith(Sink.head), 30.seconds))
            (result, proxy.trace.map(_.operation), images, keys.map(baseImage))
          }
        }
        RecordingJournalClients.withClients(system) { calls =>
          val (refused, first, original, retained) = run(custom, seed = true)
          assert(refused.failed.get.isInstanceOf[UnsupportedOperationException])
          assert(first == Vector("Query") && original == retained)
          assert(calls().exists(_.exists(_.startsWith("putItem"))))
          val (result, second, before, after) = run(ordinary, seed = false)
          info(
            s"same endpoint $clientVersion/$clientType recordingFactory=$refused $first standardFactory=$result $second"
          )
          assert(before == retained && result.get == 1L)
          // #1070: sparse sequence numbers (5, 10) trigger read-only strong discovery before UpdateItem -> DeleteItem.
          assert(
            second.headOption.contains("Query") &&
            second.takeRight(2) == Vector("UpdateItem", "DeleteItem") &&
            second.drop(1).dropRight(2).forall(op => op == "GetItem" || op == "BatchGetItem") &&
            second.count(_ == "GetItem") == 1,
            second
          )
          assert(
            after.head.isEmpty && after.last.exists(r =>
              r.get("deleted").getBOOL && r.get("message").getB.remaining() == 0
            )
          )
        }
      }
    }

    def verifyCustomWirePath(
        pidSuffix: String,
        tag: String,
        headerKey: String,
        headerVal: String,
        requireProxy: Boolean,
        buildBlock: (Int, Int) => String
    ): Unit = {
      import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
      import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
      import com.typesafe.config.ConfigFactory
      import org.apache.pekko.stream.scaladsl.{ Sink, Source }
      import scala.concurrent.Await
      import scala.util.Try

      val observed = new ConcurrentLinkedQueue[(String, Map[String, String])]()
      withResource(new LowerDeleteReplyProxy(_dynamoDBPort, onRequest = (op, h) => observed.add(op -> h)))(_.close()) {
        proxy =>
          withResource(new LocalForwardHttpProxy(proxy.port))(_.close()) { fwd =>
            CustomTransportState.reset(fwd.port, tag)
            val cfg = ConfigFactory
              .parseString(s"""
                |dynamo-db-client.access-key-id = null
                |dynamo-db-client.secret-access-key = null
                |legacy-keys-enabled = false
                |write-backoff.enabled = false
                |read-backoff.enabled = false
                |${buildBlock(proxy.port, fwd.port)}
                |""".stripMargin).withFallback(system.settings.config.getConfig("j5ik2o.dynamo-db-journal"))
            val ctx = JournalPluginContext(system, JournalPluginConfig.fromConfig(cfg))
            withDao(ctx) { (driver, dao) =>
              val pid = PersistenceId(s"$pidSuffix-$clientVersion-$clientType")
              def key(n: Int) = {
                val seq = SequenceNumber(n.toLong)
                ctx.partitionKeyResolver.resolve(pid, seq).asString -> ctx.sortKeyResolver.resolve(pid, seq).asString
              }
              Seq(5, 6, 10).foreach { n =>
                val row = JournalRow(pid, SequenceNumber(n.toLong), deleted = false, Array(n.toByte), n.toLong)
                Await.result(Source.single(row).via(driver.singlePutJournalRowFlow).runWith(Sink.head), 30.seconds)
              }
              val initial6 = baseImage(key(6)).get
              observed.clear()
              proxy.arm(Some(key(5)))
              val first = Try(Await.result(dao.deleteMessages(pid, SequenceNumber(10)).runWith(Sink.head), 60.seconds))
              val deletes = proxy.trace.filter(_.operation == "DeleteItem").map(r => r.key -> r.status)
              if (requireProxy) assert(fwd.totalRouted > 0)
              assert(proxy.lost && first.isFailure && deletes == Vector(Some(key(5)) -> 200))
              assert(baseImage(key(5)).isEmpty && baseImage(key(6)).contains(initial6))
              val expectedTok = CustomTransportState.sessionTokenFor(tag)
              val reqs        = observed.asScala.toVector
              assert(
                reqs.exists { case (op, h) =>
                  op == "DeleteItem" && h.get("x-amz-security-token").contains(expectedTok) &&
                  h.get(headerKey).contains(headerVal)
                },
                reqs
              )
              val retry = Await.result(dao.deleteMessages(pid, SequenceNumber(10)).runWith(Sink.head), 60.seconds)
              assert(retry == 1L && baseImage(key(6)).isEmpty)
              proxy.refuseNext("PutItem")
              val row11 = JournalRow(pid, SequenceNumber(11L), deleted = false, Array(11.toByte), 11L)
              Await.result(Source.single(row11).via(driver.singlePutJournalRowFlow).runWith(Sink.head), 30.seconds)
              assert(proxy.trace.filter(_.operation == "PutItem").map(_.status) == Vector(503, 200))
            }
          }
      }
    }

    "keep single-attempt lower deletes and ordinary retries with standard custom credentials and HTTP settings" in {
      verifyCustomWirePath(
        pidSuffix = "std-custom",
        tag = "std",
        headerKey = "x-ppd-control",
        headerVal = "std-http",
        requireProxy = clientVersion == ClientVersion.V1,
        buildBlock = (proxyPort, fwdPort) =>
          if (clientVersion == ClientVersion.V1)
            s"""dynamo-db-client.endpoint = "http://dynamodb.proxy-test.invalid:8000/"
               |dynamo-db-client.v1.aws-credentials-provider-provider-class-name = "${classOf[
                CustomV1CredsProvider
              ].getName}"
               |dynamo-db-client.v1.client-configuration.proxy-host = "127.0.0.1"
               |dynamo-db-client.v1.client-configuration.proxy-port = $fwdPort
               |dynamo-db-client.v1.client-configuration.max-connections = 12
               |dynamo-db-client.v1.client-configuration.headers."X-Ppd-Control" = "std-http"
               |""".stripMargin
          else
            s"""dynamo-db-client.endpoint = "http://127.0.0.1:$proxyPort/"
               |dynamo-db-client.v2.aws-credentials-provider-provider-class-name = "${classOf[
                CustomV2CredsProvider
              ].getName}"
               |dynamo-db-client.v2.sync.max-connections = 12
               |dynamo-db-client.v2.async.max-concurrency = 12
               |dynamo-db-client.v2.headers."X-Ppd-Control" = ["std-http"]
               |""".stripMargin
      )
    }

    "route ordinary and one-attempt lower deletes through custom HTTP and builder customizer SPI despite retry sabotage" in {
      verifyCustomWirePath(
        pidSuffix = "spi-custom",
        tag = "spi",
        headerKey = "x-ppd-spi",
        headerVal = "spi-applied",
        requireProxy = true,
        buildBlock = (_, _) => {
          val spi = (clientVersion, clientType) match {
            case (ClientVersion.V1, ClientType.Sync) =>
              s"""dynamo-db-client.v1.aws-credentials-provider-provider-class-name = "${classOf[
                  CustomV1CredsProvider
                ].getName}"
                 |dynamo-db-client.v1.sync-client-builder-customizer-class-name = "${classOf[
                  SpiV1SyncBuilderCustomizer
                ].getName}"""".stripMargin
            case (ClientVersion.V1, ClientType.Async) =>
              s"""dynamo-db-client.v1.aws-credentials-provider-provider-class-name = "${classOf[
                  CustomV1CredsProvider
                ].getName}"
                 |dynamo-db-client.v1.async-client-builder-customizer-class-name = "${classOf[
                  SpiV1AsyncBuilderCustomizer
                ].getName}"""".stripMargin
            case (ClientVersion.V2, ClientType.Sync) =>
              s"""dynamo-db-client.v2.aws-credentials-provider-provider-class-name = "${classOf[
                  CustomV2CredsProvider
                ].getName}"
                 |dynamo-db-client.v2.sync.http-client-builder-provider-class-name = "${classOf[
                  SpiV2SyncHttpBuilderProvider
                ].getName}"
                 |dynamo-db-client.v2.sync.client-builder-customizer-class-name = "${classOf[
                  SpiV2SyncBuilderCustomizer
                ].getName}"""".stripMargin
            case (ClientVersion.V2, ClientType.Async) =>
              s"""dynamo-db-client.v2.aws-credentials-provider-provider-class-name = "${classOf[
                  CustomV2CredsProvider
                ].getName}"
                 |dynamo-db-client.v2.async.http-client-builder-provider-class-name = "${classOf[
                  SpiV2AsyncHttpBuilderProvider
                ].getName}"
                 |dynamo-db-client.v2.async.client-builder-customizer-class-name = "${classOf[
                  SpiV2AsyncBuilderCustomizer
                ].getName}"""".stripMargin
            case other => fail(s"unexpected binding: $other")
          }
          s"""dynamo-db-client.endpoint = "http://dynamodb.proxy-test.invalid:8000/"\n$spi"""
        }
      )
      if (clientVersion == ClientVersion.V2) {
        assert(CustomTransportState.httpBuilds.get() == 2)
        assert(CustomTransportState.dedicatedHttpCloses.get() == 1)
      } else if (clientType == ClientType.Async) {
        val execs = CustomTransportState.v1Executors.asScala.toVector
        assert(execs.size == 2 && execs.forall(_.isShutdown))
      }
    }

    "unwind dedicated custom HTTP transport immediately when the 2nd credentials acquisition fails" in {
      import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
      import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
      import com.typesafe.config.ConfigFactory
      import org.apache.pekko.stream.scaladsl.{ Sink, Source }
      import scala.concurrent.Await
      import scala.util.Try

      withResource(new LowerDeleteReplyProxy(_dynamoDBPort))(_.close()) { proxy =>
        CustomTransportState.reset(0, "fault", fail2nd = true)
        val credsAndHttp = (clientVersion, clientType) match {
          case (ClientVersion.V1, _) =>
            s"""dynamo-db-client.v1.aws-credentials-provider-provider-class-name = "${classOf[
                CustomV1CredsProvider
              ].getName}""""
          case (ClientVersion.V2, ClientType.Sync) =>
            s"""dynamo-db-client.v2.aws-credentials-provider-provider-class-name = "${classOf[
                CustomV2CredsProvider
              ].getName}"
               |dynamo-db-client.v2.sync.http-client-builder-provider-class-name = "${classOf[
                SpiV2SyncHttpBuilderProvider
              ].getName}"""".stripMargin
          case (ClientVersion.V2, ClientType.Async) =>
            s"""dynamo-db-client.v2.aws-credentials-provider-provider-class-name = "${classOf[
                CustomV2CredsProvider
              ].getName}"
               |dynamo-db-client.v2.async.http-client-builder-provider-class-name = "${classOf[
                SpiV2AsyncHttpBuilderProvider
              ].getName}"""".stripMargin
          case other => fail(s"unexpected binding: $other")
        }
        val cfg = ConfigFactory
          .parseString(s"""
            |dynamo-db-client.endpoint = "http://127.0.0.1:${proxy.port}/"
            |dynamo-db-client.access-key-id = null
            |dynamo-db-client.secret-access-key = null
            |legacy-keys-enabled = false
            |$credsAndHttp
            |""".stripMargin).withFallback(system.settings.config.getConfig("j5ik2o.dynamo-db-journal"))
        val ctx = JournalPluginContext(system, JournalPluginConfig.fromConfig(cfg))
        withDao(ctx) { (driver, dao) =>
          val pid = PersistenceId(s"spi-fault-$clientVersion-$clientType")
          def key(n: Int) = {
            val seq = SequenceNumber(n.toLong)
            ctx.partitionKeyResolver.resolve(pid, seq).asString -> ctx.sortKeyResolver.resolve(pid, seq).asString
          }
          Seq(5, 10).foreach { n =>
            val row = JournalRow(pid, SequenceNumber(n.toLong), deleted = false, Array(n.toByte), n.toLong)
            Await.result(Source.single(row).via(driver.singlePutJournalRowFlow).runWith(Sink.head), 30.seconds)
          }
          val before5 = baseImage(key(5)).get
          proxy.arm(None)
          val result = Try(Await.result(dao.deleteMessages(pid, SequenceNumber(10)).runWith(Sink.head), 30.seconds))
          assert(result.isFailure && !proxy.trace.exists(_.operation == "DeleteItem"))
          assert(baseImage(key(5)).contains(before5))
          if (clientVersion == ClientVersion.V2) {
            assert(CustomTransportState.httpBuilds.get() == 2)
            assert(CustomTransportState.dedicatedHttpCloses.get() == 1)
          }
          val highest = Await.result(driver.highestSequenceNr(pid, None, None).runWith(Sink.head), 30.seconds)
          assert(highest.contains(10L))
        }
      }
    }

    "keep refusing a black-box custom client factory before any mutation even when customizer keys are configured" in {
      import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow
      import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
      import com.typesafe.config.{ ConfigFactory, ConfigValueFactory }
      import org.apache.pekko.stream.scaladsl.{ Sink, Source }
      import scala.concurrent.Await
      import scala.util.Try

      withResource(new LowerDeleteReplyProxy(_dynamoDBPort))(_.close()) { proxy =>
        CustomTransportState.reset(0, "bb")
        val (setting, factory) = clientFactorySetting
        val extraCustomizer = (clientVersion, clientType) match {
          case (ClientVersion.V1, ClientType.Sync) =>
            s"""dynamo-db-client.v1.sync-client-builder-customizer-class-name = "${classOf[
                SpiV1SyncBuilderCustomizer
              ].getName}""""
          case (ClientVersion.V1, ClientType.Async) =>
            s"""dynamo-db-client.v1.async-client-builder-customizer-class-name = "${classOf[
                SpiV1AsyncBuilderCustomizer
              ].getName}""""
          case (ClientVersion.V2, ClientType.Sync) =>
            s"""dynamo-db-client.v2.sync.http-client-builder-provider-class-name = "${classOf[
                SpiV2SyncHttpBuilderProvider
              ].getName}""""
          case (ClientVersion.V2, ClientType.Async) =>
            s"""dynamo-db-client.v2.async.http-client-builder-provider-class-name = "${classOf[
                SpiV2AsyncHttpBuilderProvider
              ].getName}""""
          case other => fail(s"unexpected binding: $other")
        }
        val cfg = ConfigFactory
          .parseString(s"""
            |dynamo-db-client.endpoint = "http://127.0.0.1:${proxy.port}/"
            |legacy-keys-enabled = false
            |$extraCustomizer
            |""".stripMargin)
          .withFallback(system.settings.config.getConfig("j5ik2o.dynamo-db-journal"))
          .withValue(setting, ConfigValueFactory.fromAnyRef(factory))
        RecordingJournalClients.withClients(system) { _ =>
          val ctx = JournalPluginContext(system, JournalPluginConfig.fromConfig(cfg))
          withDao(ctx) { (driver, dao) =>
            val pid = PersistenceId(s"blackbox-plus-spi-$clientVersion-$clientType")
            def key(n: Int) = {
              val seq = SequenceNumber(n.toLong)
              ctx.partitionKeyResolver.resolve(pid, seq).asString -> ctx.sortKeyResolver.resolve(pid, seq).asString
            }
            Seq(5, 10).foreach { n =>
              val row = JournalRow(pid, SequenceNumber(n.toLong), deleted = false, Array(n.toByte), n.toLong)
              Await.result(Source.single(row).via(driver.singlePutJournalRowFlow).runWith(Sink.head), 30.seconds)
            }
            val before = Vector(5, 10).map(n => baseImage(key(n)))
            proxy.arm(None)
            val result = Try(Await.result(dao.deleteMessages(pid, SequenceNumber(10)).runWith(Sink.head), 30.seconds))
            assert(result.failed.toOption.exists(_.isInstanceOf[UnsupportedOperationException]), result)
            assert(proxy.trace.map(_.operation) == Vector("Query"))
            assert(Vector(5, 10).map(n => baseImage(key(n))) == before)
          }
        }
      }
    }
  }

  def newId(): String = UUID.randomUUID().toString.replace("-", "")

  def killActors(actors: ActorRef*): Unit = {
    actors.foreach { actorRef => system.stop(actorRef) }
  }

  def getJournalRows(actorId: String, pluginConfig: JournalPluginConfig): QueryResult = {
    val persistenceId  = Counter.pid(actorId)
    val fromSequenceNr = 0
    val toSequenceNr   = Long.MaxValue
    val deleted        = None
    val limit          = Int.MaxValue
    val queryRequest = new QueryRequest()
      .withTableName(journalTableName)
      .withIndexName(
        GetJournalRowsIndexName
      ).withKeyConditionExpression(
        "#pid = :pid and #snr between :min and :max"
      ).withFilterExpression(deleted.map { _ => s"#flg = :flg" }.orNull)
      .withExpressionAttributeNames(
        (Map(
          "#pid" -> pluginConfig.columnsDefConfig.persistenceIdColumnName,
          "#snr" -> pluginConfig.columnsDefConfig.sequenceNrColumnName
        ) ++ deleted
          .map(_ => Map("#flg" -> pluginConfig.columnsDefConfig.deletedColumnName)).getOrElse(Map.empty)).asJava
      )
      .withExpressionAttributeValues(
        (Map(
          ":pid" -> new AttributeValue().withS(persistenceId),
          ":min" -> new AttributeValue().withN(fromSequenceNr.toString),
          ":max" -> new AttributeValue().withN(toSequenceNr.toString)
        ) ++ deleted.map(b => Map(":flg" -> new AttributeValue().withBOOL(b))).getOrElse(Map.empty)).asJava
      ).withLimit(limit)
    val result = dynamoDBClient.query(queryRequest)
    result
  }
  "CounterSpec" - {
    "increment & getValue" in {
      val testProbe = TestProbe()
      val actorId   = newId()

      {
        val counterRef = system.actorOf(Counter.props(actorId))
        counterRef ! CounterProtocol.Increment // seqNr = 1, 1,
        counterRef ! CounterProtocol.Increment // seqNr = 2, 1, saveSnapshot(2)
        counterRef ! CounterProtocol.Increment // seqNr = 3, 1,
        counterRef ! CounterProtocol.Increment // seqNr = 4, 1, saveSnapshot(4)

        counterRef ! CounterProtocol.GetValue(testProbe.ref)
        val reply = testProbe.expectMsgType[GetValueReply]((10 * testTimeFactor).seconds)
        assert(reply.n == 4)

        counterRef ! CounterProtocol.SaveSnapshot(testProbe.ref)
        testProbe.expectMsgType[CounterProtocol.SaveSnapshotReply]((10 * testTimeFactor).seconds)

        counterRef ! CounterProtocol.DeleteMessage(reply.seqNr - 1, testProbe.ref)
        testProbe.expectMsgType[CounterProtocol.DeleteMessageReply]((10 * testTimeFactor).seconds)

        counterRef ! CounterProtocol.DeleteSnapshot(reply.seqNr, testProbe.ref)
        testProbe.expectMsgType[CounterProtocol.DeleteSnapshotReply]((10 * testTimeFactor).seconds)

        killActors(counterRef)
      }

      {
        val counterRef = system.actorOf(Counter.props(actorId))
        counterRef ! CounterProtocol.GetValue(testProbe.ref)
        val reply = testProbe.expectMsgType[GetValueReply]((3 * testTimeFactor).seconds)
        assert(reply.n == 1)
      }

      val pluginConfig = JournalPluginConfig.fromConfig(system.settings.config.getConfig("j5ik2o.dynamo-db-journal"))

      val result: QueryResult = getJournalRows(actorId, pluginConfig)

      assert(result.getCount > 0)

      val items = result.getItems.asScala.map(_.asScala).toVector
      items.foreach { item =>
        println(
          Seq(
            "pkey"           -> item("pkey").toString,
            "skey"           -> item("skey").toString,
            "persistence-id" -> item("persistence-id").toString,
            "sequence-nr"    -> item("sequence-nr").toString,
            "deleted"        -> item("deleted").toString
          ).map { case (k, v) => s"$k = $v" }.mkString("[\n", ", \n", "\n]")
        )
      }

      if (!softDelete) {
        assert(items.map(_("sequence-nr").getN.toInt) == Vector(3, 4))
        assert(items.forall(_("persistence-id").getS == Counter.pid(actorId)))
        val tombstone = items.head
        assert(tombstone("deleted").getBOOL)
        assert(tombstone("message").getB.remaining() == 0)
        assert(!tombstone.contains("tags"))
        assert(!tombstone.contains("write-token"))
        assert(!items.last("deleted").getBOOL)
      } else {
        assert(items.size == 4)
        items.zipWithIndex.foreach { case (item, idx) =>
          assert(item("persistence-id").getS == Counter.pid(actorId))
          assert(item("sequence-nr").getN.toInt == idx + 1)
          idx + 1 match {
            case n if 1 <= n && n <= 3 =>
              assert(item("deleted").getBOOL == true)
            case 4 =>
              assert(item("deleted").getBOOL == false)
          }
        }
      }
    }
  }
}

// ---

package softdelete {

  object CounterV1AsyncSpec extends DockerAssignedPort

  class CounterV1AsyncSpec
      extends BaseCounterSpec(
        CounterV1AsyncSpec.dynamoDBPort,
        softDelete = true,
        clientVersion = ClientVersion.V1,
        clientType = ClientType.Async
      ) {
    override lazy val controller = CounterV1AsyncSpec.controller
  }

  // ---

  object CounterV1SyncSpec extends DockerAssignedPort

  class CounterV1SyncSpec
      extends BaseCounterSpec(
        CounterV1SyncSpec.dynamoDBPort,
        softDelete = true,
        clientVersion = ClientVersion.V1,
        clientType = ClientType.Sync
      ) {
    override lazy val controller = CounterV1SyncSpec.controller
  }

  // ---

  object CounterV2AsyncSpec extends DockerAssignedPort

  class CounterV2AsyncSpec
      extends BaseCounterSpec(
        CounterV2AsyncSpec.dynamoDBPort,
        softDelete = true,
        clientVersion = ClientVersion.V2,
        clientType = ClientType.Async
      ) {
    override lazy val controller = CounterV2AsyncSpec.controller
  }

  // ---

  object CounterV2SyncSpec extends DockerAssignedPort

  class CounterV2SyncSpec
      extends BaseCounterSpec(
        CounterV2SyncSpec.dynamoDBPort,
        softDelete = true,
        clientVersion = ClientVersion.V2,
        clientType = ClientType.Sync
      ) {
    override lazy val controller = CounterV2SyncSpec.controller

    "typed EventSourcedBehavior recovers across windowed replay (soft delete)" in {
      com.github.j5ik2o.pekko.persistence.dynamodb.example.typed.eventsourced.TypedWindowedReplaySupport
        .verifyTypedWindowedReplay(dynamoDBPort, softDelete = true)
    }
  }

}

package harddelete {

  object CounterV1AsyncSpec extends DockerAssignedPort

  class CounterV1AsyncSpec
      extends BaseCounterSpec(
        CounterV1AsyncSpec.dynamoDBPort,
        softDelete = false,
        clientVersion = ClientVersion.V1,
        clientType = ClientType.Async
      ) {
    override lazy val controller = CounterV1AsyncSpec.controller
  }

  // ---

  object CounterV1SyncSpec extends DockerAssignedPort

  class CounterV1SyncSpec
      extends BaseCounterSpec(
        CounterV1SyncSpec.dynamoDBPort,
        softDelete = false,
        clientVersion = ClientVersion.V1,
        clientType = ClientType.Sync
      ) {
    override lazy val controller = CounterV1SyncSpec.controller
  }

  // ---

  object CounterV2AsyncSpec extends DockerAssignedPort

  class CounterV2AsyncSpec
      extends BaseCounterSpec(
        CounterV2AsyncSpec.dynamoDBPort,
        softDelete = false,
        clientVersion = ClientVersion.V2,
        clientType = ClientType.Async
      ) {
    override lazy val controller = CounterV2AsyncSpec.controller
  }

  // ---

  object CounterV2SyncSpec extends DockerAssignedPort

  class CounterV2SyncSpec
      extends BaseCounterSpec(
        CounterV2SyncSpec.dynamoDBPort,
        softDelete = false,
        clientVersion = ClientVersion.V2,
        clientType = ClientType.Sync
      ) {
    override lazy val controller = CounterV2SyncSpec.controller

    "typed EventSourcedBehavior recovers across windowed replay (hard delete)" in {
      com.github.j5ik2o.pekko.persistence.dynamodb.example.typed.eventsourced.TypedWindowedReplaySupport
        .verifyTypedWindowedReplay(dynamoDBPort, softDelete = false)
    }
  }

}
