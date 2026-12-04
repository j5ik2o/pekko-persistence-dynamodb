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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal

import org.apache.pekko.actor.{ ActorRef, ActorSystem, Props, Status }
import org.apache.pekko.Done
import org.apache.pekko.persistence._
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import org.apache.pekko.testkit.TestProbe
import com.amazonaws.client.builder.AwsClientBuilder.EndpointConfiguration
import com.amazonaws.services.dynamodbv2.{ model => sdk, AmazonDynamoDB, AmazonDynamoDBClientBuilder }
import com.amazonaws.services.dynamodbv2.model.{
  AttributeValue,
  DeleteItemRequest,
  GetItemRequest,
  PutItemRequest,
  ScanRequest
}
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.context.PluginContext
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.{ JournalRowWriteDriver, PersistenceIdWithSeqNr }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.JournalRowStoreException
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{
  ConfigHelper,
  DockerAssignedPort,
  DynamoDBContainerHelper,
  V1ClientBuilderUtils,
  V1DaxSyncClientFactory,
  V1SyncClientFactory
}
import com.typesafe.config.{ Config, ConfigFactory }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.atomic.AtomicInteger
import scala.collection.immutable
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

object PersistenceIdKeySpec extends DockerAssignedPort {

  final class LocalJournalClient(ctx: PluginContext) extends V1DaxSyncClientFactory with V1SyncClientFactory {
    override def create: AmazonDynamoDB = {
      val configured = V1ClientBuilderUtils.setupSync(ctx)
      AmazonDynamoDBClientBuilder
        .standard()
        .withEndpointConfiguration(
          new EndpointConfiguration(s"http://localhost:$dynamoDBPort/", dynamoDBRegion.getName)
        )
        .withClientConfiguration(configured.getClientConfiguration)
        .withCredentials(configured.getCredentials)
        .withRequestHandlers(configured.getRequestHandlers.asScala.toSeq: _*)
        .build()
    }
  }

  final case class PersistAll(payloads: immutable.Seq[String])
  final case class DeleteTo(sequenceNr: Long)
  final case class Snap(payload: String)
  final case class DeleteSnapshotAt(sequenceNr: Long)
  final case class DeleteSnapshotsTo(sequenceNr: Long)

  final case class Persisted(lastSequenceNr: Long)
  final case class Recovered(events: Vector[(Long, String)], snapshot: Option[(Long, Any)], lastSequenceNr: Long)
  final case class Failed(cause: Throwable)
  final case class Completed()

  class Recorder(val persistenceId: String, probe: ActorRef) extends PersistentActor {
    private var events: Vector[(Long, String)] = Vector.empty
    private var snapshot: Option[(Long, Any)]  = None

    override def receiveRecover: Receive = {
      case SnapshotOffer(metadata, state) => snapshot = Some(metadata.sequenceNr -> state)
      case event: String                  => events :+= (lastSequenceNr -> event)
      case RecoveryCompleted              => probe ! Recovered(events, snapshot, lastSequenceNr)
    }

    override def receiveCommand: Receive = {
      case PersistAll(payloads) =>
        var remaining = payloads.size
        persistAll(payloads) { _ =>
          remaining -= 1
          if (remaining == 0) probe ! Persisted(lastSequenceNr)
        }
      case DeleteTo(sequenceNr)          => deleteMessages(sequenceNr)
      case DeleteMessagesSuccess(_)      => probe ! Completed()
      case DeleteMessagesFailure(ex, _)  => probe ! Failed(ex)
      case Snap(payload)                 => saveSnapshot(payload)
      case SaveSnapshotSuccess(_)        => probe ! Completed()
      case SaveSnapshotFailure(_, ex)    => probe ! Failed(ex)
      case DeleteSnapshotAt(sequenceNr)  => deleteSnapshot(sequenceNr)
      case DeleteSnapshotSuccess(_)      => probe ! Completed()
      case DeleteSnapshotFailure(_, ex)  => probe ! Failed(ex)
      case DeleteSnapshotsTo(sequenceNr) => deleteSnapshots(SnapshotSelectionCriteria(maxSequenceNr = sequenceNr))
      case DeleteSnapshotsSuccess(_)     => probe ! Completed()
      case DeleteSnapshotsFailure(_, ex) => probe ! Failed(ex)
    }

    override protected def onPersistFailure(cause: Throwable, event: Any, seqNr: Long): Unit = {
      probe ! Failed(cause)
      super.onPersistFailure(cause, event, seqNr)
    }

    override protected def onPersistRejected(cause: Throwable, event: Any, seqNr: Long): Unit = {
      probe ! Failed(cause)
      super.onPersistRejected(cause, event, seqNr)
    }
  }

  /** A journal or snapshot row as the table stores it. */
  final case class StoredRow(pkey: String, skey: String, sequenceNr: Long, deleted: Option[Boolean])

  type Hook = PartialFunction[com.amazonaws.AmazonWebServiceRequest, Unit]
  @volatile private var beforeSend: Hook   = PartialFunction.empty
  @volatile private var afterSuccess: Hook = PartialFunction.empty

  @volatile private var indexedPage: sdk.QueryResult => Unit = (_: sdk.QueryResult) => ()

  final class HardDeleteHandler extends com.amazonaws.handlers.RequestHandler2 {
    override def beforeRequest(r: com.amazonaws.Request[_]): Unit =
      beforeSend.applyOrElse(r.getOriginalRequest, (_: com.amazonaws.AmazonWebServiceRequest) => ())

    override def afterResponse(r: com.amazonaws.Request[_], response: com.amazonaws.Response[_]): Unit = {
      r.getOriginalRequest match {
        case q: sdk.QueryRequest if q.getIndexName != null =>
          indexedPage(response.getAwsResponse.asInstanceOf[sdk.QueryResult])
        case _ => ()
      }
      afterSuccess.applyOrElse(r.getOriginalRequest, (_: com.amazonaws.AmazonWebServiceRequest) => ())
    }
  }

  def observe[A](before: Hook, after: Hook = PartialFunction.empty, page: sdk.QueryResult => Unit = _ => ())(
      body: => A
  ): A = {
    indexedPage = page
    beforeSend = before
    afterSuccess = after
    try body
    finally {
      beforeSend = PartialFunction.empty
      afterSuccess = PartialFunction.empty
      indexedPage = _ => ()
    }
  }

  /** How a test system is configured. `beforeFix` uses the key resolvers of 1.3.0 (`BeforeKeyFix`), so it writes the
    * rows that a deployment of 1.3.0 already has in its tables. `legacyKeys = false` sets
    * `legacy-keys-enabled = false`.
    */
  final case class Mode(
      headEnabled: Boolean = false,
      softDelete: Boolean = true,
      separator: Option[String] = None,
      beforeFix: Boolean = false,
      defaults: Boolean = false,
      explicit130Names: Boolean = false,
      legacyKeys: Boolean = true,
      dax: Boolean = false,
      backoff: Boolean = false,
      observeRequests: Boolean = false,
      async: Boolean = false,
      queued: Boolean = true
  )
}

/** Issue #1014 with the AWS SDK v1 client, which cannot use the JournalHead. The snapshot store, the JournalHead, and
  * the request counts are covered by the journal-v2 suite. The default key resolvers split a persistence id at the
  * first separator as plain text, so ids that shared a key in 1.3.0 get keys of their own. The journal rows that 1.3.0
  * wrote under the old keys keep working next to the rows written after the change: replay, the highest sequence
  * number, soft and hard deletes, and in-place updates.
  */
final class PersistenceIdKeySpec extends AnyWordSpec with Matchers with DynamoDBContainerHelper {
  import PersistenceIdKeySpec._

  override lazy val dynamoDBPort: Int      = PersistenceIdKeySpec.dynamoDBPort
  override lazy val controller             = PersistenceIdKeySpec.controller
  override val legacyJournalTable: Boolean = false

  protected def clientVersion: String = ClientVersion.V1.toString

  private val timeout   = 60.seconds
  private val idCounter = new AtomicInteger(0)

  private def uniquePrefix(name: String): String = s"$name${idCounter.incrementAndGet()}"

  private var systems: Map[Mode, ActorSystem]           = Map.empty
  private var contexts: Map[Mode, JournalPluginContext] = Map.empty

