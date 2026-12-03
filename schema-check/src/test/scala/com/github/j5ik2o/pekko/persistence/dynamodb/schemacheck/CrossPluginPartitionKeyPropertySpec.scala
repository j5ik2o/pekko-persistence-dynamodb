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
package com.github.j5ik2o.pekko.persistence.dynamodb.schemacheck

import com.github.j5ik2o.pekko.persistence.dynamodb.config.CommonConfigParser
import com.github.j5ik2o.pekko.persistence.dynamodb.journal
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.{
  JournalColumnsDefConfig,
  JournalHeadConfig,
  JournalPluginConfig,
  QueueOverflowStrategy
}
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, SequenceNumber }
import com.github.j5ik2o.pekko.persistence.dynamodb.snapshot
import com.github.j5ik2o.pekko.persistence.dynamodb.snapshot.config.{ SnapshotColumnsDefConfig, SnapshotPluginConfig }
import com.github.j5ik2o.pekko.persistence.dynamodb.state
import com.github.j5ik2o.pekko.persistence.dynamodb.state.config.{ StateColumnsDefConfig, StatePluginConfig }
import com.typesafe.config.{ Config, ConfigFactory, ConfigValueFactory }
import org.apache.pekko.actor.ActorSystem
import org.scalacheck.Gen
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import scala.concurrent.Await
import scala.concurrent.duration._

final class CrossPluginDummyJournalRowWriteDriverFactory extends journal.JournalRowWriteDriverFactory {
  override def create: journal.dao.JournalRowWriteDriver = null
}

