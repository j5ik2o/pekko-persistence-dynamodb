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
import org.apache.pekko.testkit.TestProbe
import com.amazonaws.services.dynamodbv2.model.{ AttributeValue, GetItemRequest, PutItemRequest, ScanRequest }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ ClientType, ClientVersion }
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.migration.JournalKeyMigration
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.JournalRowStoreException
import com.github.j5ik2o.pekko.persistence.dynamodb.migration.{
  KeyMigration,
  MigrationOptions,
  MigrationReport,
  MigrationSettings
}
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.snapshot
import com.github.j5ik2o.pekko.persistence.dynamodb.snapshot.SnapshotPluginContext
import com.github.j5ik2o.pekko.persistence.dynamodb.snapshot.config.SnapshotPluginConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.snapshot.migration.SnapshotKeyMigration
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ConfigHelper, DockerAssignedPort, DynamoDBContainerHelper }
import com.typesafe.config.{ Config, ConfigFactory }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import software.amazon.awssdk.auth.credentials.{ AwsBasicCredentials, StaticCredentialsProvider }
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.model.{
  AttributeValue => V2AttributeValue,
  BatchWriteItemRequest,
  PutRequest,
  WriteRequest
}
import software.amazon.awssdk.services.dynamodb.{ DynamoDbClient => V2DynamoDbClient }

import java.lang.reflect.{ InvocationHandler, InvocationTargetException, Method, Proxy }
import java.net.URI
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import scala.concurrent.duration._
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.jdk.CollectionConverters._

object JournalKeyMigrationSpec extends DockerAssignedPort {

  /** The key resolvers of a test system: those of 1.3.0 as it shipped (`BeforeKeyFix`, a node that still runs 1.3.0),
    * the PlainText resolvers of the new key format, or the defaults of reference.conf.
    */
  sealed trait Form
  case object V130 extends Form
  case object PlainText extends Form
  case object Defaults extends Form

  final case class Mode(
      form: Form = PlainText,
      headEnabled: Boolean = false,
      softDelete: Boolean = true,
      separator: Option[String] = None,
      legacyKeys: Boolean = true,
      clientVersion: String = ClientVersion.V2.toString
  )
}

/** The key migration tools on DynamoDB Local with the journal and snapshot plugins (issue #1014): the rows that 1.3.0
  * wrote move to the keys of the PlainText resolvers, the application keeps working before, during, and after the move,
  * and `--reverse` moves them back for 1.3.0.
  */
final class JournalKeyMigrationSpec extends AnyWordSpec with Matchers with DynamoDBContainerHelper {
  import JournalKeyMigrationSpec._
  import PersistenceIdKeySpec.{
    Completed,
    DeleteSnapshotAt,
    DeleteSnapshotsTo,
    DeleteTo,
    Failed,
    PersistAll,
    Persisted,
    Recorder,
    Recovered,
    Snap
  }

  override lazy val dynamoDBPort: Int      = JournalKeyMigrationSpec.dynamoDBPort
  override lazy val controller             = JournalKeyMigrationSpec.controller
  override val legacyJournalTable: Boolean = false

  private val timeout   = 60.seconds
  private val idCounter = new AtomicInteger(0)

  private def unique(name: String): String = s"$name${idCounter.incrementAndGet()}"

  private var systems: Map[Mode, ActorSystem] = Map.empty

  // Created with the tables and closed with them.
  private var v2Client: V2DynamoDbClient = _

