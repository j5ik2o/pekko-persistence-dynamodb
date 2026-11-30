package com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced

import org.apache.pekko.actor.{ ActorRef, ActorSystem }
import org.apache.pekko.testkit.{ ImplicitSender, TestKit, TestProbe }
import com.amazonaws.services.dynamodbv2.model.{ AttributeValue, QueryRequest, QueryResult }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced.CounterProtocol.GetValueReply
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ConfigHelper, DockerAssignedPort, DynamoDBContainerHelper }
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.freespec.AnyFreeSpecLike

import java.util.UUID
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

object CounterSpec {

  val legacyJournalMode = false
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

  if (!softDelete) {
    for ((pluginBackoff, dropReply) <- Seq(false -> false, false -> true, true -> true)) {
      s"surface a committed lower Delete's missing HTTP response (plugin backoff=$pluginBackoff drop=$dropReply)" in {
        import com.github.j5ik2o.pekko.persistence.dynamodb.journal.{ JournalPluginContext, JournalRow }
        import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.WriteJournalDaoImpl
        import com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization.ByteArrayJournalSerializer
        import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
        import org.apache.pekko.serialization.SerializationExtension
        import org.apache.pekko.stream.scaladsl.{ Sink, Source }
        import scala.concurrent.Await
        import scala.util.Try

        val proxy = new LowerDeleteReplyProxy(_dynamoDBPort)
        val journalConfig = com.typesafe.config.ConfigFactory
          .parseString(s"""
          |dynamo-db-client.endpoint = "http://127.0.0.1:${proxy.port}/"
          |legacy-keys-enabled = false
          |write-backoff { enabled = $pluginBackoff, min-backoff = 10ms, max-backoff = 20ms }
          |""".stripMargin).withFallback(system.settings.config.getConfig("j5ik2o.dynamo-db-journal"))
        val cfg    = JournalPluginConfig.fromConfig(journalConfig)
        val ctx    = JournalPluginContext(system, cfg)
        val driver = ctx.journalRowWriteDriver
        val serializer = new ByteArrayJournalSerializer(
          SerializationExtension(system),
          cfg.tagSeparator,
          ctx.metricsReporter,
          ctx.traceReporter
        )
        val dao = new WriteJournalDaoImpl(ctx, driver, serializer)(ctx.pluginExecutor, system)
        val pid = PersistenceId(s"wire-$clientVersion-$clientType-$pluginBackoff-$dropReply")
        def key(n: Int) = {
          val seq = SequenceNumber(n.toLong)
          ctx.partitionKeyResolver.resolve(pid, seq).asString -> ctx.sortKeyResolver.resolve(pid, seq).asString
        }
        def image(n: Int) = {
          val (pk, sk) = key(n)
          val attributes =
            Map("pkey" -> new AttributeValue().withS(pk), "skey" -> new AttributeValue().withS(sk)).asJava
          Option(
            dynamoDBClient
              .getItem(
                new com.amazonaws.services.dynamodbv2.model.GetItemRequest(journalTableName, attributes)
                  .withConsistentRead(true)
              ).getItem
          )
        }
        def delete() = Try(Await.result(dao.deleteMessages(pid, SequenceNumber(10)).runWith(Sink.head), 60.seconds))
        try {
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
          assert(retry.isSuccess && image(6).isEmpty && image(10) == after10)
        } finally {
          dao.dispose()
          driver.dispose()
          proxy.close()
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
  }

}