final class CrossPluginPartitionKeyPropertySpec
    extends AnyFreeSpec
    with Matchers
    with ScalaCheckPropertyChecks
    with BeforeAndAfterAll {

  override implicit val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 100)

  private lazy val system: ActorSystem = ActorSystem("cross-plugin-partition-key-spec")

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 10.seconds)
    super.afterAll()
  }

  private val separators: Seq[String] =
    Seq("", "-", "|", ".", "+", "*", "?", "(", ")", "[", "]", "{", "}", "\\", "$", "^", "::", "-+", "a.")

  private def persistenceIdGen(separator: String): Gen[PersistenceId] = {
    val sepToken = if (separator.isEmpty) "-" else separator
    val atomGen = Gen.oneOf(
      Gen.const(""),
      Gen.const("order"),
      Gen.const("account"),
      Gen.const("1"),
      Gen.const("é"),
      Gen.const("#h1#"),
      Gen.const(sepToken),
      Gen.chooseNum(1, 6).flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))
    )
    for {
      parts <- Gen.chooseNum(1, 5).flatMap(n => Gen.listOfN(n, atomGen))
      raw = parts.mkString
      if raw.nonEmpty && raw.length <= 2048
    } yield PersistenceId(raw)
  }

  private def buildJournalConfig(cfg: Config, shardCount: Int): JournalPluginConfig = {
    val backoffs     = CommonConfigParser.backoffs(cfg)
    val reporters    = CommonConfigParser.reporters(cfg)
    val clientConfig = CommonConfigParser.dynamoDbClientConfig(cfg, legacyConfigFormat = false)
    JournalPluginConfig(
      legacyConfigFormat = false,
      sourceConfig = cfg,
      plugInLifecycleHandlerFactoryClassName = cfg.getString("plug-in-lifecycle-handler-factory-class-name"),
      plugInLifecycleHandlerClassName = cfg.getString("plug-in-lifecycle-handler-class-name"),
      v1AsyncClientFactoryClassName = cfg.getString("v1-async-client-factory-class-name"),
      v1SyncClientFactoryClassName = cfg.getString("v1-sync-client-factory-class-name"),
      v1DaxAsyncClientFactoryClassName = cfg.getString("v1-dax-async-client-factory-class-name"),
      v1DaxSyncClientFactoryClassName = cfg.getString("v1-dax-sync-client-factory-class-name"),
      v2AsyncClientFactoryClassName = cfg.getString("v2-async-client-factory-class-name"),
      v2SyncClientFactoryClassName = cfg.getString("v2-sync-client-factory-class-name"),
      v2DaxAsyncClientFactoryClassName = cfg.getString("v2-dax-async-client-factory-class-name"),
      v2DaxSyncClientFactoryClassName = cfg.getString("v2-dax-sync-client-factory-class-name"),
      v1JournalRowWriteDriverFactoryClassName = classOf[CrossPluginDummyJournalRowWriteDriverFactory].getName,
      v1DaxJournalRowWriteDriverFactoryClassName = classOf[CrossPluginDummyJournalRowWriteDriverFactory].getName,
      v2JournalRowWriteDriverFactoryClassName = classOf[CrossPluginDummyJournalRowWriteDriverFactory].getName,
      v2DaxJournalRowWriteDriverFactoryClassName = classOf[CrossPluginDummyJournalRowWriteDriverFactory].getName,
      tableName = cfg.getString("table-name"),
      headConfig = JournalHeadConfig.fromConfig(cfg.getConfig("head")),
      columnsDefConfig = JournalColumnsDefConfig.fromConfig(cfg.getConfig("columns-def")),
      getJournalRowsIndexName = cfg.getString("get-journal-rows-index-name"),
      tagSeparator = cfg.getString("tag-separator"),
      partitionKeyResolverClassName = classOf[journal.PartitionKeyResolver.PlainTextPersistenceIdBased].getName,
      sortKeyResolverClassName = classOf[journal.SortKeyResolver.PlainTextPersistenceIdWithSeqNr].getName,
      partitionKeyResolverProviderClassName = classOf[journal.PartitionKeyResolverProvider.Default].getName,
      sortKeyResolverProviderClassName = classOf[journal.SortKeyResolverProvider.Default].getName,
      shardCount = shardCount,
      consistentRead = false,
      queueEnable = false,
      queueBufferSize = 1,
      queueOverflowStrategy = QueueOverflowStrategy.Fail,
      queueParallelism = 1,
      writeParallelism = 1,
      writeBackoffConfig = backoffs.write,
      queryBatchSize = 1,
      replayBatchSize = 1,
      replayBatchRefreshInterval = None,
      readBackoffConfig = backoffs.read,
      softDeleted = true,
      metricsReporterProviderClassName = reporters.metricsReporterProviderClassName,
      metricsReporterClassName = reporters.metricsReporterClassName,
      traceReporterProviderClassName = reporters.traceReporterProviderClassName,
      traceReporterClassName = reporters.traceReporterClassName,
      clientConfig = clientConfig,
      journalRowDriverWrapperClassName = None
    )
  }

  private def buildSnapshotConfig(cfg: Config, shardCount: Int): SnapshotPluginConfig = {
    val backoffs     = CommonConfigParser.backoffs(cfg)
    val reporters    = CommonConfigParser.reporters(cfg)
    val clientConfig = CommonConfigParser.dynamoDbClientConfig(cfg, legacyConfigFormat = false)
    SnapshotPluginConfig(
      sourceConfig = cfg,
      plugInLifecycleHandlerFactoryClassName = cfg.getString("plug-in-lifecycle-handler-factory-class-name"),
      plugInLifecycleHandlerClassName = cfg.getString("plug-in-lifecycle-handler-class-name"),
      v1AsyncClientFactoryClassName = cfg.getString("v1-async-client-factory-class-name"),
      v1SyncClientFactoryClassName = cfg.getString("v1-sync-client-factory-class-name"),
      v1DaxAsyncClientFactoryClassName = cfg.getString("v1-dax-async-client-factory-class-name"),
      v1DaxSyncClientFactoryClassName = cfg.getString("v1-dax-sync-client-factory-class-name"),
      v2AsyncClientFactoryClassName = cfg.getString("v2-async-client-factory-class-name"),
      v2SyncClientFactoryClassName = cfg.getString("v2-sync-client-factory-class-name"),
      v2DaxAsyncClientFactoryClassName = cfg.getString("v2-dax-async-client-factory-class-name"),
      v2DaxSyncClientFactoryClassName = cfg.getString("v2-dax-sync-client-factory-class-name"),
      legacyConfigFormat = false,
      legacyTableFormat = false,
      tableName = cfg.getString("table-name"),
      columnsDefConfig = SnapshotColumnsDefConfig.fromConfig(cfg.getConfig("columns-def")),
      getSnapshotRowsIndexName = cfg.getString("get-snapshot-rows-index-name"),
      consistentRead = false,
      partitionKeyResolverClassName = classOf[snapshot.PartitionKeyResolver.PlainTextPersistenceIdBased].getName,
      sortKeyResolverClassName = classOf[snapshot.SortKeyResolver.PlainTextPersistenceIdWithSeqNr].getName,
      partitionKeyResolverProviderClassName = classOf[snapshot.PartitionKeyResolverProvider.Default].getName,
      sortKeyResolverProviderClassName = classOf[snapshot.SortKeyResolverProvider.Default].getName,
      shardCount = shardCount,
      metricsReporterProviderClassName = reporters.metricsReporterProviderClassName,
      metricsReporterClassName = reporters.metricsReporterClassName,
      traceReporterProviderClassName = reporters.traceReporterProviderClassName,
      traceReporterClassName = reporters.traceReporterClassName,
      writeBackoffConfig = backoffs.write,
      readBackoffConfig = backoffs.read,
      clientConfig = clientConfig
    )
  }

  private def buildStateConfig(cfg: Config, shardCount: Int): StatePluginConfig = {
    val backoffs     = CommonConfigParser.backoffs(cfg)
    val reporters    = CommonConfigParser.reporters(cfg)
    val clientConfig = CommonConfigParser.dynamoDbClientConfig(cfg, legacyConfigFormat = false)
    StatePluginConfig(
      sourceConfig = cfg,
      plugInLifecycleHandlerFactoryClassName = cfg.getString("plug-in-lifecycle-handler-factory-class-name"),
      plugInLifecycleHandlerClassName = cfg.getString("plug-in-lifecycle-handler-class-name"),
      v1AsyncClientFactoryClassName = cfg.getString("v1-async-client-factory-class-name"),
      v1SyncClientFactoryClassName = cfg.getString("v1-sync-client-factory-class-name"),
      v1DaxAsyncClientFactoryClassName = cfg.getString("v1-dax-async-client-factory-class-name"),
      v1DaxSyncClientFactoryClassName = cfg.getString("v1-dax-sync-client-factory-class-name"),
      v2AsyncClientFactoryClassName = cfg.getString("v2-async-client-factory-class-name"),
      v2SyncClientFactoryClassName = cfg.getString("v2-sync-client-factory-class-name"),
      v2DaxAsyncClientFactoryClassName = cfg.getString("v2-dax-async-client-factory-class-name"),
      v2DaxSyncClientFactoryClassName = cfg.getString("v2-dax-sync-client-factory-class-name"),
      tableName = cfg.getString("table-name"),
      columnsDefConfig = StateColumnsDefConfig.fromConfig(cfg.getConfig("columns-def")),
      tableNameResolverClassName = classOf[state.TableNameResolver.PlainTextPrefix].getName,
      tableNameResolverProviderClassName = classOf[state.TableNameResolverProvider.Default].getName,
      tagSeparator = cfg.getString("tag-separator"),
      consistentRead = false,
      shardCount = shardCount,
      partitionKeyResolverClassName = classOf[state.PartitionKeyResolver.PlainTextPersistenceIdBased].getName,
      partitionKeyResolverProviderClassName = classOf[state.PartitionKeyResolverProvider.Default].getName,
      sortKeyResolverClassName = classOf[state.SortKeyResolver.PersistenceIdBased].getName,
      sortKeyResolverProviderClassName = classOf[state.SortKeyResolverProvider.Default].getName,
      metricsReporterProviderClassName = reporters.metricsReporterProviderClassName,
      metricsReporterClassName = reporters.metricsReporterClassName,
      traceReporterProviderClassName = reporters.traceReporterProviderClassName,
      traceReporterClassName = reporters.traceReporterClassName,
      writeBackoffConfig = backoffs.write,
      readBackoffConfig = backoffs.read,
      clientConfig = clientConfig
    )
  }

  "Physical key constructors preserve legal strings and reject invalid UTF-8 byte lengths" in {
    def check(maxBytes: Int)(construct: String => String): Unit = {
      val exact = "é" * (maxBytes / 2)
      Seq(" ", exact).foreach(value => construct(value) shouldBe value)
      Seq(null, "", exact + "a").foreach(value => intercept[IllegalArgumentException](construct(value)))
    }

    check(2048)(value => journal.PartitionKey(value).asString)
    check(2048)(value => snapshot.PartitionKey(value).asString)
    check(2048)(value => state.PartitionKey(value).asString)
    check(1024)(value => journal.SortKey(value).asString)
    check(1024)(value => snapshot.SortKey(value).asString)
    check(1024)(value => state.SortKey(value).asString)
  }

  "Cross-plugin PlainTextPersistenceIdBased consistency" - {
    "P6: Journal, Snapshot, and State produce the exact same partition key for any persistenceId, separator, and shardCount" in {
      val root = ConfigFactory.load()
      val seq  = SequenceNumber(1L)

      for {
        separator <- separators
        shardCount <- Seq(2, 16, 64, 1024)
      } {
        val jCfg = root
          .getConfig("j5ik2o.dynamo-db-journal")
          .withValue("persistence-id-separator", ConfigValueFactory.fromAnyRef(separator))
          .withValue("shard-count", ConfigValueFactory.fromAnyRef(shardCount))
        val snCfg = root
          .getConfig("j5ik2o.dynamo-db-snapshot")
          .withValue("persistence-id-separator", ConfigValueFactory.fromAnyRef(separator))
          .withValue("shard-count", ConfigValueFactory.fromAnyRef(shardCount))
        val stCfg = root
          .getConfig("j5ik2o.dynamo-db-state")
          .withValue("persistence-id-separator", ConfigValueFactory.fromAnyRef(separator))
          .withValue("shard-count", ConfigValueFactory.fromAnyRef(shardCount))

        val jResolver = journal.JournalPluginContext(system, buildJournalConfig(jCfg, shardCount)).partitionKeyResolver
        val snResolver =
          snapshot.SnapshotPluginContext(system, buildSnapshotConfig(snCfg, shardCount)).partitionKeyResolver
        val stResolver = state.StatePluginContext(system, buildStateConfig(stCfg, shardCount)).partitionKeyResolver

        forAll(persistenceIdGen(separator)) { pid =>
          val jKey  = jResolver.resolve(pid, seq).asString
          val snKey = snResolver.resolve(pid, seq).asString
          val stKey = stResolver.resolve(pid).asString
          snKey shouldBe jKey
          stKey shouldBe jKey
        }
      }
    }
  }
}