  override def afterStartContainers(): Unit = {
    super.afterStartContainers()
    createTable()
    v2Client = V2DynamoDbClient
      .builder()
      .endpointOverride(URI.create(s"http://$dockerHost:$dynamoDBPort"))
      .region(Region.AP_NORTHEAST_1)
      .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("x", "x")))
      .build()
  }

  override def beforeStopContainers(): Unit = {
    Option(v2Client).foreach(_.close())
    v2Client = null
    systems.values.foreach(s => Await.result(s.terminate(), timeout))
    systems = Map.empty
    deleteTable()
    super.beforeStopContainers()
  }

  // --- the systems -------------------------------------------------------------------------------------------------

  private def config(mode: Mode): Config = {
    val separator = mode.separator.fold("")(s => s"""
         |j5ik2o.dynamo-db-journal.persistence-id-separator = "$s"
         |j5ik2o.dynamo-db-snapshot.persistence-id-separator = "$s"
         |""".stripMargin)
    val names: Seq[(String, Class[_])] = mode.form match {
      case V130 =>
        Seq(
          "j5ik2o.dynamo-db-journal.partition-key-resolver-class-name" -> classOf[
            BeforeKeyFix.JournalPartitionKeyResolver
          ],
          "j5ik2o.dynamo-db-journal.sort-key-resolver-class-name" -> classOf[BeforeKeyFix.JournalSortKeyResolver],
          "j5ik2o.dynamo-db-snapshot.partition-key-resolver-class-name" -> classOf[
            BeforeKeyFix.SnapshotPartitionKeyResolverBeforeFix
          ],
          "j5ik2o.dynamo-db-snapshot.sort-key-resolver-class-name" -> classOf[
            BeforeKeyFix.SnapshotSortKeyResolverBeforeFix
          ]
        )
      case PlainText =>
        Seq(
          "j5ik2o.dynamo-db-journal.partition-key-resolver-class-name" -> classOf[
            PartitionKeyResolver.PlainTextPersistenceIdBased
          ],
          "j5ik2o.dynamo-db-journal.sort-key-resolver-class-name" -> classOf[
            SortKeyResolver.PlainTextPersistenceIdWithSeqNr
          ],
          "j5ik2o.dynamo-db-snapshot.partition-key-resolver-class-name" -> classOf[
            snapshot.PartitionKeyResolver.PlainTextPersistenceIdBased
          ],
          "j5ik2o.dynamo-db-snapshot.sort-key-resolver-class-name" -> classOf[
            snapshot.SortKeyResolver.PlainTextPersistenceIdWithSeqNr
          ]
        )
      case Defaults => Seq.empty
    }
    val resolvers = names.map { case (key, cls) => s"""\n$key = "${cls.getName}"""" }.mkString
    val legacyKeys =
      if (mode.legacyKeys) ""
      else """
             |j5ik2o.dynamo-db-journal.legacy-keys-enabled = false
             |j5ik2o.dynamo-db-snapshot.legacy-keys-enabled = false
             |""".stripMargin
    ConfigFactory
      .parseString(separator + resolvers + legacyKeys)
      .withFallback(
        ConfigHelper.config(
          Some("journal-reference"),
          legacyConfigFormat = false,
          legacyJournalMode = false,
          dynamoDBHost = "localhost",
          dynamoDBPort = dynamoDBPort,
          clientVersion = mode.clientVersion,
          clientType = ClientType.Sync.toString,
          softDelete = mode.softDelete,
          headEnabled = mode.headEnabled
        )
      )
  }

  private def system(mode: Mode): ActorSystem = synchronized {
    systems.getOrElse(
      mode, {
        val name = Seq(
          "migration",
          mode.form.toString.toLowerCase,
          if (mode.headEnabled) "head" else "nohead",
          if (mode.softDelete) "soft" else "hard",
          mode.separator.fold("dash")(s => s"sep${s.map(_.toInt).mkString("x")}"),
          if (mode.legacyKeys) "legacy" else "nolegacy",
          mode.clientVersion.replace("-", "")
        ).mkString("-")
        val created = ActorSystem(name, config(mode))
        systems += mode -> created
        created
      }
    )
  }

  private def journalConfig(mode: Mode): JournalPluginConfig =
    JournalPluginConfig.fromConfig(system(mode).settings.config.getConfig("j5ik2o.dynamo-db-journal"))

  private def snapshotConfig(mode: Mode): SnapshotPluginConfig =
    SnapshotPluginConfig.fromConfig(system(mode).settings.config.getConfig("j5ik2o.dynamo-db-snapshot"))

  private var journalContexts: Map[Mode, JournalPluginContext]   = Map.empty
  private var snapshotContexts: Map[Mode, SnapshotPluginContext] = Map.empty

  private def journalKey(mode: Mode, id: String, seq: Long): (String, String) = {
    val ctx = synchronized {
      journalContexts.getOrElse(
        mode, {
          val created = JournalPluginContext(system(mode), journalConfig(mode))
          journalContexts += mode -> created
          created
        }
      )
    }
    val pid = PersistenceId(id)
    (
      ctx.partitionKeyResolver.resolve(pid, SequenceNumber(seq)).asString,
      ctx.sortKeyResolver.resolve(pid, SequenceNumber(seq)).asString
    )
  }

  private def snapshotKey(mode: Mode, id: String, seq: Long): (String, String) = {
    val ctx = synchronized {
      snapshotContexts.getOrElse(
        mode, {
          val created = SnapshotPluginContext(system(mode), snapshotConfig(mode))
          snapshotContexts += mode -> created
          created
        }
      )
    }
    val pid = PersistenceId(id)
    (
      ctx.partitionKeyResolver.resolve(pid, SequenceNumber(seq)).asString,
      ctx.sortKeyResolver.resolve(pid, SequenceNumber(seq)).asString
    )
  }

  // --- the migration -----------------------------------------------------------------------------------------------

  /** Runs the journal and the snapshot tool with the configuration of `mode`, for the given ids only. */
  private def migrate(
      mode: Mode,
      ids: Set[String],
      execute: Boolean,
      reverse: Boolean = false,
      client: V2DynamoDbClient = null,
      settings: MigrationSettings => MigrationSettings = identity,
      snapshots: Boolean = true
  ): (MigrationReport, MigrationReport) = {
    val base = settings(MigrationSettings(execute = execute, persistenceIds = Some(ids)))
    val c    = Option(client).getOrElse(v2Client)
    val j = KeyMigration.run(
      c,
      JournalKeyMigration.table(journalConfig(mode)),
      JournalKeyMigration.plan(journalConfig(mode), reverse),
      base
    )
    // Without snapshots, the snapshot tool scans and moves no row.
    val s = KeyMigration.run(
      if (snapshots) c else v2Client,
      SnapshotKeyMigration.table(snapshotConfig(mode)),
      SnapshotKeyMigration.plan(snapshotConfig(mode), reverse),
      if (snapshots) base else base.copy(persistenceIds = Some(Set.empty))
    )
    (KeyMigration.render(j, "journal") ++ KeyMigration.render(s, "snapshot")).foreach(line => info(line))
    (j, s)
  }

  /** A client that runs `before` ahead of each TransactWriteItems, and fails every request once `down` is set. */
  private def hooked(
      before: Int => Unit = _ => (),
      down: AtomicBoolean = new AtomicBoolean(false)
  ): V2DynamoDbClient = {
    val count = new AtomicInteger()
    Proxy
      .newProxyInstance(
        classOf[V2DynamoDbClient].getClassLoader,
        Array(classOf[V2DynamoDbClient]),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
            if (down.get()) throw SdkClientException.create("the connection is down")
            if (method.getName == "transactWriteItems") before(count.incrementAndGet())
            try method.invoke(v2Client, Option(args).getOrElse(Array.empty[AnyRef]): _*)
            catch { case e: InvocationTargetException => throw e.getCause }
          }
        }
      )
      .asInstanceOf[V2DynamoDbClient]
  }

  // --- the actor ---------------------------------------------------------------------------------------------------

  private def withActor[T](mode: Mode, id: String)(action: (ActorRef, TestProbe, Recovered) => T): T = {
    val sys       = system(mode)
    val probe     = TestProbe()(sys)
    val actor     = sys.actorOf(Props(new Recorder(id, probe.ref)), s"recorder-${id.hashCode.abs}-${System.nanoTime()}")
    val recovered = probe.expectMsgType[Recovered](timeout)
    try action(actor, probe, recovered)
    finally sys.stop(actor)
  }

  private def recover(mode: Mode, id: String): Recovered = withActor(mode, id)((_, _, r) => r)

  private def persist(mode: Mode, id: String, payloads: String*): Either[Throwable, Long] =
    withActor(mode, id) { (actor, probe, _) =>
      actor ! PersistAll(payloads.toVector)
      probe.expectMsgAnyClassOf(timeout, classOf[Persisted], classOf[Failed]) match {
        case Persisted(last) => Right(last)
        case Failed(cause)   => Left(cause)
      }
    }

  private def persistOk(mode: Mode, id: String, payloads: String*): Long =
    persist(mode, id, payloads: _*).fold(cause => fail(s"persist of $id failed: $cause", cause), identity)

  private def command(mode: Mode, id: String, message: Any): Unit =
    withActor(mode, id) { (actor, probe, _) =>
      actor ! message
      probe.expectMsgAnyClassOf(timeout, classOf[Completed], classOf[Failed]) match {
        case Failed(cause) => fail(s"$message for $id failed: $cause", cause)
        case _             => ()
      }
    }

  private def updateEvent(mode: Mode, id: String, seq: Long, payload: String): Unit = {
    val sys   = system(mode)
    val probe = TestProbe()(sys)
    recover(mode, id)
    val journal = Await.result(sys.actorSelection("/system/j5ik2o.dynamo-db-journal").resolveOne(timeout), timeout)
    journal.tell(DynamoDBJournal.InPlaceUpdateEvent(id, seq, payload), probe.ref)
    probe.expectMsgAnyClassOf(timeout, classOf[Done], classOf[Status.Failure]) match {
      case Status.Failure(cause) => fail(s"the update of $id@$seq failed: $cause", cause)
      case _                     => ()
    }
  }

  private def events(mode: Mode, id: String): Vector[(Long, String)] = recover(mode, id).events

  // --- the tables --------------------------------------------------------------------------------------------------

  final case class Row(pkey: String, skey: String, sequenceNr: Long, deleted: Option[Boolean], created: Option[Long])

  private def rows(table: String, id: String): Vector[Row] = {
    // The filter is applied to each page of the scan, so every page is read.
    val items = Vector.newBuilder[java.util.Map[String, AttributeValue]]
    var start = Option.empty[java.util.Map[String, AttributeValue]]
    var more  = true
    while (more) {
      val request = new ScanRequest()
        .withTableName(table)
        .withConsistentRead(true)
        .withFilterExpression("#pid = :pid")
        .withExpressionAttributeNames(Map("#pid" -> "persistence-id").asJava)
        .withExpressionAttributeValues(Map(":pid" -> new AttributeValue().withS(id)).asJava)
      start.foreach(request.setExclusiveStartKey)
      val result = dynamoDBClient.scan(request)
      items ++= result.getItems.asScala
      start = Option(result.getLastEvaluatedKey).filterNot(_.isEmpty)
      more = start.nonEmpty
    }
    items
      .result()
      .map(_.asScala)
      .map(item =>
        Row(
          item("pkey").getS,
          item("skey").getS,
          item("sequence-nr").getN.toLong,
          item.get("deleted").map(_.getBOOL.booleanValue()),
          item.get("created").map(_.getN.toLong)
        )
      )
      .sortBy(r => (r.sequenceNr, r.skey))
  }

  /** Copies the row under `from` to `to`, with `change` applied, and deletes it under `from` unless `keep`. */
  private def copyRow(
      table: String,
      from: (String, String),
      to: (String, String),
      keep: Boolean = false,
      change: java.util.Map[String, AttributeValue] => Unit = _ => ()
  ): Unit = {
    def key(k: (String, String)) =
      Map("pkey" -> new AttributeValue().withS(k._1), "skey" -> new AttributeValue().withS(k._2)).asJava
    val item = dynamoDBClient.getItem(new GetItemRequest().withTableName(table).withKey(key(from))).getItem
    item should not be null
    val copy = new java.util.HashMap[String, AttributeValue](item)
    copy.putAll(key(to))
    change(copy)
    dynamoDBClient.putItem(new PutItemRequest().withTableName(table).withItem(copy))
    if (!keep) dynamoDBClient.deleteItem(table, key(from))
    ()
  }

  private def headItem(id: String): Option[Map[String, AttributeValue]] =
    Option(
      dynamoDBClient
        .getItem(
          new GetItemRequest()
            .withTableName(journalHeadTableName)
            .withKey(Map("persistence-id" -> new AttributeValue().withS(id)).asJava)
            .withConsistentRead(true)
        )
        .getItem
    ).map(_.asScala.toMap)

  // --- the modes ---------------------------------------------------------------------------------------------------

  private val v130      = Mode(form = V130)
  private val v130Head  = Mode(form = V130, headEnabled = true)
  private val plain     = Mode()
  private val plainHard = Mode(softDelete = false)
  private val plainHead = Mode(headEnabled = true)
  private val noLegacy  = Mode(legacyKeys = false)

  /** An id whose key changes: it has two separators. */
  private def changedId(name: String): String = {
    val id = s"${unique(name)}-part-1"
    journalKey(v130, id, 1) should not be journalKey(plain, id, 1)
    snapshotKey(v130, id, 1) should not be snapshotKey(plain, id, 1)
    id
  }

  private def underNewKeys(mode: Mode, id: String): Unit = {
    rows(journalTableName, id).foreach(r => (r.pkey, r.skey) shouldBe journalKey(mode, id, r.sequenceNr))
    rows(snapshotTableName, id).foreach(r => (r.pkey, r.skey) shouldBe snapshotKey(mode, id, r.sequenceNr))
  }

  /** Writes three events and a snapshot at 3 with 1.3.0. */
  private def writtenBy130(id: String, mode: Mode = v130): Unit = {
    persistOk(mode, id, "e1", "e2", "e3")
    command(mode, id, Snap("s3"))
  }

  /** The id works with the new key format: replay, persist, update, soft and hard delete, snapshots. */
  private def worksWith(mode: Mode, id: String): Unit = {
    val recovered = recover(mode, id)
    recovered.snapshot shouldBe Some(3L -> "s3")
    recovered.lastSequenceNr shouldBe 3L
    persistOk(mode, id, "e4") shouldBe 4L
    updateEvent(mode, id, 4, "e4-updated")
    command(mode, id, DeleteTo(1))
    command(mode.copy(softDelete = false), id, DeleteTo(2))
    command(mode, id, Snap("s4"))
    command(mode, id, DeleteSnapshotsTo(3))
    val after = recover(mode, id)
    after.snapshot shouldBe Some(4L -> "s4")
    after.lastSequenceNr shouldBe 4L
    events(mode, id) shouldBe Vector.empty // the snapshot at 4 covers every event
    // a hard delete leaves the row that the soft delete marked, as without the migration
    rows(journalTableName, id).map(_.sequenceNr) shouldBe (if (mode.softDelete) Vector(1L, 2L, 3L, 4L)
                                                           else Vector(2L, 3L, 4L))
    rows(snapshotTableName, id).map(_.sequenceNr) shouldBe Vector(4L)
    underNewKeys(mode, id)
  }

  // --- the tests ---------------------------------------------------------------------------------------------------

  "hard delete before key migration" should {
    for (layout <- Seq("legacy disabled", "issue 831", "old resolver", "both keys")) {
      s"leave one tombstone and allow migration to finish for $layout" in {
        val id     = changedId("TombMigration")
        val writer = if (layout == "old resolver") plain else v130
        val reader = if (layout == "old resolver") v130 else noLegacy
        persistOk(writer, id, "one", "two")
        val stored = journalKey(writer, id, 2)
        val expected = layout match {
          case "issue 831" =>
            val old = (stored._1, "%019d".format(2L))
            copyRow(journalTableName, stored, old)
            old
          case "both keys" =>
            val current = journalKey(plain, id, 2)
            copyRow(journalTableName, stored, current, keep = true)
            current
          case _ => stored
        }
        command(reader.copy(softDelete = false), id, DeleteTo(Long.MaxValue))
        rows(journalTableName, id).map(r => ((r.pkey, r.skey), r.sequenceNr, r.deleted)) shouldBe
        Vector((expected, 2L, Some(true)))
        migrate(plain, Set(id), execute = true)._1.remaining shouldBe empty
        underNewKeys(plain, id)
        val recovered = recover(plain, id)
        recovered.events shouldBe empty
        recovered.lastSequenceNr shouldBe 2L
      }
    }
  }

  "the dry-run" should {

    "list the rows to move per id, the ids that shared keys in 1.3.0, and write nothing" in {
      val changed   = Seq.fill(2)(changedId("Dry"))
      val unchanged = s"${unique("Same")}-1"
      changed.foreach(writtenBy130(_))
      writtenBy130(unchanged)
      val prefix = unique("Shared")
      val pair = Iterator
        .from(0)
        .map(n => s"$prefix-X-$n")
        .take(5000)
        .toVector
        .groupBy(id => journalKey(v130, id, 1))
        .collectFirst { case (_, ids) if ids.size >= 2 => ids.take(2) }
        .get
      persistOk(v130, pair(0), "a1", "a2")
      // Up to 1.2.0, the write of pair(1) replaced event 1 of pair(0) under the key they shared.
      copyRow(
        journalTableName,
        journalKey(v130, pair(0), 1),
        journalKey(v130, pair(1), 1),
        keep = true,
        change = _.put("persistence-id", new AttributeValue().withS(pair(1)))
      )
      val before = (changed :+ unchanged).map(id => rows(journalTableName, id))
      val ids    = (changed :+ unchanged).toSet ++ pair
      val (j, s) = migrate(plain, ids, execute = false)
      j.movesByPersistenceId.toMap shouldBe changed.map(_ -> 3).toMap ++ Map(pair(0) -> 1, pair(1) -> 1)
      s.movesByPersistenceId.toMap shouldBe changed.map(_ -> 1).toMap
      val group = j.sharedKeyGroups.find(_.ids.exists(_.persistenceId == pair(0))).get
      group.ids.map(i => (i.persistenceId, i.missingSequenceNrs, i.firstMissingSequenceNrs)) shouldBe Seq(
        (pair(0), 1L, Seq(1L)),
        (pair(1), 0L, Seq.empty)
      ).sortBy(_._1)
      (changed :+ unchanged).map(id => rows(journalTableName, id)) shouldBe before
    }
  }

  "the migration" should {

    "move the rows of 1.3.0, after which every operation works, also with legacy-keys-enabled = false" in {
      val ids = Seq.fill(3)(changedId("Move"))
      ids.foreach(writtenBy130(_))
      val (dryJ, dryS) = migrate(plain, ids.toSet, execute = false)
      dryJ.candidates should have size 9
      dryS.candidates should have size 3
      val (j, s) = migrate(plain, ids.toSet, execute = true)
      j.moved shouldBe 9
      s.moved shouldBe 3
      j.remaining shouldBe empty
      ids.foreach(underNewKeys(plain, _))
      val (againJ, againS) = migrate(plain, ids.toSet, execute = false)
      againJ.candidates shouldBe empty
      againS.candidates shouldBe empty
      worksWith(plain, ids(0))
      worksWith(plainHard, ids(1))
      worksWith(noLegacy, ids(2))
    }

    "let 'Order-' write once the 1.3.0 row of 'Order--<n>' has moved from its key" in {
      val prefix = unique("Order")
      val x      = s"$prefix-"
      val y = Iterator
        .from(0)
        .map(n => s"$prefix--$n")
        .find(id => journalKey(v130, id, 1) == journalKey(plain, x, 1))
        .get
      persistOk(v130, y, "y1")
      persist(plain, x, "x1") match {
        case Left(_: JournalRowStoreException.KeyConflict) =>
        case other                                         => fail(s"expected a key conflict, got $other")
      }
      val (j, _) = migrate(plain, Set(x, y), execute = true)
      j.moved shouldBe 1
      persistOk(plain, x, "x1") shouldBe 1L
      events(plain, x) shouldBe Vector(1L -> "x1")
      events(plain, y) shouldBe Vector(1L -> "y1")
    }

    "move a row after the row that holds its target key, with the separator '|'" in {
      val pipe130   = v130.copy(separator = Some("|"))
      val pipePlain = plain.copy(separator = Some("|"))
      // 1.3.0 split `QB|<n>` into characters, so its old key is the new key of `Q|B` when the shards are equal.
      val x = "Q|B"
      val y = Iterator
        .from(0)
        .take(100000)
        .map(n => s"QB|$n")
        .find(id => journalKey(pipe130, id, 1) == journalKey(pipePlain, x, 1))
        .get
      persistOk(pipe130, x, "x1")
      persistOk(pipe130, y, "y1")
      val (dry, _) = migrate(pipePlain, Set(x, y), execute = false)
      dry.directMoves shouldBe 1
      dry.orderedMoves shouldBe 1
      val (j, _) = migrate(pipePlain, Set(x, y), execute = true)
      j.moved shouldBe 2
      events(pipePlain, x) shouldBe Vector(1L -> "x1")
      events(pipePlain, y) shouldBe Vector(1L -> "y1")
      persistOk(pipePlain, x, "x2") shouldBe 2L
    }

    "merge an event and a snapshot that are under both keys" in {
      val id = changedId("Both")
      writtenBy130(id)
      // The event 1 under both keys, deleted only under the old key; the snapshot under both keys, newer under the old.
      val created = rows(snapshotTableName, id).flatMap(_.created)
      created should have size 1
      copyRow(journalTableName, journalKey(v130, id, 1), journalKey(plain, id, 1), keep = true)
      copyRow(
        journalTableName,
        journalKey(v130, id, 1),
        journalKey(v130, id, 1),
        keep = true,
        change = _.put("deleted", new AttributeValue().withBOOL(true))
      )
      copyRow(
        snapshotTableName,
        snapshotKey(v130, id, 3),
        snapshotKey(plain, id, 3),
        keep = true,
        change = _.put("created", new AttributeValue().withN("1"))
      )
      val (dryJ, dryS) = migrate(plain, Set(id), execute = false)
      dryJ.duplicates.map(_.sequenceNr) shouldBe Seq(1L)
      dryS.duplicates.map(_.sequenceNr) shouldBe Seq(3L)
      val (j, s) = migrate(plain, Set(id), execute = true)
      j.merged shouldBe 1
      s.merged shouldBe 1
      rows(journalTableName, id).map(r => r.sequenceNr -> r.deleted) shouldBe Vector(
        1L -> Some(true),
        2L -> Some(false),
        3L -> Some(false)
      )
      rows(snapshotTableName, id).map(_.created) shouldBe created.map(Some(_)) // the later save is kept
      underNewKeys(plain, id)
      events(plain, id) shouldBe Vector.empty
      recover(plain, id).snapshot shouldBe Some(3L -> "s3")
    }

    "leave the JournalHead items as they are" in {
      val id = changedId("Head")
      writtenBy130(id, v130Head)
      val head = headItem(id)
      head.map(_("sequence-nr").getN) shouldBe Some("3")
      val (j, _) = migrate(plainHead, Set(id), execute = true)
      j.moved shouldBe 3
      headItem(id) shouldBe head
      val recovered = recover(plainHead, id)
      recovered.lastSequenceNr shouldBe 3L
      persistOk(plainHead, id, "e4") shouldBe 4L
      updateEvent(plainHead, id, 4, "e4-updated")
      command(plainHead.copy(softDelete = false), id, DeleteTo(2))
      rows(journalTableName, id).map(_.sequenceNr) shouldBe Vector(2L, 3L, 4L)
      headItem(id).map(_("sequence-nr").getN) shouldBe Some("4")
      underNewKeys(plainHead, id)
    }

    "move the rows of issue #831, so that deletes reach them, also with the resolvers of 1.3.0 configured" in {
      Seq(plain, Mode(form = Defaults)).foreach { mode =>
        val id = unique("Format831")
        persistOk(mode, id, "e1", "e2")
        command(mode, id, Snap("s2"))
        // the keys that releases up to 1.0.59 wrote for an id without the separator
        copyRow(journalTableName, journalKey(mode, id, 1), (journalKey(mode, id, 1)._1, "%019d".format(1L)))
        copyRow(snapshotTableName, snapshotKey(mode, id, 2), (snapshotKey(mode, id, 2)._1, "%019d".format(2L)))
        val changed = changedId("Changed831")
        writtenBy130(changed)
        val (j, s) = migrate(mode, Set(id, changed), execute = true)
        if (mode.form == Defaults) {
          // only the rows of #831 move; the rows of 1.3.0 are under the keys of the configured resolvers
          j.moved shouldBe 1
          s.moved shouldBe 1
        } else {
          j.moved shouldBe 4
          s.moved shouldBe 2
        }
        underNewKeys(mode, id)
        command(mode.copy(softDelete = false), id, DeleteTo(2))
        command(mode, id, DeleteSnapshotsTo(2))
        rows(journalTableName, id).map(r => r.sequenceNr -> r.deleted) shouldBe Vector(2L -> Some(true))
        rows(snapshotTableName, id) shouldBe empty
      }
    }

    "end with the same rows when it stops part way and runs again, or a response is lost" in {
      val ids = Seq.fill(2)(changedId("Stop"))
      ids.foreach(writtenBy130(_))
      val down = new AtomicBoolean(false)
      val c    = hooked(before = index => if (index == 3) down.set(true), down = down)
      val (stopped, _) = migrate(
        plain,
        ids.toSet,
        execute = true,
        client = c,
        settings = _.copy(parallelism = 1, maxAttempts = 2),
        snapshots = false
      )
      stopped.moved shouldBe 3 // the third transaction is sent before the connection goes down
      stopped.remaining should have size 3
      ids.foreach(id => rows(journalTableName, id).map(_.sequenceNr) shouldBe Vector(1L, 2L, 3L))
      // the application works in between
      events(plain, ids(0)) shouldBe Vector.empty
      recover(plain, ids(0)).lastSequenceNr shouldBe 3L
      val lost       = new AtomicInteger()
      val lostTables = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
      val lossy = Proxy
        .newProxyInstance(
          classOf[V2DynamoDbClient].getClassLoader,
          Array(classOf[V2DynamoDbClient]),
          new InvocationHandler {
            override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
              val result =
                try method.invoke(v2Client, Option(args).getOrElse(Array.empty[AnyRef]): _*)
                catch { case e: InvocationTargetException => throw e.getCause }
              args.headOption.foreach {
                case r: software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
                    if lost.incrementAndGet() % 2 == 1 =>
                  r.transactItems().asScala.flatMap(i => Option(i.put())).foreach(put =>
                      lostTables.add(put.tableName())
                    )
                  throw SdkClientException.create("the response was lost")
                case _ =>
              }
              result
            }
          }
        )
        .asInstanceOf[V2DynamoDbClient]
      val (j, s) = migrate(plain, ids.toSet, execute = true, client = lossy)
      j.remaining shouldBe empty
      s.remaining shouldBe empty
      lostTables.asScala shouldBe Set(journalTableName, snapshotTableName)
      ids.foreach { id =>
        rows(journalTableName, id).map(_.sequenceNr) shouldBe Vector(1L, 2L, 3L)
        rows(snapshotTableName, id).map(_.sequenceNr) shouldBe Vector(3L)
        underNewKeys(plain, id)
      }
      worksWith(plain, ids(1))
    }

    "move the rows as another writer left them (the tool's conditions; the contract is that writers are stopped)" in {
      val id = changedId("Concurrent")
      writtenBy130(id)
      val done = new AtomicBoolean(false)
      // Before the first move, the application persists, soft deletes event 1, updates event 2, and hard deletes
      // nothing yet; after the migration, it hard deletes event 2.
      val c = hooked(before =
        _ =>
          if (done.compareAndSet(false, true)) {
            persistOk(plain, id, "e4")
            command(plain, id, DeleteTo(1))
            updateEvent(plain, id, 2, "e2-updated")
          }
      )
      val (j, _) = migrate(plain, Set(id), execute = true, client = c, settings = _.copy(parallelism = 1))
      j.remaining shouldBe empty
      underNewKeys(plain, id)
      rows(journalTableName, id).map(r => r.sequenceNr -> r.deleted) shouldBe Vector(
        1L -> Some(true),
        2L -> Some(false),
        3L -> Some(false),
        4L -> Some(false)
      )
      val recovered = recover(plain, id)
      recovered.lastSequenceNr shouldBe 4L
      events(plain, id) shouldBe Vector(4L -> "e4")
      recover(plain, id).snapshot shouldBe Some(3L -> "s3")
      // without the snapshot, the replay shows that the update of event 2 moved with the row
      command(plain, id, DeleteSnapshotsTo(3))
      events(plain, id) shouldBe Vector(2L -> "e2-updated", 3L -> "e3", 4L -> "e4")
    }
  }

  "a rolling update from 1.3.0" should {

    "keep the events of both nodes in the replay, fail the ids whose new key holds an old row, and need a migration" in {
      val id = changedId("Rolling")
      persistOk(v130, id, "e1", "e2")
      persistOk(plain, id, "e3")
      persistOk(v130, id, "e4")
      events(v130, id).map(_._1) shouldBe Vector(1L, 2L, 3L, 4L)
      events(plain, id).map(_._1) shouldBe Vector(1L, 2L, 3L, 4L)
      // a node using the 1.3.0 resolvers tombstones the row under the key returned by the index
      command(v130.copy(softDelete = false), id, DeleteTo(3))
      events(plain, id).map(_._1) shouldBe Vector(4L)
      // repeating the delete on a new node preserves the watermark
      command(plainHard, id, DeleteTo(3))
      events(plain, id).map(_._1) shouldBe Vector(4L)
      // after the migration, the rows that the 1.3.0 node wrote are under the new keys too
      migrate(plain, Set(id), execute = true)._1.moved shouldBe 1
      underNewKeys(plain, id)
    }
  }

  "--reverse" should {

    "move the rows back for 1.3.0, and list the rows that 1.3.0 cannot hold" in {
      val ids = Seq.fill(2)(changedId("Reverse"))
      ids.foreach(writtenBy130(_))
      migrate(plain, ids.toSet, execute = true)
      persistOk(plain, ids(0), "e4")
      // `Order-` has no key in 1.3.0; two ids that share a 1.3.0 key cannot both go back.
      val trailing = s"${unique("Order")}-"
      persistOk(plain, trailing, "t1")
      val prefix = unique("Pair")
      val pair = Iterator
        .from(0)
        .map(n => s"$prefix-X-$n")
        .take(5000)
        .toVector
        .groupBy(id => journalKey(v130, id, 1))
        .collectFirst { case (_, group) if group.size >= 2 => group.take(2) }
        .get
      pair.foreach(persistOk(plain, _, "p1"))
      val all       = ids.toSet + trailing ++ pair
      val (dryJ, _) = migrate(plain, all, execute = false, reverse = true)
      dryJ.unmovable.map(_.persistenceId) shouldBe Seq(trailing)
      dryJ.blocked.map(_.candidate.persistenceId) should have size 1
      val (j, s) = migrate(plain, all, execute = true, reverse = true)
      j.moved shouldBe 7 + 1 // the events of ids, and one of the pair
      j.remaining.map(_._1.persistenceId) should have size 1
      s.moved shouldBe 2
      // the rows that 1.3.0 cannot hold make the run incomplete (review of #1025, round 3)
      j.unmovable.map(_.persistenceId) shouldBe Seq(trailing)
      j.incomplete shouldBe true
      // the pair shares its keys of 1.3.0, so --reverse --verify does not match (review of #1025, G2)
      val reversed =
        JournalKeyMigration.verify(Seq("--verify", "--reverse", "--verify-timeout", "5"), config(plain), _ => ())
      reversed.sharedKeyGroups.exists(group => pair.forall(group.contains)) shouldBe true
      reversed.verified shouldBe false
      ids.foreach { id =>
        rows(journalTableName, id).foreach(r => (r.pkey, r.skey) shouldBe journalKey(v130, id, r.sequenceNr))
      }
      // 1.3.0 replays, updates, deletes, and loads the snapshot
      val id = ids(0)
      recover(v130, id).snapshot shouldBe Some(3L -> "s3")
      events(v130, id) shouldBe Vector(4L -> "e4")
      updateEvent(v130, id, 4, "e4-updated")
      command(v130.copy(softDelete = false), id, DeleteTo(2))
      command(v130, id, DeleteTo(3))
      command(v130, id, DeleteSnapshotAt(3))
      rows(journalTableName, id).map(r => r.sequenceNr -> r.deleted) shouldBe Vector(
        2L -> Some(true),
        3L -> Some(true),
        4L -> Some(false)
      )
      events(v130, id) shouldBe Vector(4L -> "e4-updated")
      recover(v130, id).snapshot shouldBe None
    }
  }

  // The regressions of the fixes before 1.4.0 (docs/design/key-migration-fix-before-1.4.0.md). Each fails on the code
  // of main (a5d28a3d / edfce815) and passes after the fix.
  "the fixes before 1.4.0" should {

    "give the shared key of 1.3.0 to the same id after a --reverse run that gave up on it, as one uninterrupted run does (C-F1)" in {
      // Two ids that share their keys of 1.3.0, written under the new keys.
      val prefix = unique("Gave")
      val pair = Iterator
        .from(0)
        .map(n => s"$prefix-X-$n")
        .take(5000)
        .toVector
        .groupBy(id => journalKey(v130, id, 1))
        .collectFirst { case (_, group) if group.size >= 2 => group.take(2) }
        .get
      pair.foreach(persistOk(plain, _, "p1"))
      // The winner is the id with the smaller stored key; the dry-run names it.
      val winner   = pair.minBy(id => journalKey(plain, id, 1))
      val loser    = pair.filterNot(_ == winner).head
      val (dry, _) = migrate(plain, pair.toSet, execute = false, reverse = true, snapshots = false)
      dry.blocked.map(b => (b.candidate.persistenceId, b.occupantPersistenceId)) shouldBe Seq(loser -> winner)
      // Run 1: the moves of the winner fail without writing (throttling) until the tool gives up on it.
      val failing = Proxy
        .newProxyInstance(
          classOf[V2DynamoDbClient].getClassLoader,
          Array(classOf[V2DynamoDbClient]),
          new InvocationHandler {
            override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
              args.headOption.foreach {
                case r: software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest
                    if r
                      .transactItems().asScala.exists(i =>
                        Option(i.put()).exists(_.item().get("persistence-id").s() == winner)
                      ) =>
                  throw SdkClientException.create("throttled")
                case _ =>
              }
              try method.invoke(v2Client, Option(args).getOrElse(Array.empty[AnyRef]): _*)
              catch { case e: InvocationTargetException => throw e.getCause }
            }
          }
        )
        .asInstanceOf[V2DynamoDbClient]
      val (first, _) = migrate(
        plain,
        pair.toSet,
        execute = true,
        reverse = true,
        client = failing,
        settings = _.copy(maxAttempts = 2),
        snapshots = false
      )
      first.incomplete shouldBe true
      // The loser stays under its new key: the shared key of 1.3.0 is kept for the winner.
      rows(journalTableName, loser).map(r => (r.pkey, r.skey)) shouldBe Vector(journalKey(plain, loser, 1))
      rows(journalTableName, winner).map(r => (r.pkey, r.skey)) shouldBe Vector(journalKey(plain, winner, 1))
      // Run 2, without faults: the winner goes back, the loser is listed, as in one uninterrupted run.
      val (second, _) = migrate(plain, pair.toSet, execute = true, reverse = true, snapshots = false)
      second.remaining.map(_._1.persistenceId) shouldBe Seq(loser)
      rows(journalTableName, winner).map(r => (r.pkey, r.skey)) shouldBe Vector(journalKey(v130, winner, 1))
      rows(journalTableName, loser).map(r => (r.pkey, r.skey)) shouldBe Vector(journalKey(plain, loser, 1))
    }

    "warn at the start that the tool bypasses DAX, that the JournalHead is disabled, and that it cannot check the stopped writers (C-F2)" in {
      val id = changedId("Warn")
      writtenBy130(id)
      Seq(ClientVersion.V1Dax, ClientVersion.V2Dax).foreach { version =>
        withClue(s"client-version $version: ") {
          // ConfigHelper sets the client-version of the journal and the state plugin; the snapshot plugin gets it here.
          val dax = ConfigFactory
            .parseString(s"""j5ik2o.dynamo-db-snapshot.dynamo-db-client.client-version = "$version"""")
            .withFallback(config(plain.copy(clientVersion = version.toString)))
          val journal = scala.collection.mutable.ArrayBuffer.empty[String]
          val snap    = scala.collection.mutable.ArrayBuffer.empty[String]
          JournalKeyMigration.run(Seq("--persistence-id", id), dax, journal += _)
          SnapshotKeyMigration.run(Seq("--persistence-id", id), dax, snap += _)
          journal.exists(_.contains("without DAX")) shouldBe true
          snap.exists(_.contains("without DAX")) shouldBe true
          val verified = scala.collection.mutable.ArrayBuffer.empty[String]
          JournalKeyMigration.verify(Seq("--verify", "--verify-timeout", "1"), dax, verified += _)
          verified.exists(_.contains("without DAX")) shouldBe true
          val snapVerified = scala.collection.mutable.ArrayBuffer.empty[String]
          SnapshotKeyMigration.verify(Seq("--verify", "--verify-timeout", "1"), dax, snapVerified += _)
          snapVerified.exists(_.contains("without DAX")) shouldBe true
        }
      }
      // DAX selected through j5ik2o.dynamo-db-defaults alone, in a configuration that is not resolved yet: the client
      // of each plugin takes it from reference.conf (R5).
      val defaultsOnly = ConfigFactory
        .parseString("""j5ik2o.dynamo-db-defaults.dynamo-db-client.client-version = "v2-dax"""")
        .withFallback(
          config(plain)
            .withoutPath("j5ik2o.dynamo-db-journal.dynamo-db-client.client-version")
            .withoutPath("j5ik2o.dynamo-db-snapshot.dynamo-db-client.client-version")
        )
        .withFallback(ConfigFactory.parseResourcesAnySyntax("reference"))
      val journalDefaults = scala.collection.mutable.ArrayBuffer.empty[String]
      val snapDefaults    = scala.collection.mutable.ArrayBuffer.empty[String]
      JournalKeyMigration.run(Seq("--persistence-id", id), defaultsOnly, journalDefaults += _)
      SnapshotKeyMigration.run(Seq("--persistence-id", id), defaultsOnly, snapDefaults += _)
      journalDefaults.exists(_.contains("client-version is v2-dax")) shouldBe true
      snapDefaults.exists(_.contains("client-version is v2-dax")) shouldBe true
      // plain has the JournalHead disabled, the default
      val lines = scala.collection.mutable.ArrayBuffer.empty[String]
      JournalKeyMigration.run(Seq("--persistence-id", id), config(plain), lines += _)
      // From #1026 the write that follows a lower highest sequence number fails, so the warning no longer says that it
      // overwrites a moved event; a node of 1.4.0 or earlier still does (customize.md, "Stop the application before
      // you move the rows").
      lines should contain(
        "warning: the JournalHead is disabled; an actor that recovers while the index lags can take a lower highest " +
        "sequence number and miss events in its replay. From 1.5.0 its next write fails and the actor stops; a node " +
        "of 1.4.0 or earlier replaces a moved event with it. Keep the application stopped until --verify matches " +
        "twice, some minutes apart; two matches make a lag less likely and do not prove that there is none"
      )
      lines.exists(_.contains("overwrite a moved event")) shouldBe false
      lines.exists(_.contains("without DAX")) shouldBe false
      val executed = scala.collection.mutable.ArrayBuffer.empty[String]
      JournalKeyMigration.run(
        Seq("--execute", "--writers-stopped", "--persistence-id", id),
        config(plain),
        executed += _
      )
      executed.exists(_.contains("cannot check that the writers are stopped")) shouldBe true
      val snapExecuted = scala.collection.mutable.ArrayBuffer.empty[String]
      SnapshotKeyMigration.run(
        Seq("--execute", "--writers-stopped", "--persistence-id", id),
        config(plain),
        snapExecuted += _
      )
      snapExecuted.exists(_.contains("cannot check that the writers are stopped")) shouldBe true
      snapExecuted.exists(_.contains("JournalHead")) shouldBe false
      val withHead = scala.collection.mutable.ArrayBuffer.empty[String]
      JournalKeyMigration.run(Seq("--persistence-id", id), config(plain.copy(headEnabled = true)), withHead += _)
      withHead.exists(_.contains("JournalHead is disabled")) shouldBe false
    }
  }

  "the command line" should {

    "run a dry-run by default and move the rows with --execute, for the journal and the snapshot store" in {
      val id = changedId("Cli")
      writtenBy130(id)
      writtenBy130(changedId("CliOther")) // not selected, so not moved
      val lines = scala.collection.mutable.ArrayBuffer.empty[String]
      val args  = Seq("--persistence-id", id, "--max-rate", "100", "--segments", "2", "--progress")
      JournalKeyMigration.run(args, config(plain), lines += _).candidates should have size 3
      SnapshotKeyMigration.run(args, config(plain), lines += _).candidates should have size 1
      lines.filter(_.contains("key migration (forward)")).foreach(_ should startWith("[dry-run] "))
      rows(journalTableName, id).map(r => (r.pkey, r.skey)) shouldBe (1L to 3L).map(journalKey(v130, id, _))
      lines.exists(_.contains("is safe")) shouldBe false // only --verify says it
      the[IllegalArgumentException] thrownBy JournalKeyMigration.run(
        "--execute" +: args,
        config(plain),
        _ => ()
      ) should have message MigrationOptions.writersStoppedRequired
      val execute = Seq("--execute", "--writers-stopped") ++ args
      JournalKeyMigration.run(execute, config(plain), lines += _).moved shouldBe 3
      SnapshotKeyMigration.run(execute, config(plain), lines += _).moved shouldBe 1
      lines.count(_.contains("run --verify, without --persistence-id")) should be >= 4
      lines.exists(_.contains("complete")) shouldBe false
      underNewKeys(plain, id)
      JournalKeyMigration.run(args, config(plain), lines += _).candidates shouldBe empty
      // --verify reads the whole table, where `CliOther` still has rows of 1.3.0, so it does not pass.
      val verified = JournalKeyMigration.verify(Seq("--verify", "--verify-timeout", "5"), config(plain), lines += _)
      verified.toMove should be >= 3L
      verified.verified shouldBe false
      lines.exists(_.contains("[verify] not matched")) shouldBe true
      lines.exists(_.contains("default format locale")) shouldBe true
      lines.exists(_.contains("is safe")) shouldBe false
      an[IllegalArgumentException] should be thrownBy JournalKeyMigration.verify(
        Seq("--verify", "--persistence-id", id),
        config(plain),
        _ => ()
      )
      lines.foreach(line => info(line))
      an[IllegalArgumentException] should be thrownBy JournalKeyMigration.run(Seq("--bogus"), config(plain), _ => ())
      an[IllegalArgumentException] should be thrownBy JournalKeyMigration.run(Seq("--max-rate"), config(plain), _ => ())
      an[IllegalArgumentException] should be thrownBy JournalKeyMigration.run(
        Seq("--parallelism", "0"),
        config(plain),
        _ => ()
      )
    }
  }

  "the command line with a v1, v1-dax, or v2-dax configuration" should {

    "connect with the plain v2 client" in {
      val id = changedId("Clients")
      writtenBy130(id)
      Seq(ClientVersion.V1, ClientVersion.V1Dax, ClientVersion.V2Dax).foreach { version =>
        val mode = plain.copy(clientVersion = version.toString)
        withClue(s"client-version $version: ") {
          JournalKeyMigration.run(Seq("--persistence-id", id), config(mode), _ => ()).candidates should have size 3
          SnapshotKeyMigration.run(Seq("--persistence-id", id), config(mode), _ => ()).candidates should have size 1
        }
      }
    }
  }

  "the cost" should {

    /** Writes `rows` rows of 1.3.0 with BatchWriteItem: half of them of ids whose key changes, ten events per id. */
    def load(rows: Int, prefix: String): Set[String] = {
      val ids = (0 until rows / 10).map(n => if (n % 2 == 0) s"$prefix-$n-x" else s"$prefix$n-x").toVector
      val jc  = journalConfig(v130)
      val items = for {
        id <- ids
        seq <- 1L to 10L
      } yield {
        val key = (BeforeKeyFix.partitionKey(id, "-", jc.shardCount), BeforeKeyFix.sortKey(id, seq, "-"))
        Map(
          "pkey"           -> V2AttributeValue.builder().s(key._1).build(),
          "skey"           -> V2AttributeValue.builder().s(key._2).build(),
          "persistence-id" -> V2AttributeValue.builder().s(id).build(),
          "sequence-nr"    -> V2AttributeValue.builder().n(seq.toString).build(),
          "deleted"        -> V2AttributeValue.builder().bool(false).build(),
          "ordering"       -> V2AttributeValue.builder().n(seq.toString).build(),
          "message"        -> V2AttributeValue.builder().b(SdkBytes.fromByteArray(Array.fill(200)(1.toByte))).build()
        ).asJava
      }
      implicit val ec: ExecutionContext = ExecutionContext.global
      Await.result(
        Future.traverse(items.grouped(25).toVector) { batch =>
          Future {
            var pending: java.util.Map[String, java.util.List[WriteRequest]] = Map(
              jc.tableName -> batch
                .map(i => WriteRequest.builder().putRequest(PutRequest.builder().item(i).build()).build()).asJava
            ).asJava
            var attempts = 0
            while (!pending.isEmpty) {
              attempts += 1
              if (attempts > 20) throw new IllegalStateException(s"the rows were not written: $pending")
              pending = v2Client
                .batchWriteItem(BatchWriteItemRequest.builder().requestItems(pending).build()).unprocessedItems()
              if (!pending.isEmpty) Thread.sleep(50L * attempts)
            }
          }
        },
        30.minutes
      )
      ids.toSet
    }

    /** The ids that `load` wrote whose key changes: they have two separators. */
    def changed(ids: Set[String]): Set[String] = ids.filter(_.count(_ == '-') == 2)

    "be measured for a table of KEY_MIGRATION_ROWS rows (200 by default)" in {
      val count  = sys.env.get("KEY_MIGRATION_ROWS").map(_.toInt).getOrElse(200)
      val prefix = unique("Perf")
      val ids    = load(count, prefix)
      def measure(execute: Boolean): MigrationReport =
        KeyMigration.run(
          v2Client,
          JournalKeyMigration.table(journalConfig(plain)),
          JournalKeyMigration.plan(journalConfig(plain), reverse = false),
          MigrationSettings(
            execute = execute,
            parallelism = sys.env.get("KEY_MIGRATION_PARALLELISM").map(_.toInt).getOrElse(4),
            persistenceIds = Some(ids)
          )
        )
      val dry  = measure(execute = false)
      val exec = measure(execute = true)
      val done = measure(execute = false)
      val verify = com.github.j5ik2o.pekko.persistence.dynamodb.migration.KeyVerification.run(
        v2Client,
        JournalKeyMigration.table(journalConfig(plain)),
        journalConfig(plain).getJournalRowsIndexName,
        JournalKeyMigration.plan(journalConfig(plain), reverse = false),
        com.github.j5ik2o.pekko.persistence.dynamodb.migration.VerifySettings(timeout = 10.seconds)
      )
      info(
        s"rows=$count verify (the whole table): scanned=${verify.scannedRows} ids=${verify.persistenceIds} " +
        s"to-move=${verify.toMove} index-mismatch=${verify.indexMismatch.size} elapsed=${verify.elapsedMillis}ms " +
        s"requests=${verify.usage.requests} capacity=${verify.usage.capacityUnits}"
      )
      Seq("dry-run" -> dry, "execute" -> exec, "dry-run after" -> done).foreach { case (label, r) =>
        info(
          s"rows=$count $label: scanned=${r.scannedRows} to-move=${r.candidates.size} moved=${r.moved} " +
          s"elapsed=${r.elapsedMillis}ms requests=${r.usage.requests} capacity=${r.usage.capacityUnits}"
        )
      }
      val expected = changed(ids).size * 10
      dry.candidates should have size expected.toLong
      exec.moved shouldBe expected.toLong
      done.candidates shouldBe empty
    }
  }
}
