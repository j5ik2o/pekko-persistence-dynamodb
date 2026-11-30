package com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced

import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import com.amazonaws.services.dynamodbv2.{ AmazonDynamoDB, AmazonDynamoDBAsync }
import com.amazonaws.services.dynamodbv2.model.{ AttributeValue, GetItemRequest }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.context.PluginContext
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb._
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ JournalPluginContext, JournalRowWriteDriverFactory }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.{
  HardDeleteTombstone,
  JournalRowWriteDriver,
  WriteJournalDaoImpl
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.v1.V1JournalRowWriteDriver
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.v2.V2JournalRowWriteDriver
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization.ByteArrayJournalSerializer
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils._
import com.typesafe.config.{ Config, ConfigFactory, ConfigValueFactory }
import org.apache.pekko.serialization.SerializationExtension
import org.apache.pekko.stream.scaladsl.Sink
import ownership.OwnershipAgent
import software.amazon.awssdk.auth.credentials.{ AwsBasicCredentials, StaticCredentialsProvider }
import software.amazon.awssdk.http.apache.ApacheHttpClient
import software.amazon.awssdk.http.nio.netty.{ NettyNioAsyncHttpClient, SdkEventLoopGroup }
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.{ DynamoDbAsyncClient, DynamoDbClient }
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Try

// Only the transport is Local. The configured DAX binding and its real selection code stay in the path.
final class LocalV1Sync(ctx: PluginContext) extends V1DaxSyncClientFactory {
  def create: AmazonDynamoDB = new V1SyncClientFactory.Default(ctx).create
}
final class LocalV1Async(ctx: PluginContext) extends V1DaxAsyncClientFactory {
  def create: AmazonDynamoDBAsync = new V1AsyncClientFactory.Default(ctx).create
}
final class LocalV2Sync(ctx: PluginContext) extends V2DaxSyncClientFactory {
  def create: DynamoDbClient = new V2SyncClientFactory.Default(ctx).create
}
final class LocalV2Async(ctx: PluginContext) extends V2DaxAsyncClientFactory {
  def create: DynamoDbAsyncClient = new V2AsyncClientFactory.Default(ctx).create
}

/** These resources belong to the application that handed its SDK client to the driver constructor. */
private object UserOwnedTransport {
  private def credentials = {
    val part = "x"
    StaticCredentialsProvider.create(AwsBasicCredentials.create(part, part + part))
  }

  def sync(ctx: JournalPluginContext): DynamoDbClient = {
    val http = ApacheHttpClient.builder().build()
    DynamoDbClient
      .builder().httpClient(http).credentialsProvider(credentials).region(Region.AP_NORTHEAST_1)
      .endpointOverride(URI.create(ctx.pluginConfig.clientConfig.endpoint.get)).build()
  }

  def async(ctx: JournalPluginContext): DynamoDbAsyncClient = {
    val group = SdkEventLoopGroup.builder().numberOfThreads(1).build()
    val http  = NettyNioAsyncHttpClient.builder().eventLoopGroup(group).build()
    DynamoDbAsyncClient
      .builder().httpClient(http).credentialsProvider(credentials).region(Region.AP_NORTHEAST_1)
      .endpointOverride(URI.create(ctx.pluginConfig.clientConfig.endpoint.get)).build()
  }
}

/** A user's public driver factory supplies an SDK object of its own choice to the public constructor. */
final class SuppliedDriver(ctx: JournalPluginContext) extends JournalRowWriteDriverFactory {
  override def create: JournalRowWriteDriver = {
    val config = ctx.pluginConfig.clientConfig
    (config.clientVersion, config.clientType) match {
      case (ClientVersion.V1, ClientType.Sync) =>
        new V1JournalRowWriteDriver(ctx, None, Some(new V1SyncClientFactory.Default(ctx).create))
      case (ClientVersion.V1, ClientType.Async) =>
        new V1JournalRowWriteDriver(ctx, Some(new V1AsyncClientFactory.Default(ctx).create), None)
      case (ClientVersion.V2, ClientType.Sync) =>
        new V2JournalRowWriteDriver(ctx, None, Some(UserOwnedTransport.sync(ctx)))
      case (ClientVersion.V2, ClientType.Async) =>
        new V2JournalRowWriteDriver(ctx, Some(UserOwnedTransport.async(ctx)), None)
      case pair => throw new IllegalArgumentException(pair.toString)
    }
  }
}

object LowerOwnershipSpec extends DockerAssignedPort
class LowerOwnershipSpec
    extends BaseCounterSpec(LowerOwnershipSpec.dynamoDBPort, softDelete = false, ClientVersion.V2, ClientType.Async) {
  override lazy val controller = LowerOwnershipSpec.controller
  private val deadline         = 30.seconds
  private type Key = (String, String)
  private def keyMap(key: Key) =
    Map("pkey" -> new AttributeValue().withS(key._1), "skey" -> new AttributeValue().withS(key._2)).asJava
  private def seed(pid: String, n: Int, key: Key): Unit = {
    val row = new java.util.HashMap(keyMap(key))
    row.put("persistence-id", new AttributeValue().withS(pid))
    row.put("sequence-nr", new AttributeValue().withN(n.toString))
    row.put("ordering", new AttributeValue().withN(n.toString))
    row.put("deleted", new AttributeValue().withBOOL(false))
    row.put("message", new AttributeValue().withB(ByteBuffer.wrap(Array(n.toByte))))
    row.put("extra", new AttributeValue().withS("full-image"))
    dynamoDBClient.putItem(journalTableName, row)
  }
  private def image(key: Key) =
    Option(dynamoDBClient.getItem(new GetItemRequest(journalTableName, keyMap(key)).withConsistentRead(true)).getItem)
  private def config(version: String, mode: String, port: Int): Config =
    ConfigFactory
      .parseString(s"""
      |dynamo-db-client.endpoint = "http://127.0.0.1:$port/"
      |dynamo-db-client.client-version = "$version"
      |dynamo-db-client.client-type = "$mode"
      |legacy-keys-enabled = false
      |""".stripMargin).withFallback(system.settings.config.getConfig("j5ik2o.dynamo-db-journal"))
  private def context(config: Config) = JournalPluginContext(system, JournalPluginConfig.fromConfig(config))
  private def daoDelete(ctx: JournalPluginContext, id: String): Long = {
    val serializer = new ByteArrayJournalSerializer(
      SerializationExtension(system),
      ctx.pluginConfig.tagSeparator,
      ctx.metricsReporter,
      ctx.traceReporter
    )
    val dao = new WriteJournalDaoImpl(ctx, ctx.journalRowWriteDriver, serializer)(ctx.pluginExecutor, system)
    try Await.result(dao.deleteMessages(PersistenceId(id), SequenceNumber(10)).runWith(Sink.head), deadline)
    finally dao.dispose()
  }
  private def resolved(ctx: JournalPluginContext, id: String, n: Int): Key = {
    val pid    = PersistenceId(id)
    val number = SequenceNumber(n)
    ctx.partitionKeyResolver.resolve(pid, number).asString -> ctx.sortKeyResolver.resolve(pid, number).asString
  }

  private def resources = OwnershipAgent.snapshot().asScala.toVector
  // Release fixtures only after taking the observation, including intentionally leaked baseline resources.
  private def cleanObservation(): Unit = {
    OwnershipAgent.failPrivateBuild = false
    resources.reverse.foreach { r =>
      if (r.closes == 0 && (r.kind == "sdk" || r.kind == "http")) r.instance match {
        case c: AutoCloseable  => c.close()
        case c: AmazonDynamoDB => c.shutdown()
        case _                 => ()
      }
      if (r.kind == "group") {
        val group = r.instance.asInstanceOf[SdkEventLoopGroup].eventLoopGroup()
        if (!group.isShuttingDown) group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly()
      }
    }
    OwnershipAgent.reset()
  }
  private def checkAgent(): Unit = {
    assert(OwnershipAgent.installed)
    OwnershipAgent.reset()
  }

  private def keyValue(key: Key): RowKey =
    RowKey(
      TableName(journalTableName),
      AttributeMap.of(AttributeName("pkey") -> DdbValue.Str(key._1), AttributeName("skey") -> DdbValue.Str(key._2))
    )

  private def lowerKeys(ctx: JournalPluginContext, proxy: LowerDeleteReplyProxy, keys: Vector[Key]) = {
    val id = "key-order"
    keys.foreach(seed(id, 5, _))
    val batch = keys.map(keyValue)
    proxy.arm(None)
    OwnershipAgent.keyWork.set(0)
    val capability = ctx.journalRowWriteDriver.asInstanceOf[HardDeleteTombstone]
    val source     = capability.deleteLowerRow(PersistenceId(id), SequenceNumber(5), batch)
    val assembled  = OwnershipAgent.keyWork.get()
    val count      = Await.result(source.runWith(Sink.head), deadline)
    val work       = OwnershipAgent.keyWork.get()
    val sent       = proxy.trace.filter(_.operation == "DeleteItem").flatMap(_.key)
    assert(count == keys.size && sent.size == keys.size && sent.toSet == keys.toSet, sent)
    (sent, assembled, work)
  }

  for (ordering <- Seq(true, false)) {
    val title =
      if (ordering) "structural order under reversed GSI input" else "bounded key work for distinct indexed copies"
    s"ownership probe $title" in {
      val proxy = new LowerDeleteReplyProxy(dynamoDBPort)
      checkAgent()
      try {
        val ctx = context(config("v2", "sync", proxy.port))
        try {
          if (ordering) {
            val keys   = Vector(("a)&skey=Str(b", "c"), ("a", "b)&skey=Str(c"))
            val first  = lowerKeys(ctx, proxy, keys)._1
            val second = lowerKeys(ctx, proxy, keys.reverse)._1
            assert(first == second, s"original=$first reversed=$second")
          } else {
            def measure(n: Int) = lowerKeys(ctx, proxy, Vector.tabulate(n)(i => f"copy-$i%04d" -> "5"))
            val (_, setupA, a)  = measure(48)
            val (_, setupB, b)  = measure(96)
            info(s"48 keys: assembly=$setupA total=$a; 96 keys: assembly=$setupB total=$b")
            // The separate set control verifies the observer even if a later algorithm needs no projections here.
            assert(b <= 3 * a + 32, s"key work grew from $a to $b")
          }
        } finally ctx.journalRowWriteDriver.dispose()
      } finally { cleanObservation(); proxy.close() }
    }
  }

  "ownership probe counts canonical set lookups on the same distinct keys" in {
    checkAgent()
    def measure(n: Int): Long = {
      val input = Vector.tabulate(n)(i => keyValue(f"copy-$i%04d" -> "5"))
      OwnershipAgent.keyWork.set(0)
      val observed = input.iterator.map(k => k.table -> k.values.sorted).toSet
      assert(input.forall(k => observed.contains(k.table -> k.values.sorted)))
      OwnershipAgent.keyWork.get()
    }
    val small = measure(48)
    val large = measure(96)
    info(s"set control work: 48 keys=$small, 96 keys=$large")
    assert(small >= 96 && large >= 192 && large <= 3 * small + 32)
  }

  val localFactories = Map(
    ("v1", "sync")  -> classOf[LocalV1Sync],
    ("v1", "async") -> classOf[LocalV1Async],
    ("v2", "sync")  -> classOf[LocalV2Sync],
    ("v2", "async") -> classOf[LocalV2Async]
  )
  for {
    version <- Seq("v1", "v2")
    mode <- Seq("sync", "async")
    dax <- Seq(true, false)
  } {
    s"ownership probe before mutation on $version/$mode dax=$dax supplied=${!dax}" in {
      val proxy = new LowerDeleteReplyProxy(dynamoDBPort)
      checkAgent()
      try {
        val base = config(if (dax) version + "-dax" else version, mode, proxy.port)
        val (setting, factory) =
          if (dax) (s"$version-dax-$mode-client-factory-class-name", localFactories(version -> mode))
          else (s"$version-journal-row-write-driver-factory-class-name", classOf[SuppliedDriver])
        val ctx = context(base.withValue(setting, ConfigValueFactory.fromAnyRef(factory.getName)))
        try {
          val id   = s"ownership-$version-$mode-$dax"
          val keys = Vector(5, 10).map(n => resolved(ctx, id, n))
          keys.zip(Vector(5, 10)).foreach { case (key, n) => seed(id, n, key) }
          val before = keys.map(image)
          assert(before.forall(_.isDefined))
          proxy.arm(None)
          val result       = Try(daoDelete(ctx, id))
          val after        = keys.map(image)
          val sends        = proxy.trace.map(_.operation)
          val sdks         = resources.filter(_.kind == "sdk")
          val privateBuilt = sdks.count(!_.ordinary)
          info(s"result=$result writes=$sends privateSDKs=$privateBuilt unchanged=${before == after}")
          assert(sdks.count(_.ordinary) == 1)
          assert(
            result.isFailure && before == after && privateBuilt == 0 &&
            sends.nonEmpty && sends.forall(op => op == "Query" || op == "GetItem")
          )
        } finally {
          ctx.journalRowWriteDriver.dispose()
          if (!dax && version == "v2") {
            val user = resources.filter(_.ordinary)
            assert(user.count(r => r.kind == "sdk" && r.closes == 1) == 1)
            assert(user.count(r => r.kind == "http" && r.closes == 0) == 1)
            val groups = user.filter(_.kind == "group")
            if (mode == "async")
              assert(
                groups.size == 1 &&
                !groups.head.instance.asInstanceOf[SdkEventLoopGroup].eventLoopGroup().isShuttingDown
              )
          }
        }
      } finally { cleanObservation(); proxy.close() }
    }
  }

  for {
    version <- Seq("v1", "v2")
    mode <- Seq("sync", "async")
  } {
    s"ownership probe disposes unused dedicated resources on $version/$mode" in {
      val proxy = new LowerDeleteReplyProxy(dynamoDBPort)
      checkAgent()
      try {
        val cfg = config(version, mode, proxy.port).withValue(
          "dynamo-db-client.v2.async.threads-of-event-loop-group",
          ConfigValueFactory.fromAnyRef(Int.box(1))
        )
        proxy.arm(None)
        context(cfg).journalRowWriteDriver.dispose()
        val ordinary = resources.filter(_.ordinary)
        val owned    = resources.filterNot(_.ordinary)
        val sdks     = owned.filter(_.kind == "sdk")
        val http     = owned.filter(_.kind == "http")
        val groups   = owned.filter(_.kind == "group").map(_.instance.asInstanceOf[SdkEventLoopGroup].eventLoopGroup())
        val executors = sdks.collect {
          case r if r.instance.isInstanceOf[com.amazonaws.services.dynamodbv2.AmazonDynamoDBAsyncClient] =>
            r.instance.asInstanceOf[com.amazonaws.services.dynamodbv2.AmazonDynamoDBAsyncClient].getExecutorService
        }
        info(
          s"unused resources=$version/$mode private SDKs=${sdks.size}, HTTP=${http.size}, " +
          s"groups stopping=${groups.map(_.isShuttingDown)}, executors stopped=${executors.map(_.isShutdown)}"
        )
        assert(proxy.trace.isEmpty)
        assert(ordinary.count(r => r.kind == "sdk" && r.closes == 1) == 1)
        assert(sdks.forall(_.closes == 1) && http.forall(_.closes == 1))
        assert(groups.forall(_.isShuttingDown) && executors.forall(_.isShutdown))
        assert(ordinary.filter(_.kind == "http").forall(_.closes == 0))
      } finally { cleanObservation(); proxy.close() }
    }
  }

  for {
    mode <- Seq("sync", "async")
    inject <- Seq(false, true)
  } {
    s"ownership probe v2/$mode explicit event loop and SDK build failure=$inject" in {
      val proxy = new LowerDeleteReplyProxy(dynamoDBPort)
      checkAgent()
      val id = s"resource-$mode-$inject"
      val cfg = config("v2", mode, proxy.port)
        .withValue("dynamo-db-client.v2.async.threads-of-event-loop-group", ConfigValueFactory.fromAnyRef(Int.box(1)))
      try {
        OwnershipAgent.failPrivateBuild = inject
        val result = Try {
          val ctx = context(cfg)
          try {
            Vector(5, 10).foreach(n => seed(id, n, resolved(ctx, id, n)))
            daoDelete(ctx, id)
          } finally ctx.journalRowWriteDriver.dispose()
        }
        val owned     = resources.filterNot(_.ordinary)
        val borrowed  = resources.filter(_.ordinary)
        val sdks      = owned.filter(_.kind == "sdk")
        val http      = owned.filter(_.kind == "http")
        val groups    = owned.filter(_.kind == "group").map(_.instance.asInstanceOf[SdkEventLoopGroup].eventLoopGroup())
        val ownership = resources.map(r => (r.kind, r.ordinary, r.closes))
        info(
          s"result=$result resources(kind,ordinary,closes)=$ownership privateGroupsStopping=${groups.map(_.isShuttingDown)}"
        )
        assert(borrowed.count(_.kind == "sdk") == 1)
        if (inject) {
          val causes =
            result.failed.toOption.toList.flatMap(t => Iterator.iterate(t)(_.getCause).takeWhile(_ != null).toList)
          assert(causes.exists(_.getMessage == "injected dedicated SDK build failure"))
          assert(sdks.isEmpty)
        } else {
          assert(result.toOption.contains(1L))
          assert(sdks.size == 1 && http.size == 1)
          if (mode == "async") assert(groups.nonEmpty)
        }
        assert(http.forall(_.closes == 1) && sdks.forall(_.closes == 1) && groups.forall(_.isShuttingDown))
        assert(borrowed.filter(_.kind == "sdk").forall(_.closes == 1))
        assert(borrowed.filter(_.kind == "http").forall(_.closes == 0))
        assert(
          borrowed
            .filter(_.kind == "group").forall(r =>
              !r.instance.asInstanceOf[SdkEventLoopGroup].eventLoopGroup().isShuttingDown
            )
        )
      } finally { cleanObservation(); proxy.close() }
    }
  }
}