  private def config(mode: Mode): Config = {
    val separator = mode.separator.fold("")(s => s"""
         |j5ik2o.dynamo-db-journal.persistence-id-separator = "$s"
         |""".stripMargin)
    val resolvers =
      if (mode.beforeFix)
        s"""
           |j5ik2o.dynamo-db-journal.partition-key-resolver-class-name = "${classOf[
            BeforeKeyFix.JournalPartitionKeyResolver
          ].getName}"
           |j5ik2o.dynamo-db-journal.sort-key-resolver-class-name = "${classOf[
            BeforeKeyFix.JournalSortKeyResolver
          ].getName}"
           |""".stripMargin
      else if (mode.defaults) "" // the resolvers of reference.conf
      else if (mode.explicit130Names)
        // the class names that the configuration examples of 1.3.0 named
        Seq(
          "j5ik2o.dynamo-db-journal.partition-key-resolver-class-name" -> classOf[
            PartitionKeyResolver.PersistenceIdBased
          ],
          "j5ik2o.dynamo-db-journal.sort-key-resolver-class-name" -> classOf[SortKeyResolver.PersistenceIdWithSeqNr]
        ).map { case (key, cls) => s"""\n$key = "${cls.getName}"""" }.mkString
      else
        // the resolvers of the new key format, which the configuration selects while the default keeps the 1.3.0 keys
        Seq(
          "j5ik2o.dynamo-db-journal.partition-key-resolver-class-name" -> classOf[
            PartitionKeyResolver.PlainTextPersistenceIdBased
          ],
          "j5ik2o.dynamo-db-journal.sort-key-resolver-class-name" -> classOf[
            SortKeyResolver.PlainTextPersistenceIdWithSeqNr
          ]
        ).map { case (key, cls) => s"""\n$key = "${cls.getName}"""" }.mkString
    val legacyKeys =
      if (mode.legacyKeys) ""
      else """
             |j5ik2o.dynamo-db-journal.legacy-keys-enabled = false
             |""".stripMargin
    val daxConfig = if (mode.dax) s"""
      |j5ik2o.dynamo-db-journal.dynamo-db-client.client-version = v1-dax
      |j5ik2o.dynamo-db-journal.v1-dax-sync-client-factory-class-name = "${classOf[LocalJournalClient].getName}"
      |j5ik2o.dynamo-db-journal.v1-sync-client-factory-class-name = "${classOf[LocalJournalClient].getName}"
      |""".stripMargin else ""
    ConfigFactory
      .parseString(
        daxConfig + s"""
        |j5ik2o.dynamo-db-journal.write-backoff {
        |  enabled = ${mode.backoff}
        |  min-backoff = 10ms
        |  max-backoff = 20ms
        |}
        |""".stripMargin +
        (if (mode.observeRequests)
           s"""j5ik2o.dynamo-db-journal.dynamo-db-client.v1.request-handler-class-names = ["${classOf[
               HardDeleteHandler
             ].getName}"]
j5ik2o.dynamo-db-journal.dynamo-db-client.v1.client-configuration.max-error-retry = 0
"""
         else "") +
        s"\nj5ik2o.dynamo-db-journal.queue-enable = ${mode.queued}\n" + separator + resolvers + legacyKeys + "\npekko.persistence.snapshot-store.plugin = \"pekko.persistence.no-snapshot-store\""
      )
      .withFallback(
        ConfigHelper.config(
          Some("journal-reference"),
          legacyConfigFormat = false,
          legacyJournalMode = false,
          dynamoDBHost = "localhost",
          dynamoDBPort = dynamoDBPort,
          clientVersion = clientVersion,
          clientType = (if (mode.async) ClientType.Async else ClientType.Sync).toString,
          softDelete = mode.softDelete,
          headEnabled = mode.headEnabled
        )
      )
  }

  private def system(mode: Mode): ActorSystem = synchronized {
    systems.getOrElse(
      mode, {
        val name = Seq(
          "keys",
          if (mode.headEnabled) "head" else "nohead",
          if (mode.softDelete) "soft" else "hard",
          mode.separator.fold("dash")(s => s"sep${s.map(_.toInt).mkString("x")}"),
          if (mode.beforeFix) "before"
          else if (mode.defaults) "defaults"
          else if (mode.explicit130Names) "explicit"
          else "after",
          if (mode.legacyKeys) "legacy" else "nolegacy"
        ).mkString("-")
        val created = ActorSystem(name, config(mode))
        systems += mode -> created
        created
      }
    )
  }

  override def afterStartContainers(): Unit = {
    super.afterStartContainers()
    createTable()
  }

  override def beforeStopContainers(): Unit = {
    contexts.values.foreach(_.journalRowWriteDriver.dispose())
    contexts = Map.empty
    systems.values.foreach(s => Await.result(s.terminate(), timeout))
    systems = Map.empty
    deleteTable()
    super.beforeStopContainers()
  }

  // --- keys --------------------------------------------------------------------------------------------------------

  private def context(mode: Mode): JournalPluginContext = synchronized {
    contexts.getOrElse(
      mode, {
        val sys = system(mode)
        val journal = JournalPluginContext(
          sys,
          JournalPluginConfig.fromConfig(sys.settings.config.getConfig("j5ik2o.dynamo-db-journal"))
        )
        contexts += mode -> journal
        journal
      }
    )
  }

  private def journalKey(mode: Mode, persistenceId: String, sequenceNr: Long): (String, String) = {
    val ctx = context(mode)
    val pid = PersistenceId(persistenceId)
    val seq = SequenceNumber(sequenceNr)
    (ctx.partitionKeyResolver.resolve(pid, seq).asString, ctx.sortKeyResolver.resolve(pid, seq).asString)
  }

  /** Two different ids `<prefix><n>` that get the same key at sequence number 1 under `key`. */
  private def collidingPair(prefix: String, key: String => (String, String)): (String, String) = {
    val seen = scala.collection.mutable.Map.empty[(String, String), String]
    Iterator
      .from(0)
      .map { n =>
        val pid = s"$prefix$n"
        val k   = key(pid)
        val hit = seen.get(k).map(_ -> pid)
        seen.getOrElseUpdate(k, pid)
        hit
      }
      .collectFirst { case Some(pair) => pair }
      .get
  }

  /** The first id `candidate(n)` whose key under `old` is `target`. */
  private def idWithOldKey(
      target: (String, String),
      candidate: Int => String,
      old: String => (String, String)
  ): String =
    Iterator.from(0).take(1000000).map(candidate).find(id => old(id) == target).get

  // --- the actor ---------------------------------------------------------------------------------------------------

  private def withActor[T](mode: Mode, persistenceId: String)(action: (ActorRef, TestProbe, Recovered) => T): T = {
    val sys   = system(mode)
    val probe = TestProbe()(sys)
    val actor = sys.actorOf(
      Props(new Recorder(persistenceId, probe.ref)),
      s"recorder-${persistenceId.hashCode.abs}-${System.nanoTime()}"
    )
    val recovered = probe.expectMsgType[Recovered](timeout)
    try action(actor, probe, recovered)
    finally sys.stop(actor)
  }

  private def recover(mode: Mode, persistenceId: String): Recovered =
    withActor(mode, persistenceId)((_, _, recovered) => recovered)

  private def persist(mode: Mode, persistenceId: String, payloads: String*): Either[Throwable, Long] =
    withActor(mode, persistenceId) { (actor, probe, _) =>
      actor ! PersistAll(payloads.toVector)
      probe.expectMsgAnyClassOf(timeout, classOf[Persisted], classOf[Failed]) match {
        case Persisted(last) => Right(last)
        case Failed(cause)   => Left(cause)
      }
    }

  private def persistOk(mode: Mode, persistenceId: String, payloads: String*): Long =
    persist(mode, persistenceId, payloads: _*) match {
      case Right(last) => last
      case Left(cause) => fail(s"persist of $persistenceId failed: $cause", cause)
    }

  private def tryCommand(mode: Mode, persistenceId: String, message: Any): Either[Throwable, Unit] =
    withActor(mode, persistenceId) { (actor, probe, _) =>
      actor ! message
      probe.expectMsgAnyClassOf(timeout, classOf[Completed], classOf[Failed]) match {
        case Failed(cause) => Left(cause)
        case _             => Right(())
      }
    }

  private def command(mode: Mode, persistenceId: String, message: Any): Unit =
    tryCommand(mode, persistenceId, message).left.foreach(cause =>
      fail(s"$message for $persistenceId failed: $cause", cause)
    )

  private def tryUpdateEvent(
      mode: Mode,
      persistenceId: String,
      sequenceNr: Long,
      payload: String
  ): Either[Throwable, Unit] = {
    val sys   = system(mode)
    val probe = TestProbe()(sys)
    recover(mode, persistenceId) // starts the journal plugin actor
    val journal = Await.result(sys.actorSelection("/system/j5ik2o.dynamo-db-journal").resolveOne(timeout), timeout)
    journal.tell(DynamoDBJournal.InPlaceUpdateEvent(persistenceId, sequenceNr, payload), probe.ref)
    probe.expectMsgAnyClassOf(timeout, classOf[Done], classOf[Status.Failure]) match {
      case Status.Failure(cause) => Left(cause)
      case _                     => Right(())
    }
  }

  private def updateEvent(mode: Mode, persistenceId: String, sequenceNr: Long, payload: String): Unit =
    tryUpdateEvent(mode, persistenceId, sequenceNr, payload).left.foreach(cause =>
      fail(s"the update of $persistenceId@$sequenceNr failed: $cause", cause)
    )

  private def events(recovered: Recovered): Vector[(Long, String)] = recovered.events

  // --- the tables --------------------------------------------------------------------------------------------------

  private def storedRows(table: String, persistenceId: String): Vector[StoredRow] =
    dynamoDBClient
      .scan(
        new ScanRequest()
          .withTableName(table)
          .withConsistentRead(true)
          .withFilterExpression("#pid = :pid")
          .withExpressionAttributeNames(Map("#pid" -> "persistence-id").asJava)
          .withExpressionAttributeValues(Map(":pid" -> new AttributeValue().withS(persistenceId)).asJava)
      )
      .getItems
      .asScala
      .toVector
      .map(_.asScala)
      .map(item =>
        StoredRow(
          item("pkey").getS,
          item("skey").getS,
          item("sequence-nr").getN.toLong,
          item.get("deleted").map(_.getBOOL.booleanValue())
        )
      )
      .sortBy(row => (row.sequenceNr, row.skey))

  /** Moves the row under `from` to `to`, as a release before 1.3.0 did when it overwrote the row of another id that
    * shared the key.
    */
  private def moveRow(table: String, from: (String, String), to: (String, String)): Unit = {
    def key(k: (String, String)) =
      Map("pkey" -> new AttributeValue().withS(k._1), "skey" -> new AttributeValue().withS(k._2)).asJava
    val item = dynamoDBClient.getItem(new GetItemRequest().withTableName(table).withKey(key(from))).getItem
    item should not be null
    val moved = new java.util.HashMap[String, AttributeValue](item)
    moved.putAll(key(to))
    dynamoDBClient.putItem(new PutItemRequest().withTableName(table).withItem(moved))
    dynamoDBClient.deleteItem(new DeleteItemRequest().withTableName(table).withKey(key(from)))
    ()
  }

  private type PhysicalKey = (String, String)
  private def keyMap(k: PhysicalKey) =
    Map("pkey" -> new AttributeValue().withS(k._1), "skey" -> new AttributeValue().withS(k._2)).asJava

  private def awaitIndexedKeys(mode: Mode, id: String, expected: Set[PhysicalKey]): Unit = {
    val table = new com.amazonaws.services.dynamodbv2.document.DynamoDB(dynamoDBClient).getTable(journalTableName)
    val index = table.getIndex(context(mode).pluginConfig.getJournalRowsIndexName)
    val query = new com.amazonaws.services.dynamodbv2.document.spec.QuerySpec()
      .withHashKey("persistence-id", id).withProjectionExpression("pkey, skey")
    TestProbe()(system(mode)).awaitAssert(
      {
        val keys =
          index.query(query).iterator().asScala.map(item => item.getString("pkey") -> item.getString("skey")).toSet
        keys shouldBe expected
      },
      timeout,
      100.millis
    )
  }

  private def readJournalItem(k: PhysicalKey) =
    Option(
      dynamoDBClient
        .getItem(
          new GetItemRequest()
            .withTableName(journalTableName)
            .withKey(keyMap(k)).withConsistentRead(true)
        ).getItem
    )

  private def physicalKey(k: java.util.Map[String, AttributeValue]): PhysicalKey =
    k.get("pkey").getS -> k.get("skey").getS

  private def rootCause(error: Throwable): Throwable =
    Option(error.getCause).fold(error)(rootCause)

  private def mutation(request: com.amazonaws.AmazonWebServiceRequest): Boolean = request match {
    case _: sdk.TransactWriteItemsRequest | _: sdk.UpdateItemRequest | _: PutItemRequest | _: DeleteItemRequest |
        _: sdk.BatchWriteItemRequest =>
      true
    case _ => false
  }

  private def transactKeys(tx: sdk.TransactWriteItemsRequest): Map[PhysicalKey, String] = {
    val ops = tx.getTransactItems.asScala.toVector.map { item =>
      val (table, attributes, kind) =
        if (item.getConditionCheck != null)
          (item.getConditionCheck.getTableName, item.getConditionCheck.getKey, "check")
        else if (item.getUpdate != null) (item.getUpdate.getTableName, item.getUpdate.getKey, "update")
        else if (item.getPut != null) (item.getPut.getTableName, item.getPut.getItem, "put")
        else (item.getDelete.getTableName, item.getDelete.getKey, "delete")
      table shouldBe journalTableName
      physicalKey(attributes) -> kind
    }
    ops.size shouldBe 2
    ops.toMap.size shouldBe 2
    ops.toMap
  }

  private def confirm(mode: Mode, id: String, table: String, keys: Seq[PhysicalKey]): Unit = {
    import com.github.j5ik2o.pekko.persistence.dynamodb.ddb._
    val candidates = keys.map { case (p, s) =>
      RowKey(
        TableName(table),
        AttributeMap.of(AttributeName("pkey") -> DdbValue.Str(p), AttributeName("skey") -> DdbValue.Str(s))
      )
    }.toVector
    implicit val sys: ActorSystem = system(mode)
    val cap                       = context(mode).journalRowWriteDriver.asInstanceOf[dao.HardDeleteTombstone]
    Await.result(cap.writeTombstone(PersistenceId(id), SequenceNumber(2), candidates).runWith(Sink.ignore), timeout)
  }

  // --- the modes ---------------------------------------------------------------------------------------------------

  private val fixed      = Mode()
  private val fixedHard  = Mode(softDelete = false)
  private val before     = Mode(beforeFix = true)
  private val noLegacy   = Mode(legacyKeys = false)
  private val pipe       = Mode(separator = Some("|"))
  private val pipeBefore = pipe.copy(beforeFix = true)
  private val dot        = Mode(separator = Some("."))

  /** An id whose key changes: it has two separators. */
  private def changedId(name: String): String = {
    val id = s"${uniquePrefix(name)}-part-1"
    journalKey(before, id, 1) should not be journalKey(fixed, id, 1)
    id
  }

  private def expectJournalKeyConflict(result: Either[Throwable, Long], persistenceId: String, other: String): Unit =
    result match {
      case Left(conflict: JournalRowStoreException.KeyConflict) =>
        conflict.persistenceId shouldBe persistenceId
        conflict.conflictingPersistenceId shouldBe Some(other)
      case other => fail(s"expected a key conflict, got $other")
    }

  // --- issue #1009: ids that shared a key, or had none, in 1.3.0 -----------------------------------------------------

  /** Both ids persist, and each replays only its own events. */
  private def bothIdsWork(mode: Mode, a: String, b: String): Unit = {
    persist(mode, a, "a1") shouldBe Right(1L)
    persist(mode, b, "b1") shouldBe Right(1L)
    persist(mode, a, "a2") shouldBe Right(2L)

    val recoveredA = recover(mode, a)
    events(recoveredA) shouldBe Vector(1L -> "a1", 2L -> "a2")
    recoveredA.lastSequenceNr shouldBe 2L
    val recoveredB = recover(mode, b)
    events(recoveredB) shouldBe Vector(1L -> "b1")
    recoveredB.lastSequenceNr shouldBe 1L
    storedRows(journalTableName, a).map(_.sequenceNr) shouldBe Vector(1L, 2L)
    storedRows(journalTableName, b).map(_.sequenceNr) shouldBe Vector(1L)
  }

  /** The id persists and replays. */
  private def idWorks(mode: Mode, id: String): Unit = {
    persist(mode, id, "e1", "e2") shouldBe Right(2L)
    persist(mode, id, "e3") shouldBe Right(3L)
    val recovered = recover(mode, id)
    events(recovered) shouldBe Vector(1L -> "e1", 2L -> "e2", 3L -> "e3")
    recovered.lastSequenceNr shouldBe 3L
    storedRows(journalTableName, id).map(_.sequenceNr) shouldBe Vector(1L, 2L, 3L)
  }

  "ids that collided in 1.3.0" should {
    Seq(false).foreach { head =>
      val label = "without the JournalHead"

      s"both persist and replay when they differ after the second separator ($label)" in {
        val mode   = fixed.copy(headEnabled = head)
        val (a, b) = collidingPair(s"${uniquePrefix("Two")}-X-", id => journalKey(before, id, 1))
        bothIdsWork(mode, a, b)
      }

      s"both persist and replay with the separator '|' ($label)" in {
        val mode   = pipe.copy(headEnabled = head)
        val (a, b) = collidingPair(s"${uniquePrefix("Account")}|", id => journalKey(pipeBefore, id, 1))
        bothIdsWork(mode, a, b)
        journalKey(mode, a, 1)._1 should startWith(a.takeWhile(_ != '|') + "-")
      }

      s"persist and replay when the id ends with the separator ($label)" in {
        idWorks(fixed.copy(headEnabled = head), s"${uniquePrefix("Trailing")}-")
      }

      s"persist and replay with the separator '.' ($label)" in {
        idWorks(dot.copy(headEnabled = head), s"${uniquePrefix("Order")}.1")
      }
    }
  }

  // --- a new key that is the 1.3.0 key of another id ---------------------------------------------------------------

  "an id whose new key holds the 1.3.0 row of another id" should {

    "fail with a key conflict and leave that row, for 'Order-' and 'Order--<n>'" in {
      val prefix = uniquePrefix("Order")
      val x      = s"$prefix-"
      val y      = idWithOldKey(journalKey(fixed, x, 1), n => s"$prefix--$n", journalKey(before, _, 1))
      persistOk(before, y, "y1")
      expectJournalKeyConflict(persist(fixed, x, "x1"), x, y)
      events(recover(fixed, y)) shouldBe Vector(1L -> "y1")
      storedRows(journalTableName, x) shouldBe empty
    }

    "fail with a key conflict and leave that row, for 'A|B' and 'AB|<n>'" in {
      val x = "A|B"
      val y = idWithOldKey(journalKey(pipe, x, 1), n => s"AB|$n", journalKey(pipeBefore, _, 1))
      persistOk(pipeBefore, y, "y1")
      expectJournalKeyConflict(persist(pipe, x, "x1"), x, y)
      events(recover(pipe, y)) shouldBe Vector(1L -> "y1")
      storedRows(journalTableName, x) shouldBe empty
    }

  }

  // --- rows written by 1.3.0 ---------------------------------------------------------------------------------------

  "journal rows written by 1.3.0" should {

    "replay in order with the rows written after the change, and give the highest sequence number" in {
      val id = changedId("Replay")
      persistOk(before, id, "e1", "e2", "e3")
      persistOk(fixed, id, "e4", "e5")
      val recovered = recover(fixed, id)
      events(recovered) shouldBe (1L to 5L).map(n => n -> s"e$n").toVector
      recovered.lastSequenceNr shouldBe 5L
      val rows = storedRows(journalTableName, id)
      rows.map(_.sequenceNr) shouldBe (1L to 5L).toVector
      rows.map(r => (r.pkey, r.skey)) shouldBe
      (1L to 3L).map(journalKey(before, id, _)) ++ (4L to 5L).map(journalKey(fixed, id, _))
    }

    // Observe the DAO's Long before the Pekko plugin maps it to Unit.
    def deleteCount(mode: Mode, id: String): scala.util.Try[Long] = {
      implicit val sys: ActorSystem = system(mode)
      val ctx                       = context(mode)
      val serializer =
        new com.github.j5ik2o.pekko.persistence.dynamodb.journal.serialization.ByteArrayJournalSerializer(
          org.apache.pekko.serialization.SerializationExtension(sys),
          ctx.pluginConfig.tagSeparator,
          ctx.metricsReporter,
          ctx.traceReporter
        )
      val writer = new dao.WriteJournalDaoImpl(ctx, ctx.journalRowWriteDriver, serializer)(ctx.pluginExecutor, sys)
      try
        scala.util.Try(
          Await.result(writer.deleteMessages(PersistenceId(id), SequenceNumber(10)).runWith(Sink.head), timeout)
        )
      finally writer.dispose()
    }

    def seedRange(mode: Mode, id: String, lower: Set[Int]): Unit = {
      persistOk(mode, id, (1 to 10).map(i => s"e$i"): _*)
      (1 to 9)
        .filterNot(lower).foreach(i => dynamoDBClient.deleteItem(journalTableName, keyMap(journalKey(mode, id, i))))
    }

    for (scenario <- Seq("indexed", "derivable", "soft only", "three keys")) {
      s"keep the indexed soft highest image through DAO deletion ($scenario)" in {
        val mode =
          fixedHard.copy(legacyKeys = scenario == "derivable" || scenario == "three keys", observeRequests = true)
        val id      = changedId("IndexedSoft")
        val current = journalKey(mode, id, 10)
        val legacy  = journalKey(before, id, 10)
        val soft    = if (scenario == "derivable") legacy else (current._1 + "-indexed", current._2)
        if (scenario != "derivable") Set(current, legacy, soft).size shouldBe 3
        val hasLower = scenario != "soft only"
        val lower    = if (hasLower) Vector(5, 6).map(n => journalKey(mode, id, n)) else Vector.empty
        seedRange(mode, id, if (hasLower) Set(5, 6) else Set.empty)
        val image = readJournalItem(current).get
        image.putAll(keyMap(soft))
        image.put("deleted", new AttributeValue().withBOOL(true))
        image.put("unknown-attribute", new AttributeValue().withS("keep the indexed soft image"))
        image.put("write-token", new AttributeValue().withB(java.nio.ByteBuffer.wrap(Array.fill[Byte](16)(7))))
        dynamoDBClient.putItem(journalTableName, image)
        if (!hasLower) {
          val other = readJournalItem(current).get
          other.put("deleted", new AttributeValue().withBOOL(true))
          dynamoDBClient.putItem(journalTableName, other)
        }
        val indexedKeys  = (lower ++ Vector(current, soft)).toSet
        val beforeImages = (indexedKeys + legacy).map(k => k -> readJournalItem(k)).toMap
        val query = new sdk.QueryRequest()
          .withTableName(journalTableName).withIndexName(context(mode).pluginConfig.getJournalRowsIndexName)
          .withKeyConditionExpression("#pid = :pid")
          .withExpressionAttributeNames(Map("#pid" -> "persistence-id").asJava)
          .withExpressionAttributeValues(Map(":pid" -> new AttributeValue().withS(id)).asJava)
        TestProbe()(system(mode)).awaitAssert(
          {
            val visible = dynamoDBClient.query(query).getItems.asScala.toVector
            visible.map(physicalKey).toSet shouldBe indexedKeys
            visible.find(row => physicalKey(row) == soft).get.get("deleted").getBOOL shouldBe true
          },
          timeout,
          100.millis
        )
        val observed = new java.util.concurrent.ConcurrentLinkedQueue[PhysicalKey]()
        val reads    = new java.util.concurrent.ConcurrentLinkedQueue[PhysicalKey]()
        val writes   = new java.util.concurrent.ConcurrentLinkedQueue[com.amazonaws.AmazonWebServiceRequest]()
        val order    = new java.util.concurrent.ConcurrentLinkedQueue[String]()
        val result = observe(
          {
            case get: sdk.GetItemRequest if get.getConsistentRead == java.lang.Boolean.TRUE =>
              reads.add(physicalKey(get.getKey)); ()
            case r if mutation(r) =>
              writes.add(r)
              r match {
                case d: sdk.DeleteItemRequest => order.add("lower " + physicalKey(d.getKey)); ()
                case _                        => order.add(r.getClass.getSimpleName); ()
              }
          },
          { case _: sdk.TransactWriteItemsRequest => order.add("committed"); () },
          page = page => page.getItems.asScala.foreach(row => observed.add(physicalKey(row)))
        ) { deleteCount(mode, id) }
        val afterImages = beforeImages.keys.map(k => k -> readJournalItem(k)).toMap
        info(
          s"indexed-soft $scenario result=$result reads=${reads.asScala.toVector} order=${order.asScala.toVector} current=${afterImages(current).map(_.get("message").getB.remaining())} softIntact=${afterImages(soft).contains(image)}"
        )
        observed.asScala.toSet shouldBe indexedKeys
        afterImages(soft) shouldBe Some(image)
        if (!hasLower || scenario == "three keys") {
          if (!hasLower) result.get shouldBe 0L
          else result.failed.get.getMessage should include("3")
          writes.asScala shouldBe empty
          afterImages shouldBe beforeImages
        } else {
          result.get shouldBe 2L
          reads.asScala.filter(k => k == current || k == soft).toVector should contain theSameElementsAs Seq(
            current,
            soft
          )
          order.asScala.toVector shouldBe Vector("TransactWriteItemsRequest", "committed") ++ lower.map(k =>
            "lower " + k
          )
          val tx = writes.element().asInstanceOf[sdk.TransactWriteItemsRequest]
          transactKeys(tx) shouldBe Map(current -> "delete", soft -> "check")
          tx.getTransactItems.asScala.foreach { slot =>
            val condition = Option(slot.getConditionCheck)
              .map(_.getConditionExpression)
              .getOrElse(slot.getDelete.getConditionExpression)
            condition should not be empty
          }
          afterImages(current) shouldBe None
          lower.foreach(k => afterImages(k) shouldBe None)
          recover(mode, id).lastSequenceNr shouldBe 10L
        }
      }
    }

    for (kind <- Seq("live copy", "initially absent", "soft copy")) {
      s"settle every known lower key when the GSI omits a $kind" in {
        val mode    = fixedHard.copy(observeRequests = true)
        val id      = changedId("Omitted")
        val current = journalKey(mode, id, 5)
        val legacy  = journalKey(before, id, 5)
        val high    = journalKey(mode, id, 10)
        seedRange(mode, id, Set(5))
        val copy = new java.util.HashMap[String, AttributeValue](readJournalItem(current).get)
        copy.putAll(keyMap(legacy))
        copy.put("marker", new AttributeValue().withS("retained"))
        if (kind == "soft copy") copy.put("deleted", new AttributeValue().withBOOL(true))
        if (kind != "initially absent") dynamoDBClient.putItem(journalTableName, copy)
        val requests = new java.util.concurrent.ConcurrentLinkedQueue[String]()
        val result = observe(
          { case r => requests.add(r.getClass.getSimpleName); () },
          page = page => page.setItems(page.getItems.asScala.filterNot(item => physicalKey(item) == legacy).asJava)
        ) { deleteCount(mode, id) }
        val observed  = readJournalItem(legacy)
        val finalHigh = readJournalItem(high)
        info(
          s"lower-key kind=$kind result=$result currentPresent=${readJournalItem(current).isDefined} legacyPresent=${observed.isDefined} highPresent=${finalHigh.isDefined} requests=${requests.asScala.toVector}"
        )
        result.isSuccess shouldBe true
        readJournalItem(current) shouldBe None
        observed shouldBe (if (kind == "soft copy") Some(copy) else None)
        finalHigh.get.get("deleted").getBOOL shouldBe true
        finalHigh.get.get("message").getB.remaining() shouldBe 0
        requests.asScala.count(_ == "QueryRequest") shouldBe 1
      }
    }

    "delete a repeated non-resolver lower index key once before the next number" in {
      val mode = fixedHard.copy(legacyKeys = false, observeRequests = true)
      val id   = changedId("RepeatedKey")
      seedRange(mode, id, Set(5, 6))
      val current = journalKey(mode, id, 5)
      val indexed = current._1 + "-moved" -> current._2
      val next    = journalKey(mode, id, 6)
      moveRow(journalTableName, current, indexed)
      val sent       = new java.util.concurrent.ConcurrentLinkedQueue[PhysicalKey]()
      val duplicated = new java.util.concurrent.atomic.AtomicBoolean()
      val result = observe(
        { case d: sdk.DeleteItemRequest => sent.add(physicalKey(d.getKey)); () },
        page = page => {
          val rows = page.getItems.asScala.toVector
          rows.find(row => physicalKey(row) == indexed).foreach { row =>
            page.setItems((rows ++ Vector.fill(256)(row)).asJava)
            duplicated.set(true)
          }
        }
      ) { deleteCount(mode, id) }
      duplicated.get() shouldBe true
      result.isSuccess shouldBe true
      val order = sent.asScala.toVector
      order.count(_ == indexed) shouldBe 1
      order.count(_ == next) shouldBe 1
      order.indexOf(indexed) should be < order.indexOf(next)
      readJournalItem(indexed) shouldBe None
      readJournalItem(next) shouldBe None
      readJournalItem(journalKey(mode, id, 10)).get.get("message").getB.remaining() shouldBe 0
    }

    for (invalid <- Seq("foreign pid", "wrong number", "malformed body")) {
      s"stop before the next number when a derived lower key holds a $invalid" in {
        val mode = fixedHard.copy(observeRequests = true)
        val id   = changedId("InvalidLower")
        seedRange(mode, id, Set(5, 6))
        val key   = journalKey(before, id, 5)
        val image = new java.util.HashMap[String, AttributeValue](readJournalItem(journalKey(mode, id, 5)).get)
        image.putAll(keyMap(key))
        invalid match {
          case "foreign pid"  => image.put("persistence-id", new AttributeValue().withS(id + "-foreign"))
          case "wrong number" => image.put("sequence-nr", new AttributeValue().withN("99"))
          case _              => image.remove("message")
        }
        dynamoDBClient.putItem(journalTableName, image)
        val next         = journalKey(mode, id, 6)
        val original     = readJournalItem(next).get
        val originalHigh = readJournalItem(journalKey(mode, id, 10))
        val deletes      = new java.util.concurrent.ConcurrentLinkedQueue[PhysicalKey]()
        val result = observe(
          { case d: sdk.DeleteItemRequest => deletes.add(physicalKey(d.getKey)); () },
          page = page => page.setItems(page.getItems.asScala.filterNot(row => physicalKey(row) == key).asJava)
        ) {
          deleteCount(mode, id)
        }
        val high = readJournalItem(journalKey(mode, id, 10))
        info(
          s"invalid-lower kind=$invalid result=$result protected=${readJournalItem(key).contains(image)} nextPresent=${readJournalItem(next).isDefined} sends=${deletes.asScala.toVector}"
        )
        result.isFailure shouldBe true
        val cause = rootCause(result.failed.get)
        invalid match {
          case "foreign pid"  => cause.getMessage should include(id + "-foreign")
          case "wrong number" => cause.getMessage should include("sequence number 99")
          case _ =>
            cause.getMessage should include("cannot decode journal row")
            cause.getMessage should include("Missing(message)")
        }
        readJournalItem(key) shouldBe Some(image)
        readJournalItem(next) shouldBe Some(original)
        deletes.asScala.toVector should not contain next
        if (invalid == "malformed body") high shouldBe originalHigh
        else high.get.get("message").getB.remaining() shouldBe 0
      }
    }

    for (kind <- Seq("live", "absent", "soft")) {
      s"classify a previously indexed lower row that is $kind before deletion" in {
        val mode = fixedHard.copy(legacyKeys = false, observeRequests = true)
        val id   = changedId("LowerClass")
        seedRange(mode, id, Set(5))
        val key  = journalKey(mode, id, 5)
        val high = journalKey(mode, id, 10)
        val soft = new java.util.HashMap[String, AttributeValue](readJournalItem(key).get)
        soft.put("deleted", new AttributeValue().withBOOL(true))
        soft.put("marker", new AttributeValue().withS("keep"))
        val seen     = new java.util.concurrent.atomic.AtomicBoolean()
        val requests = new java.util.concurrent.ConcurrentLinkedQueue[String]()
        val count = observe(
          { case r => requests.add(r.getClass.getSimpleName); () },
          page = page => {
            if (page.getItems.asScala.exists(row => physicalKey(row) == key) && seen.compareAndSet(false, true)) {
              if (kind == "absent") dynamoDBClient.deleteItem(journalTableName, keyMap(key))
              if (kind == "soft") dynamoDBClient.putItem(journalTableName, soft)
            }
          }
        ) { deleteCount(mode, id) }
        val row = readJournalItem(key)
        info(
          s"lower-class kind=$kind result=$count lowerPresent=${row.isDefined} highPresent=${readJournalItem(high).isDefined} requests=${requests.asScala.toVector}"
        )
        seen.get() shouldBe true
        count.isSuccess shouldBe true
        row shouldBe (if (kind == "soft") Some(soft) else None)
        readJournalItem(high).get.get("message").getB.remaining() shouldBe 0
      }
    }

    for {
      queued <- Seq(false, true)
      actorEntry <- Seq(false, true)
    } {
      s"stop lower deletes after a committed reply is lost with write backoff (queue=$queued actor=$actorEntry)" in {
        val mode = fixedHard.copy(legacyKeys = false, backoff = true, queued = queued, observeRequests = true)
        val id   = changedId("Ambiguous")
        seedRange(mode, id, Set(5, 6))
        val first    = journalKey(mode, id, 5)
        val next     = journalKey(mode, id, 6)
        val high     = journalKey(mode, id, 10)
        val original = readJournalItem(next).get
        val dropped  = new java.util.concurrent.atomic.AtomicBoolean()
        val sends    = new java.util.concurrent.ConcurrentLinkedQueue[PhysicalKey]()
        val requests = new java.util.concurrent.ConcurrentLinkedQueue[String]()
        def invokeDelete(): scala.util.Try[String] =
          if (actorEntry)
            tryCommand(mode, id, DeleteTo(10)).fold(scala.util.Failure(_), _ => scala.util.Success("actor completed"))
          else deleteCount(mode, id).map(_.toString)
        val result = observe(
          { case r =>
            requests.add(r.getClass.getSimpleName)
            r match {
              case d: sdk.DeleteItemRequest => sends.add(physicalKey(d.getKey)); ()
              case _                        => ()
            }
          },
          {
            case d: sdk.DeleteItemRequest if physicalKey(d.getKey) == first && dropped.compareAndSet(false, true) =>
              throw new IllegalStateException("lower committed reply lost")
          }
        ) { invokeDelete() }
        val afterFirst    = readJournalItem(first)
        val afterNext     = readJournalItem(next)
        val afterHigh     = readJournalItem(high)
        val retryRequests = new java.util.concurrent.ConcurrentLinkedQueue[String]()
        val retry         = observe { case r => retryRequests.add(r.getClass.getSimpleName); () } { invokeDelete() }
        info(
          s"lower-loss queue=$queued actor=$actorEntry result=$result retry=$retry firstPresent=${afterFirst.isDefined} nextPresent=${afterNext.isDefined} highPresent=${afterHigh.isDefined} sends=${sends.asScala.toVector} requests=${requests.asScala.toVector} retryRequests=${retryRequests.asScala.toVector}"
        )
        dropped.get() shouldBe true
        result.failed.map(rootCause).map(_.getMessage).toOption shouldBe Some("lower committed reply lost")
        sends.asScala.toVector shouldBe Vector(first)
        afterFirst shouldBe None
        afterNext shouldBe Some(original)
        afterHigh.get.get("deleted").getBOOL shouldBe true
        retry.isSuccess shouldBe true
        readJournalItem(next) shouldBe None
        readJournalItem(high) shouldBe afterHigh
      }
    }

    for (async <- Seq(false, true)) {
      s"confirm a single known key before lower deletion (async=$async)" in {
        val mode = fixedHard.copy(async = async, legacyKeys = false, observeRequests = true)
        val id   = s"Single-$async-key"
        persistOk(mode, id, "lower", "highest")
        val lower   = journalKey(mode, id, 1)
        val highest = journalKey(mode, id, 2)
        val rows    = storedRows(journalTableName, id).filter(_.sequenceNr == 2)
        rows.map(row => row.pkey -> row.skey) shouldBe Vector(highest)
        val tomb = readJournalItem(highest).get
        tomb.put("deleted", new AttributeValue().withBOOL(true))
        tomb.put("message", new AttributeValue().withB(java.nio.ByteBuffer.allocate(0)))
        tomb.remove("tags")
        tomb.remove("write-token")
        val trace = new java.util.concurrent.ConcurrentLinkedQueue[String]()
        observe(
          {
            case u: sdk.UpdateItemRequest
                if physicalKey(u.getKey) == highest && u.getTableName == journalTableName &&
                Option(u.getConditionExpression).exists(_.nonEmpty) =>
              trace.add("update"); ()
            case d: sdk.DeleteItemRequest
                if physicalKey(d.getKey) == lower && d.getTableName == journalTableName &&
                Option(d.getConditionExpression).exists(_.nonEmpty) =>
              trace.add("lower"); ()
            case r if mutation(r) => trace.add(r.getClass.getSimpleName); ()
          },
          { case _: sdk.UpdateItemRequest => trace.add("confirmed"); () }
        ) { command(mode, id, DeleteTo(2)) }
        trace.asScala.toVector shouldBe Vector("update", "confirmed", "lower")
        readJournalItem(highest) shouldBe Some(tomb)
        readJournalItem(lower) shouldBe None
        val restarted = recover(mode, id)
        events(restarted) shouldBe empty
        restarted.lastSequenceNr shouldBe 2L
        persistOk(mode, id, "next") shouldBe 3L
      }

    }

    for {
      async <- Seq(false, true)
      backoff <- Seq(false, true)
    } {
      s"propagate a lost single-key commit response through the factory (async=$async backoff=$backoff)" in {
        val mode = fixedHard.copy(async = async, legacyKeys = false, observeRequests = true, backoff = backoff)
        val id   = s"Single-$async-$backoff-lost"
        persistOk(mode, id, "lower", "highest")
        val highest  = journalKey(mode, id, 2)
        val lower    = journalKey(mode, id, 1)
        val original = readJournalItem(lower)
        val sent     = new java.util.concurrent.ConcurrentLinkedQueue[com.amazonaws.AmazonWebServiceRequest]()
        val lost     = new java.util.concurrent.atomic.AtomicBoolean()
        val result = scala.util.Try(
          observe(
            { case r if mutation(r) => sent.add(r); () },
            {
              case _: sdk.UpdateItemRequest if lost.compareAndSet(false, true) =>
                throw new IllegalStateException("lost single-key commit response")
            }
          ) { confirm(mode, id, journalTableName, Vector(highest)) }
        )
        lost.get() shouldBe true
        withClue(s"factory completed=$result, mutations=${sent.size()}: ") {
          sent.size() shouldBe 1
          rootCause(result.failed.get).getMessage shouldBe "lost single-key commit response"
        }
        readJournalItem(highest).get.get("message").getB.remaining() shouldBe 0
        readJournalItem(lower) shouldBe original
      }
    }

    for (dax <- Seq(false, true)) {
      s"reject an indexed key set before mutation (v1-dax=$dax)" in {
        val mode = fixedHard.copy(dax = dax, observeRequests = true)
        val id   = s"Preflight-$dax-v1"
        persistOk(mode, id, "lower", "highest")
        withActor(mode, id) { (actor, probe, _) =>
          val highest = journalKey(mode, id, 2)
          val legacy  = journalKey(before, id, 2)
          val extra   = if (dax) legacy else (highest._1 + "-indexed", highest._2)
          val copy    = readJournalItem(highest).get
          copy.putAll(keyMap(extra))
          dynamoDBClient.putItem(journalTableName, copy)
          val indexed = new java.util.concurrent.ConcurrentLinkedQueue[PhysicalKey]()
          val keys    = Vector(extra, highest, legacy).distinct
          keys.size shouldBe (if (dax) 2 else 3)
          awaitIndexedKeys(mode, id, Set(extra, highest, journalKey(mode, id, 1)))
          val all       = keys :+ journalKey(mode, id, 1)
          val images    = all.map(readJournalItem)
          val mutations = new AtomicInteger()
          val result = observe(
            { case r if mutation(r) => mutations.incrementAndGet(); () },
            page = q =>
              q.getItems.asScala.filter(_.get("sequence-nr").getN == "2").foreach(row => indexed.add(physicalKey(row)))
          ) {
            actor ! DeleteTo(2)
            probe.expectMsgAnyClassOf(timeout, classOf[Completed], classOf[Failed])
          }
          indexed.asScala.toSet shouldBe Set(extra, highest)
          val changed = all.zip(images).count { case (key, image) => readJournalItem(key) != image }
          withClue(s"delete=$result, mutations=${mutations.get()}, changed=$changed: ") {
            val cause = result match {
              case Failed(error) => error
              case other         => fail(s"expected DeleteMessagesFailure, got $other")
            }
            cause.getMessage.toLowerCase(java.util.Locale.ROOT) should include(if (dax) "v1-dax" else "3")
            mutations.get() shouldBe 0
            changed shouldBe 0
          }
        }
      }
    }

    for {
      async <- Seq(false, true)
      queued <- Seq(false, true)
      loseResponse <- Seq(false, true)
      backoff <- if (loseResponse && queued) Seq(false, true) else Seq(false)
    } {
      s"finish a multi-key hard delete across actor restart (async=$async queue=$queued lost=$loseResponse backoff=$backoff)" in {
        val mode = fixedHard.copy(async = async, queued = queued, observeRequests = true, backoff = backoff)
        val id   = changedId("Restart")
        persistOk(mode, id, "lower", "highest")
        val lower   = journalKey(mode, id, 1)
        val current = journalKey(mode, id, 2)
        val legacy  = journalKey(before, id, 2)
        val low     = readJournalItem(lower)
        val tomb    = readJournalItem(current).get
        tomb.put("deleted", new AttributeValue().withBOOL(true))
        tomb.put("message", new AttributeValue().withB(java.nio.ByteBuffer.allocate(0)))
        tomb.remove("tags")
        tomb.remove("write-token")
        val sent    = new java.util.concurrent.ConcurrentLinkedQueue[com.amazonaws.AmazonWebServiceRequest]()
        val dropped = new java.util.concurrent.atomic.AtomicBoolean()
        val result = observe(
          { case r if mutation(r) => sent.add(r); () },
          {
            case _: sdk.TransactWriteItemsRequest if loseResponse && dropped.compareAndSet(false, true) =>
              throw new IllegalStateException("lost committed response")
          }
        ) { tryCommand(mode, id, DeleteTo(2)) }
        val trace = sent.asScala.toVector
        val tx    = trace.collect { case t: sdk.TransactWriteItemsRequest => t }
        tx.size shouldBe 1
        transactKeys(tx.head) shouldBe Map(current -> "update", legacy -> "check")
        trace.head shouldBe tx.head
        readJournalItem(current) shouldBe Some(tomb)
        readJournalItem(legacy) shouldBe None
        if (loseResponse) {
          dropped.get() shouldBe true
          rootCause(result.swap.toOption.get).getMessage should include("lost committed response")
          trace.size shouldBe 1
          readJournalItem(lower) shouldBe low
          val recovered = recover(mode, id)
          recovered.lastSequenceNr shouldBe 2L
          events(recovered) shouldBe Vector(1L -> "lower")
          command(mode, id, DeleteTo(2))
        } else {
          result shouldBe Right(())
          trace.tail.map(_.getClass) shouldBe Vector(classOf[DeleteItemRequest])
          physicalKey(trace.last.asInstanceOf[DeleteItemRequest].getKey) shouldBe lower
        }
        readJournalItem(lower) shouldBe None
        readJournalItem(current) shouldBe Some(tomb)
        val restarted = recover(mode, id)
        events(restarted) shouldBe empty
        restarted.lastSequenceNr shouldBe 2L
        persistOk(mode, id, "next") shouldBe 3L
      }
    }

    for {
      async <- Seq(false, true)
      scenario <- Seq(
        "absent",
        "soft plus live",
        "tomb plus live",
        "tomb alone",
        "two soft",
        "unknown reason",
        "missing reason",
        "third key"
      )
    } {
      s"confirm a multi-key hard delete through the factory driver (async=$async $scenario)" in {
        val mode = fixedHard.copy(async = async, observeRequests = true)
        val id   = changedId("Pair")
        persistOk(mode, id, "one", "two")
        val current = journalKey(mode, id, 2)
        val legacy  = journalKey(before, id, 2)
        val lower   = journalKey(mode, id, 1)
        val low     = readJournalItem(lower)
        val keeper  = readJournalItem(current).get
        val copy    = new java.util.HashMap[String, AttributeValue](keeper)
        copy.putAll(keyMap(legacy))
        keeper.put("deleted", new AttributeValue().withBOOL(true))
        keeper.put("opaque", new AttributeValue().withS("unchanged"))
        if (scenario.startsWith("tomb")) {
          keeper.put("message", new AttributeValue().withB(java.nio.ByteBuffer.allocate(0)))
          keeper.remove("tags")
          keeper.remove("write-token")
        }
        if (scenario == "two soft") {
          copy.put("deleted", new AttributeValue().withBOOL(true))
          copy.put("tags", new AttributeValue().withS("distinct"))
        }
        if (scenario == "absent") dynamoDBClient.deleteItem(journalTableName, keyMap(current))
        else {
          dynamoDBClient.putItem(journalTableName, keeper)
          if (scenario != "tomb alone") dynamoDBClient.putItem(journalTableName, copy)
        }
        val third   = (current._1 + "-third", current._2)
        val keys    = if (scenario == "third key") Vector(current, legacy, third) else Vector(current)
        val sent    = new java.util.concurrent.ConcurrentLinkedQueue[com.amazonaws.AmazonWebServiceRequest]()
        val rereads = new AtomicInteger()
        val observed = scala.util.Try(observe {
          case _: GetItemRequest if !sent.isEmpty => rereads.incrementAndGet(); ()
          case r if mutation(r) =>
            sent.add(r)
            if (r.isInstanceOf[sdk.TransactWriteItemsRequest] && scenario.endsWith("reason")) {
              val e = new sdk.TransactionCanceledException("scripted cancellation")
              if (scenario == "unknown reason")
                e.setCancellationReasons(
                  Vector("Unrecognized", "ConditionalCheckFailed")
                    .map(c => new sdk.CancellationReason().withCode(c)).asJava
                )
              throw e
            }
        } { confirm(mode, id, journalTableName, keys) })
        readJournalItem(lower) shouldBe low
        if (scenario == "third key") {
          observed.isFailure shouldBe true
          sent.isEmpty shouldBe true
          readJournalItem(third) shouldBe None
        } else {
          sent.size shouldBe 1
          val pairs = sent.asScala.collect { case tx: sdk.TransactWriteItemsRequest => transactKeys(tx) }.toVector
          pairs should have size 1
          val actions = pairs.head
          if (scenario == "absent") actions shouldBe Map(current -> "put", legacy -> "check")
          else
            actions shouldBe Map(
              current -> "check",
              legacy  -> (if (scenario == "two soft" || scenario == "tomb alone") "check" else "delete")
            )
          observed.isFailure shouldBe scenario.endsWith("reason")
          if (scenario.endsWith("reason")) rereads.get() shouldBe 0
        }
        if (scenario == "absent") {
          val row = readJournalItem(current).get
          row.get("message").getB.remaining() shouldBe 0
          row.get("deleted").getBOOL shouldBe true
          row.get("persistence-id").getS shouldBe id
          row.get("sequence-nr").getN shouldBe "2"
          row.containsKey("tags") shouldBe false
          row.containsKey("write-token") shouldBe false
          readJournalItem(legacy) shouldBe None
        } else {
          readJournalItem(current) shouldBe Some(keeper)
          readJournalItem(legacy) shouldBe (if (scenario.endsWith("plus live") || scenario == "tomb alone") None
                                            else Some(copy))
        }
      }
    }

    for {
      queued <- Seq(false, true)
      async <- Seq(false, true)
    } {
      s"retry a multi-key hard delete after a partial lower failure (queue=$queued async=$async)" in {
        val mode = fixedHard.copy(queued = queued, async = async, observeRequests = true)
        val id   = changedId("Retry")
        persistOk(mode, id, "one", "two", "three", "four")
        val keys             = (1L to 4L).map(journalKey(mode, id, _)).toVector
        val original         = readJournalItem(keys(1)).get
        val sent             = new java.util.concurrent.ConcurrentLinkedQueue[PhysicalKey]()
        val highestConfirmed = new java.util.concurrent.atomic.AtomicBoolean()
        val firstCommitted   = new java.util.concurrent.atomic.AtomicBoolean()
        val result = observe { case d: sdk.DeleteItemRequest =>
          val k = physicalKey(d.getKey)
          sent.add(k)
          if (k == keys.head)
            highestConfirmed.set(
              readJournalItem(keys.last)
                .exists(row => row.get("deleted").getBOOL && row.get("message").getB.remaining() == 0)
            )
          if (k == keys(1)) {
            firstCommitted.set(readJournalItem(keys.head).isEmpty)
            // The first lower delete must already have committed. Make this
            // condition fail with a state the strongly consistent read cannot classify.
            val malformed = new java.util.HashMap[String, AttributeValue](original)
            malformed.remove("message")
            dynamoDBClient.putItem(journalTableName, malformed)
          }
        } {
          tryCommand(mode, id, DeleteTo(4))
        }
        result.isLeft shouldBe true
        sent.asScala.toVector shouldBe keys.take(2)
        highestConfirmed.get() shouldBe true
        firstCommitted.get() shouldBe true
        readJournalItem(keys.head) shouldBe None
        val high = readJournalItem(keys.last).get
        high.get("deleted").getBOOL shouldBe true
        high.get("message").getB.remaining() shouldBe 0
        readJournalItem(keys(1)).get.containsKey("message") shouldBe false
        readJournalItem(keys(2)) should be(defined)
        dynamoDBClient.putItem(journalTableName, original)
        // The retry must use this newly indexed, non-resolver key.
        val moved = keys(2)._1 + "-moved" -> keys(2)._2
        moveRow(journalTableName, keys(2), moved)
        sent.clear()
        observe { case d: sdk.DeleteItemRequest => sent.add(physicalKey(d.getKey)); () } {
          command(mode, id, DeleteTo(4))
        }
        sent.asScala.toVector shouldBe Vector(keys(1), moved)
        readJournalItem(keys.last) shouldBe Some(high)
        events(recover(mode, id)) shouldBe empty
        storedRows(journalTableName, id).map(r => r.sequenceNr -> r.deleted) shouldBe Vector(4L -> Some(true))
      }
    }

    for {
      exhaust <- Seq(false, true)
      async <- Seq(false, true)
    } {
      s"share the multi-key hard delete retry budget across Update and copy Delete (async=$async exhaust=$exhaust)" in {
        val mode = fixedHard.copy(async = async, observeRequests = true)
        val id   = changedId("Budget")
        persistOk(mode, id, "lower", "highest")
        val current = journalKey(mode, id, 2)
        val legacy  = journalKey(before, id, 2)
        val lower   = journalKey(mode, id, 1)
        val low     = readJournalItem(lower)
        val copy    = readJournalItem(current).get
        copy.putAll(keyMap(legacy))
        val soft = new java.util.HashMap[String, AttributeValue](copy)
        soft.put("deleted", new AttributeValue().withBOOL(true))
        soft.put("opaque", new AttributeValue().withS("keep"))
        val sent     = new java.util.concurrent.ConcurrentLinkedQueue[com.amazonaws.AmazonWebServiceRequest]()
        val attempts = new AtomicInteger()
        val result = observe {
          case tx: sdk.TransactWriteItemsRequest =>
            sent.add(tx)
            // Round 1 loses the absence check. Round 2 marks the current row, then loses
            // the copy Delete to a softening writer. Round 3 must retain that writer.
            attempts.incrementAndGet() match {
              case 1            => dynamoDBClient.putItem(journalTableName, copy)
              case 3            => dynamoDBClient.putItem(journalTableName, soft)
              case 4 if exhaust => dynamoDBClient.putItem(journalTableName, copy)
              case _            => ()
            }
            ()
          case r: GetItemRequest if java.lang.Boolean.TRUE == r.getConsistentRead => sent.add(r); ()
          case r if mutation(r)                                                   => sent.add(r); ()
        } { tryCommand(mode, id, DeleteTo(2)) }
        val trace = sent.asScala.toVector
        val txs   = trace.collect { case tx: sdk.TransactWriteItemsRequest => tx }
        val mark  = Map(current -> "update", legacy -> "check")
        txs.map(transactKeys) shouldBe Vector(
          mark,
          mark,
          Map(current -> "check", legacy  -> "delete"),
          Map(current -> "delete", legacy -> "check")
        )
        for (failed <- Seq(0, 2)) {
          val between = trace.slice(trace.indexWhere(_ eq txs(failed)) + 1, trace.indexWhere(_ eq txs(failed + 1)))
          between.collect { case g: GetItemRequest => physicalKey(g.getKey) }.toSet shouldBe Set(current, legacy)
        }
        trace.takeWhile(r => !(r eq txs.last)).filter(mutation) shouldBe txs.init
        if (exhaust) {
          result.isLeft shouldBe true
          trace.filter(mutation) shouldBe txs
          readJournalItem(legacy) shouldBe Some(copy)
          val highest = readJournalItem(current).get
          highest.get("message").getB.remaining() shouldBe 0
          highest.get("deleted").getBOOL shouldBe true
          readJournalItem(lower) shouldBe low
        } else {
          result shouldBe Right(())
          trace.filter(mutation).drop(4).map(_.getClass) shouldBe Vector(classOf[DeleteItemRequest])
          readJournalItem(legacy) shouldBe Some(soft)
          readJournalItem(current) shouldBe None
          readJournalItem(lower) shouldBe None
          recover(mode, id).lastSequenceNr shouldBe 2L
        }
      }
    }

    for {
      async <- Seq(false, true)
      fault <- Seq("foreign owner", "wrong number", "wrong table", "101 keys")
    } {
      s"preflight a multi-key hard delete before touching a valid row (async=$async $fault)" in {
        val mode = fixedHard.copy(async = async, observeRequests = true)
        val id   = changedId("Scope")
        persistOk(mode, id, "one", "two")
        val current = journalKey(mode, id, 2)
        val legacy  = journalKey(before, id, 2)
        val lower   = journalKey(mode, id, 1)
        val high    = readJournalItem(current).get
        val low     = readJournalItem(lower)
        val other   = new java.util.HashMap[String, AttributeValue](high)
        other.putAll(keyMap(legacy))
        if (fault == "foreign owner") other.put("persistence-id", new AttributeValue().withS(id + "-foreign"))
        if (fault == "wrong number") other.put("sequence-nr", new AttributeValue().withN("22"))
        dynamoDBClient.putItem(journalTableName, other)
        val table = if (fault == "wrong table") snapshotTableName else journalTableName
        val keys =
          if (fault == "101 keys") Vector(current, legacy) ++ (1 to 99).map(n => (current._1 + s"-copy-$n", current._2))
          else Vector(current, legacy)
        val mutations = new AtomicInteger()
        observe { case r if mutation(r) => mutations.incrementAndGet(); () } {
          intercept[Exception](confirm(mode, id, table, keys))
        }
        mutations.get() shouldBe 0
        readJournalItem(current) shouldBe Some(high)
        readJournalItem(legacy) shouldBe Some(other)
        readJournalItem(lower) shouldBe low
      }
    }

    for (async <- Seq(false, true)) {
      s"reclassify a late soft row before a multi-key hard delete fallback Put (async=$async)" in {
        val mode = fixedHard.copy(async = async, observeRequests = true)
        val id   = changedId("LatePut")
        persistOk(mode, id, "lower", "highest")
        val lower    = journalKey(mode, id, 1)
        val low      = readJournalItem(lower)
        val current  = journalKey(mode, id, 2)
        val legacy   = journalKey(before, id, 2)
        val retained = readJournalItem(current).get
        retained.putAll(keyMap(legacy))
        retained.put("deleted", new AttributeValue().withBOOL(true))
        retained.put("opaque", new AttributeValue().withS("late"))
        dynamoDBClient.deleteItem(journalTableName, keyMap(current))
        val sent = new java.util.concurrent.ConcurrentLinkedQueue[com.amazonaws.AmazonWebServiceRequest]()
        observe {
          case tx: sdk.TransactWriteItemsRequest =>
            if (sent.isEmpty) dynamoDBClient.putItem(journalTableName, retained)
            sent.add(tx); ()
          case r if mutation(r) => sent.add(r); ()
        } { confirm(mode, id, journalTableName, Vector(current, current)) }
        sent.asScala.toVector.collect { case tx: sdk.TransactWriteItemsRequest => transactKeys(tx) } shouldBe Vector(
          Map(current -> "put", legacy   -> "check"),
          Map(current -> "check", legacy -> "check")
        )
        sent.size shouldBe 2
        readJournalItem(current) shouldBe None
        readJournalItem(legacy) shouldBe Some(retained)
        readJournalItem(lower) shouldBe low
      }
    }

    for {
      queued <- Seq(false, true)
      async <- Seq(false, true)
    } {
      s"stop a multi-key hard delete before lower sends on an incomplete cancellation (async=$async queue=$queued)" in {
        val mode = fixedHard.copy(async = async, queued = queued, observeRequests = true)
        val id   = changedId("Incomplete")
        persistOk(mode, id, "one", "two")
        val current = journalKey(mode, id, 2)
        val legacy  = journalKey(before, id, 2)
        val lower   = journalKey(mode, id, 1)
        val high    = readJournalItem(current)
        val low     = readJournalItem(lower)
        val sent    = new java.util.concurrent.ConcurrentLinkedQueue[com.amazonaws.AmazonWebServiceRequest]()
        val result = observe {
          case r if mutation(r) =>
            sent.add(r)
            if (r.isInstanceOf[sdk.TransactWriteItemsRequest])
              throw new sdk.TransactionCanceledException("one reason for two slots")
                .withCancellationReasons(new sdk.CancellationReason().withCode("ConditionalCheckFailed"))
        } { tryCommand(mode, id, DeleteTo(2)) }
        result.isLeft shouldBe true
        sent.asScala.map(_.getClass).toVector shouldBe Vector(classOf[sdk.TransactWriteItemsRequest])
        readJournalItem(lower) shouldBe low
        readJournalItem(current) shouldBe high
        readJournalItem(legacy) shouldBe None
        val restarted = recover(mode, id)
        restarted.lastSequenceNr shouldBe 2L
        events(restarted) shouldBe Vector(1L -> "one", 2L -> "two")
      }
    }

    "keep the highest legacy row as an empty tombstone across recovery and a second delete" in {
      val id = changedId("Tombstone")
      persistOk(before, id, "e1", "e2", "e3")
      command(fixed, id, DeleteTo(1))
      command(fixedHard, id, DeleteTo(Long.MaxValue))
      val after = recover(fixedHard, id)
      events(after) shouldBe empty
      after.lastSequenceNr shouldBe 3L
      val rows = storedRows(journalTableName, id)
      rows.map(r => (r.pkey, r.skey)) shouldBe Vector(1L, 3L).map(journalKey(before, id, _))
      rows.map(_.deleted) shouldBe Vector(Some(true), Some(true))
      readJournalItem(journalKey(before, id, 3)).get.get("message").getB.remaining() shouldBe 0
      persistOk(fixedHard, id, "e4") shouldBe 4L
      command(fixedHard, id, DeleteTo(Long.MaxValue))
      storedRows(journalTableName, id).map(r => r.sequenceNr -> r.deleted) shouldBe Vector(
        1L -> Some(true),
        4L -> Some(true)
      )
      readJournalItem(journalKey(fixedHard, id, 4)).get.get("message").getB.remaining() shouldBe 0
      recover(fixedHard, id).lastSequenceNr shouldBe 4L
    }

    "be removed by a hard delete" in {
      val id = changedId("Hard")
      persistOk(before, id, "e1", "e2", "e3")
      persistOk(fixedHard, id, "e4")
      command(fixedHard, id, DeleteTo(3))
      val recovered = recover(fixedHard, id)
      events(recovered) shouldBe Vector(4L -> "e4")
      recovered.lastSequenceNr shouldBe 4L
      storedRows(journalTableName, id).map(r => r.sequenceNr -> r.deleted) shouldBe Vector(
        3L -> Some(true),
        4L -> Some(false)
      )
    }

    "succeed on a hard delete when the range contains only a previously soft-deleted row" in {
      val id = changedId("EmptyHardDelete")
      persistOk(fixed, id, "e1", "e2")
      command(fixed, id, DeleteTo(1))
      val beforeDelete = storedRows(journalTableName, id)
      beforeDelete.map(row => row.sequenceNr -> row.deleted) shouldBe Vector(1L -> Some(true), 2L -> Some(false))

      command(fixedHard, id, DeleteTo(1))

      storedRows(journalTableName, id) shouldBe beforeDelete
      events(recover(fixedHard, id)) shouldBe Vector(2L -> "e2")
    }

    "expose the hard delete capability on the driver returned by the v1 factory" in {
      // Resolve the internal trait at run time so the tests also compile against the stage 4 baseline.
      val capability = Class.forName(s"${classOf[JournalRowWriteDriver].getPackage.getName}.HardDeleteTombstone")
      capability.isInstance(context(fixedHard).journalRowWriteDriver) shouldBe true
    }

    "stay deleted after a soft delete" in {
      val id = changedId("Soft")
      persistOk(before, id, "e1", "e2", "e3")
      persistOk(fixed, id, "e4")
      command(fixed, id, DeleteTo(2))
      val recovered = recover(fixed, id)
      events(recovered) shouldBe Vector(3L -> "e3", 4L -> "e4")
      recovered.lastSequenceNr shouldBe 4L
      val rows = storedRows(journalTableName, id)
      rows.map(r => r.sequenceNr -> r.deleted) shouldBe Vector(
        1L -> Some(true),
        2L -> Some(true),
        3L -> Some(false),
        4L -> Some(false)
      )
      // the events under their 1.3.0 keys are marked deleted there
      rows.filter(_.deleted.contains(true)).map(r => (r.pkey, r.skey)) shouldBe Seq(1L, 2L).map(
        journalKey(before, id, _)
      )
    }

    "be updated in place" in {
      val id = changedId("Update")
      persistOk(before, id, "e1", "e2")
      persistOk(fixed, id, "e3")
      updateEvent(fixed, id, 1, "e1-updated")
      updateEvent(fixed, id, 3, "e3-updated")
      events(recover(fixed, id)) shouldBe Vector(1L -> "e1-updated", 2L -> "e2", 3L -> "e3-updated")
      storedRows(journalTableName, id).map(r => (r.pkey, r.skey)) shouldBe
      Seq(journalKey(before, id, 1), journalKey(before, id, 2), journalKey(fixed, id, 3))
    }

    "refuse an in-place update of an event that is soft deleted under its 1.3.0 key" in {
      val id = changedId("UpdateDeleted")
      persistOk(before, id, "e1", "e2")
      command(before, id, DeleteTo(1)) // 1.3.0 soft deletes under the old key
      tryUpdateEvent(fixed, id, 1, "e1-updated").isLeft shouldBe true
      events(recover(fixed, id)) shouldBe Vector(2L -> "e2")
    }

    "keep the rows of another id that overwrote the shared key before 1.3.0" in {
      val (a, b) = collidingPair(s"${uniquePrefix("Victim")}-X-", id => journalKey(before, id, 1))
      persistOk(before, a, "a1", "a2")
      // Before 1.3.0, b overwrote the row of a at sequence number 1: the event a1 is lost.
      persistOk(fixed, b, "b1")
      moveRow(journalTableName, journalKey(fixed, b, 1), journalKey(before, b, 1))
      val lost = recover(fixed, a)
      events(lost) shouldBe Vector(2L -> "a2")
      lost.lastSequenceNr shouldBe 2L
      command(fixed, a, DeleteTo(2))
      events(recover(fixed, a)) shouldBe empty
      tryUpdateEvent(fixed, a, 1, "must-not-be-written").isLeft shouldBe true
      events(recover(fixed, b)) shouldBe Vector(1L -> "b1")
      storedRows(journalTableName, b).map(r => r.sequenceNr -> r.deleted) shouldBe Vector(1L -> Some(false))
    }

    "not be confused with the row of another id when a delete or a soft delete names a shared key" in {
      val (a, b) = collidingPair(s"${uniquePrefix("Guard")}-X-", id => journalKey(before, id, 1))
      persistOk(before, b, "b1") // the 1.3.0 key that a shares now holds the row of b
      val driver                          = context(fixed).journalRowWriteDriver
      implicit val sys: ActorSystem       = system(fixed)
      val eventOfA                        = PersistenceIdWithSeqNr(PersistenceId(a), SequenceNumber(1))
      def run[T](source: Source[T, _]): T = Await.result(source.runWith(Sink.last), timeout)
      run(Source.single(eventOfA).via(driver.singleDeleteJournalRowFlow))
      run(
        Source
          .single(Seq(eventOfA, eventOfA.copy(sequenceNumber = SequenceNumber(2)))).via(
            driver.multiDeleteJournalRowsFlow
          )
      )
      run(
        Source
          .single(JournalRow(PersistenceId(a), SequenceNumber(1), deleted = true, Array.emptyByteArray, 0L))
          .via(driver.singlePutJournalRowFlow)
      )
      events(recover(fixed, b)) shouldBe Vector(1L -> "b1")
      storedRows(journalTableName, b).map(r => (r.pkey, r.skey)) shouldBe Vector(journalKey(before, b, 1))
    }

    "keep working with the separator '|', whose partition key also changes" in {
      val pipeHard = pipe.copy(softDelete = false)
      val id       = s"${uniquePrefix("Account")}|01ABC"
      journalKey(pipeBefore, id, 1)._1 should not be journalKey(pipe, id, 1)._1
      persistOk(pipeBefore, id, "e1", "e2", "e3")
      persistOk(pipe, id, "e4")
      command(pipe, id, DeleteTo(1))
      command(pipeHard, id, DeleteTo(2))
      val recovered = recover(pipe, id)
      events(recovered) shouldBe Vector(3L -> "e3", 4L -> "e4")
      recovered.lastSequenceNr shouldBe 4L
      storedRows(journalTableName, id).map(r => r.sequenceNr -> r.deleted) shouldBe Vector(
        1L -> Some(true),
        2L -> Some(true),
        3L -> Some(false),
        4L -> Some(false)
      )
    }

    "be soft deleted under the 1.3.0 key when the new key holds another id's 1.3.0 row (review of #1022)" in {
      // With `|`, the new key of `C|D` is the 1.3.0 key of `CD|<n>`.
      val x = "C|D"
      val y = idWithOldKey(journalKey(pipe, x, 1), n => s"CD|$n", journalKey(pipeBefore, _, 1))
      persistOk(pipeBefore, x, "x1", "x2")
      persistOk(pipeBefore, y, "y1")
      command(pipe, x, DeleteTo(2))
      val recovered = recover(pipe, x)
      events(recovered) shouldBe empty
      recovered.lastSequenceNr shouldBe 2L
      storedRows(journalTableName, x).map(r => r.sequenceNr -> r.deleted) shouldBe Vector(
        1L -> Some(true),
        2L -> Some(true)
      )
      events(recover(pipe, y)) shouldBe Vector(1L -> "y1")
    }

    "keep working when the new partition key of the id would exceed 2,048 bytes (review of #1022)" in {
      val pipeHard = pipe.copy(softDelete = false)
      val id       = ("A" * 2008) + "|B" // 1.3.0 gave it a 42-byte partition key
      journalKey(pipeBefore, id, 1)._1.length shouldBe 42
      persistOk(pipeBefore, id, "e1", "e2")
      persistOk(pipe, id, "e3", "e4")
      updateEvent(pipe, id, 1, "e1-updated")
      events(recover(pipe, id)) shouldBe Vector(1L -> "e1-updated", 2L -> "e2", 3L -> "e3", 4L -> "e4")
      command(pipeHard, id, DeleteTo(1))
      command(pipe, id, DeleteTo(3))
      val recovered = recover(pipe, id)
      events(recovered) shouldBe Vector(4L -> "e4")
      recovered.lastSequenceNr shouldBe 4L
      journalKey(pipe, id, 1)._1 should startWith("#h1#")
    }

    "use the indexed legacy key for hard delete even when legacy-keys-enabled is false" in {
      val id = changedId("NoLegacy")
      persistOk(before, id, "e1", "e2")
      tryUpdateEvent(noLegacy, id, 1, "e1-updated").isLeft shouldBe true
      command(noLegacy.copy(softDelete = false), id, DeleteTo(1))
      events(recover(noLegacy, id)) shouldBe Vector(2L -> "e2")
      storedRows(journalTableName, id).map(r => (r.pkey, r.skey)) shouldBe Seq(1L, 2L).map(journalKey(before, id, _))
    }
  }

  "the default configuration, and the 1.3.0 class names set explicitly," should {

    "keep legal 1.3.0 keys and parser failures, and reject oversized physical keys" in {
      def outcome(key: => (String, String)): Either[Class[_], (String, String)] =
        scala.util.Try(key).toEither.left.map(_.getClass)
      def expected(id: String, separator: String, shardCount: Int): Either[Class[_], (String, String)] =
        outcome((BeforeKeyFix.partitionKey(id, separator, shardCount), BeforeKeyFix.sortKey(id, 7, separator)))
          .flatMap { case (pk, sk) =>
            if (pk.getBytes("UTF-8").length <= 2048 && sk.getBytes("UTF-8").length <= 1024) Right(pk -> sk)
            else Left(classOf[IllegalArgumentException])
          }

      val alphabet = Seq("a", "b", "-", "|", ".")
      val ids = (1 to 3).flatMap(n =>
        Seq.fill(n)(alphabet).foldLeft(Seq(""))((acc, cs) => acc.flatMap(a => cs.map(a + _)))
      ) ++ Seq(
        "Order-",
        "shopping-cart-1",
        "UserAccount|33",
        "Order.1",
        s"Order-item-${"x" * 1010}",
        "é" * 502,
        "é" * 502 + "a",
        "A" * 2007 + "-B",
        "A" * 2008 + "-B"
      )
      for {
        separator <- Seq("-", "|", ".")
        mode <- Seq(
          Mode(defaults = true, separator = Some(separator)),
          Mode(explicit130Names = true, separator = Some(separator))
        )
      } {
        ids.foreach { id =>
          withClue(s"journal id=[$id] separator=[$separator]: ") {
            outcome(journalKey(mode, id, 7)) shouldBe expected(id, separator, context(mode).pluginConfig.shardCount)
          }
        }
      }
    }

    "fail to persist an id that 1.3.0 could not write, as 1.3.0 did" in {
      Seq(Mode(defaults = true), Mode(explicit130Names = true)).foreach { mode =>
        persist(mode, s"${uniquePrefix("Order")}-", "e1").left.toOption.get shouldBe an[ArrayIndexOutOfBoundsException]
      }
    }
  }

  "rows written after the change" should {

    "be replayed by 1.3.0, whose deletes do not reach them until the upgrade" in {
      val id = changedId("Rollback")
      persistOk(fixed, id, "e1", "e2", "e3")
      val rolledBack = recover(before, id)
      events(rolledBack) shouldBe Vector(1L -> "e1", 2L -> "e2", 3L -> "e3")
      rolledBack.lastSequenceNr shouldBe 3L
      persistOk(before, id, "e4")
      events(recover(before, id)).map(_._1) shouldBe Vector(1L, 2L, 3L, 4L)

      // 1.3.0 writes its soft delete under the old key, so the rows of the new release stay undeleted.
      command(before, id, DeleteTo(2))
      events(recover(before, id)).map(_._1) shouldBe Vector(1L, 2L, 3L, 4L)

      // After the upgrade, the same delete marks the copies under the new keys deleted too.
      command(fixed, id, DeleteTo(2))
      events(recover(fixed, id)).map(_._1) shouldBe Vector(3L, 4L)
      storedRows(journalTableName, id).map(r => r.sequenceNr -> r.deleted) shouldBe Vector(
        1L -> Some(true),
        1L -> Some(true),
        2L -> Some(true),
        2L -> Some(true),
        3L -> Some(false),
        4L -> Some(false)
      )
    }
  }

  // --- ids longer than the sort key limit --------------------------------------------------------------------------

  "an id whose sort key would exceed 1,024 bytes" should {

    "keep working with the rows that 1.3.0 wrote, under a hashed sort key of the same form for every event" in {
      val id = s"${uniquePrefix("Long")}-item-${"x" * 1000}"
      journalKey(before, id, 1)._2.length should be < 1024
      persistOk(before, id, "e1", "e2")
      persistOk(fixed, id, "e3", "e4")
      val sortKeys = Seq(3L, 4L).map(journalKey(fixed, id, _)._2)
      sortKeys.foreach { key =>
        key should startWith("#h1#")
        key.length shouldBe 4 + 64 + 1 + 19 + 1
      }
      sortKeys.map(_.dropRight(21)).distinct should have size 1
      val recovered = recover(fixed, id)
      events(recovered).map(_._1) shouldBe Vector(1L, 2L, 3L, 4L)
      recovered.lastSequenceNr shouldBe 4L
      command(fixedHard, id, DeleteTo(3))
      persistOk(fixed, id, "e5")
      events(recover(fixed, id)) shouldBe Vector(4L -> "e4", 5L -> "e5")
      storedRows(journalTableName, id).map(_.sequenceNr) shouldBe Vector(3L, 4L, 5L)
    }
  }
}
