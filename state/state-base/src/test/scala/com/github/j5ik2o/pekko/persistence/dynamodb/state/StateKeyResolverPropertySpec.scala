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
package com.github.j5ik2o.pekko.persistence.dynamodb.state

import com.github.j5ik2o.pekko.persistence.dynamodb.config.CommonConfigParser
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, PersistenceIdKeyParts }
import com.github.j5ik2o.pekko.persistence.dynamodb.state.config.{ StateColumnsDefConfig, StatePluginConfig }
import com.typesafe.config.{ ConfigFactory, ConfigValueFactory }
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.testkit.TestKit
import org.scalacheck.Gen
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import java.nio.charset.StandardCharsets
import scala.util.Try

final class StateKeyResolverPropertySpec
    extends AnyFreeSpec
    with Matchers
    with ScalaCheckPropertyChecks
    with BeforeAndAfterAll {

  override implicit val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 200)

  private lazy val system: ActorSystem = ActorSystem("state-key-resolver-property-spec")

  override protected def afterAll(): Unit = {
    TestKit.shutdownActorSystem(system)
    super.afterAll()
  }

  private val specialSeparators: Seq[String] =
    Seq("", "-", "|", ".", "+", "*", "?", "(", ")", "[", "]", "{", "}", "\\", "$", "^", "::", "-+", "a.", "・")

  private val nonRegexSeparators: Seq[String] = Seq("-", "_", "::", "]", "}")

  private val dynamoTableNamePattern = "^[a-zA-Z0-9_.-]{3,255}$".r

  private val separatorGen: Gen[String] = Gen.oneOf(
    Gen.oneOf(specialSeparators),
    Gen.chooseNum(0, 3).flatMap(n => Gen.listOfN(n, Gen.oneOf("a", "-", "|", ".", "+", "$", "#")).map(_.mkString))
  )

  private val shardCountGen: Gen[Int] = Gen.oneOf(1, 2, 16, 64, 1024)

  private def persistenceIdGen(separator: String): Gen[PersistenceId] = {
    val sepToken = if (separator.isEmpty) "-" else separator
    val atomGen = Gen.oneOf(
      Gen.const(""),
      Gen.const("order"),
      Gen.const("account"),
      Gen.const("1"),
      Gen.const("2"),
      Gen.const("é"),
      Gen.const("#h1#"),
      Gen.const("#"),
      Gen.const(sepToken),
      Gen.chooseNum(1, 6).flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))
    )
    val shortGen = for {
      parts <- Gen.chooseNum(1, 5).flatMap(n => Gen.listOfN(n, atomGen))
      raw = parts.mkString
      if raw.nonEmpty && raw.length <= 2048
    } yield PersistenceId(raw)

    val longGen = for {
      prefixLen <- Gen.oneOf(0, 5, 2007, 2008)
      bodyLen <- Gen.oneOf(0, 5, 50)
      ch <- Gen.oneOf("a", "x", "é")
      useSep <- Gen.oneOf(true, false)
      raw =
        if (useSep && separator.nonEmpty) (ch * prefixLen) + separator + (ch * bodyLen)
        else ch * math.max(1, bodyLen)
      bounded = raw.take(2048)
      if bounded.nonEmpty
    } yield PersistenceId(bounded)

    Gen.frequency(4 -> shortGen, 1 -> longGen)
  }

  private def stateContext(
      separator: String,
      shardCount: Int = 64,
      tableName: String = "State",
      pkeyClass: String = classOf[PartitionKeyResolver.PlainTextPersistenceIdBased].getName,
      tableClass: String = classOf[TableNameResolver.PlainTextPrefix].getName
  ): StatePluginContext = {
    val base = ConfigFactory.load().getConfig("j5ik2o.dynamo-db-state")
    val cfg = base
      .withValue("persistence-id-separator", ConfigValueFactory.fromAnyRef(separator))
      .withValue("shard-count", ConfigValueFactory.fromAnyRef(shardCount))
      .withValue("table-name", ConfigValueFactory.fromAnyRef(tableName))
      .withValue("partition-key-resolver-class-name", ConfigValueFactory.fromAnyRef(pkeyClass))
      .withValue("table-name-resolver-class-name", ConfigValueFactory.fromAnyRef(tableClass))
    val backoffs     = CommonConfigParser.backoffs(cfg)
    val reporters    = CommonConfigParser.reporters(cfg)
    val clientConfig = CommonConfigParser.dynamoDbClientConfig(cfg, legacyConfigFormat = false)
    val pluginConfig = StatePluginConfig(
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
      tableName = tableName,
      columnsDefConfig = StateColumnsDefConfig.fromConfig(cfg.getConfig("columns-def")),
      tableNameResolverClassName = tableClass,
      tableNameResolverProviderClassName = classOf[TableNameResolverProvider.Default].getName,
      tagSeparator = cfg.getString("tag-separator"),
      consistentRead = cfg.getBoolean("consistent-read"),
      shardCount = shardCount,
      partitionKeyResolverClassName = pkeyClass,
      partitionKeyResolverProviderClassName = classOf[PartitionKeyResolverProvider.Default].getName,
      sortKeyResolverClassName = classOf[SortKeyResolver.PersistenceIdBased].getName,
      sortKeyResolverProviderClassName = classOf[SortKeyResolverProvider.Default].getName,
      metricsReporterProviderClassName = reporters.metricsReporterProviderClassName,
      metricsReporterClassName = reporters.metricsReporterClassName,
      traceReporterProviderClassName = reporters.traceReporterProviderClassName,
      traceReporterClassName = reporters.traceReporterClassName,
      writeBackoffConfig = backoffs.write,
      readBackoffConfig = backoffs.read,
      clientConfig = clientConfig
    )
    StatePluginContext(system, pluginConfig)
  }

  private def legacyPrefix(pid: PersistenceId, separator: String): Try[Option[String]] =
    Try {
      val v = pid.asString
      if (v.contains(separator)) Some(v.split(separator)(0)) else None
    }

  private def legacyBody(pid: PersistenceId, separator: String): Try[Option[String]] =
    Try {
      val v = pid.asString
      if (v.contains(separator)) Some(v.split(separator)(1)) else None
    }

  "State PersistenceIdOps (#1020)" - {
    "P8: preserves legacy prefix/body byte-for-byte when legacy succeeded, and falls back to literal split when legacy threw" in {
      forAll(separatorGen) { separator =>
        forAll(persistenceIdGen(separator)) { pid =>
          val ops = new PersistenceIdOps(pid, separator)

          legacyPrefix(pid, separator) match {
            case scala.util.Success(expected) =>
              ops.prefix shouldBe expected
            case scala.util.Failure(_) =>
              ops.prefix shouldBe PersistenceIdKeyParts.split(pid, separator).map(_._1)
          }

          legacyBody(pid, separator) match {
            case scala.util.Success(expected) =>
              ops.body shouldBe expected
            case scala.util.Failure(_) =>
              ops.body shouldBe PersistenceIdKeyParts.split(pid, separator).map(_._2)
          }
        }
      }
    }

    "handles regex metacharacter separators without throwing while keeping pipe/dollar backward compatible" in {
      new PersistenceIdOps(PersistenceId("Order.1"), ".").prefix shouldBe Some("Order")
      new PersistenceIdOps(PersistenceId("Order.1"), ".").body shouldBe Some("1")
      new PersistenceIdOps(PersistenceId("Order+1"), "+").prefix shouldBe Some("Order")
      new PersistenceIdOps(PersistenceId("Order[1]"), "[").prefix shouldBe Some("Order")
      new PersistenceIdOps(PersistenceId("Order(1)"), "(").prefix shouldBe Some("Order")
      new PersistenceIdOps(PersistenceId("Order\\1"), "\\").prefix shouldBe Some("Order")
      new PersistenceIdOps(PersistenceId("UserAccount|01ABC"), "|").prefix shouldBe Some("U")
      new PersistenceIdOps(PersistenceId("Order$1"), "$").prefix shouldBe Some("Order$1")
      new PersistenceIdOps(PersistenceId("abc"), "$").prefix shouldBe None
      new PersistenceIdOps(PersistenceId("a"), "").prefix shouldBe Some("a")
      new PersistenceIdOps(PersistenceId("a"), "").body shouldBe None
    }
  }

  "State PlainText resolvers (#1009, #1020)" - {
    "P3: legal state keys are injective for any separator and an oversized persistence id cannot be used as a sort key" in {
      val sortKeyResolver = new SortKeyResolver.PersistenceIdBased
      forAll(separatorGen, shardCountGen) { (separator, shardCount) =>
        val pairGen = for {
          pid1 <- persistenceIdGen(separator)
          pid2 <- persistenceIdGen(separator)
        } yield (pid1, pid2)

        forAll(pairGen) { case (pid1, pid2) =>
          val pkey1 = PartitionKeyResolver
            .persistenceIdBased(pid1, PersistenceIdKeyParts.split(pid1, separator).map(_._1), shardCount)
            .asString
          val pkey2 = PartitionKeyResolver
            .persistenceIdBased(pid2, PersistenceIdKeyParts.split(pid2, separator).map(_._1), shardCount)
            .asString
          def sortKey(pid: PersistenceId): Option[String] = {
            if (pid.asString.getBytes(StandardCharsets.UTF_8).length > PersistenceIdKeyParts.MaxSortKeyBytes) {
              intercept[IllegalArgumentException](sortKeyResolver.resolve(pid))
              None
            } else {
              val key = sortKeyResolver.resolve(pid).asString
              key shouldBe pid.asString
              Some(key)
            }
          }
          val skey1 = sortKey(pid1)
          val skey2 = sortKey(pid2)
          if (pid1 != pid2 && skey1.isDefined && skey2.isDefined)
            (pkey1, skey1) should not be (pkey2, skey2)
        }
      }
    }

    "P5: PlainTextPersistenceIdBased keeps pkey within 2048 UTF-8 bytes" in {
      forAll(separatorGen, shardCountGen) { (separator, shardCount) =>
        forAll(persistenceIdGen(separator)) { pid =>
          val pkey = PartitionKeyResolver
            .persistenceIdBased(pid, PersistenceIdKeyParts.split(pid, separator).map(_._1), shardCount)
            .asString
          pkey.getBytes(StandardCharsets.UTF_8).length should be <= PersistenceIdKeyParts.MaxPartitionKeyBytes
        }
      }
    }

    "P4: TableNameResolver$PlainTextPrefix never throws, returns non-empty name, and preserves valid DynamoDB table names" in {
      val validTableNameGen = for {
        len <- Gen.chooseNum(3, 24)
        chars <- Gen.listOfN(len, Gen.oneOf(('a' to 'z') ++ ('0' to '9') ++ Seq('_', '-', '.')))
      } yield chars.mkString

      Seq("-", "|", ".", "+", "::", "", "$").foreach { separator =>
        val ctx      = stateContext(separator = separator, tableName = "StateDefault")
        val resolver = ctx.tableNameResolver
        resolver shouldBe a[TableNameResolver.PlainTextPrefix]

        forAll(persistenceIdGen(separator)) { pid =>
          val resolved = resolver.resolve(pid).asString
          resolved should not be empty
          PersistenceIdKeyParts.split(pid, separator).map(_._1).filter(_.nonEmpty) match {
            case Some(prefix) => resolved shouldBe prefix
            case None         => resolved shouldBe "StateDefault"
          }
        }
      }

      Seq("|", "+", "::", "$").foreach { separator =>
        val ctx      = stateContext(separator = separator, tableName = "StateDefault")
        val resolver = ctx.tableNameResolver
        forAll(validTableNameGen, validTableNameGen) { (prefix, body) =>
          val resolved = resolver.resolve(PersistenceId(s"$prefix$separator$body")).asString
          dynamoTableNamePattern.matches(resolved) shouldBe true
          resolved shouldBe prefix
        }
      }
    }

    "P9: PlainTextPersistenceIdBased matches default PersistenceIdBased byte-for-byte for non-regex separators within limits" in {
      forAll(Gen.oneOf(nonRegexSeparators), shardCountGen) { (separator, shardCount) =>
        val partGen = Gen.chooseNum(1, 16).flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))
        val idGen = Gen.oneOf(
          partGen.map(PersistenceId(_)),
          for {
            p <- partGen
            b <- partGen
          } yield PersistenceId(s"$p$separator$b")
        )
        forAll(idGen) { pid =>
          val plain = PartitionKeyResolver
            .persistenceIdBased(pid, PersistenceIdKeyParts.split(pid, separator).map(_._1), shardCount)
            .asString
          val legacy = PartitionKeyResolver
            .legacyPersistenceIdBased(pid, new PersistenceIdOps(pid, separator).prefix, shardCount)
            .asString
          plain shouldBe legacy
        }
      }
    }

    "can be dynamically instantiated via StatePluginContext for any separator including pipe and dot" in {
      val pipeCtx = stateContext(separator = "|", shardCount = 64)
      pipeCtx.partitionKeyResolver shouldBe a[PartitionKeyResolver.PlainTextPersistenceIdBased]
      pipeCtx.tableNameResolver shouldBe a[TableNameResolver.PlainTextPrefix]

      val pipePkey = pipeCtx.partitionKeyResolver.resolve(PersistenceId("UserAccount|01ABC")).asString
      pipePkey should startWith("UserAccount-")
      pipeCtx.tableNameResolver.resolve(PersistenceId("UserAccount|01ABC")).asString shouldBe "UserAccount"
      pipeCtx.tableNameResolver.resolve(PersistenceId("|01ABC")).asString shouldBe "State"

      val dotCtx = stateContext(separator = ".", shardCount = 64)
      dotCtx.partitionKeyResolver.resolve(PersistenceId("Order.1.2")).asString should startWith("Order-")
      dotCtx.tableNameResolver.resolve(PersistenceId("Order.1.2")).asString shouldBe "Order"
    }
  }
}
