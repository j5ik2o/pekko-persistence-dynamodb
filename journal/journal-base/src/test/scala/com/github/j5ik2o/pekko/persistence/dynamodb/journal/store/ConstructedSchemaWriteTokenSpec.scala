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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.store

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{
  AttributeMap,
  AttributeName,
  CapabilityProfile,
  DdbClientAdapter,
  IndexName,
  Operation,
  OperationResult,
  TableName
}
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalColumnsDefConfig
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema.{ JournalSchema, JournalTestSupport }
import com.github.j5ik2o.pekko.persistence.dynamodb.model.PersistenceId
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.{ Failure, Success, Try }

/** Review of #1055 (CodeRabbit, the third review): `JournalSchema` has a public constructor of ten column names, and a
  * schema built with it names the default write-token column `write-token`. When one of its columns has that name, the
  * encoding of a new event writes the token over that column: with `message = write-token` the event is stored without
  * its message and cannot be replayed. A schema built with the constructor is refused as one built from `columns-def`
  * is, before anything is written. The tests do not tell where it is refused (when the schema is built, when the store
  * is built, or when a write starts): the constructor itself cannot check, because the factory of the companion sets
  * the configured name after it, and a schema whose `message` is `write-token` with a write-token column of another
  * name is valid (`JournalSchemaSpec`).
  */
final class ConstructedSchemaWriteTokenSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {

  import JournalTestSupport.{ disabledBackoff, row, sortKeyResolver, ShardedPartitionKeyResolver }

  private implicit val system: ActorSystem = ActorSystem("constructed-schema-write-token-spec")

  override protected def afterAll(): Unit = {
    Await.result(system.terminate(), 30.seconds)
    super.afterAll()
  }

  private val partitionKeyResolver = new ShardedPartitionKeyResolver(4)
  private val persistenceId        = PersistenceId("account-1")
  private val tokenName            = JournalSchema.defaultWriteToken.value

  /** The column names of `JournalTestSupport.schema`, by the key of `columns-def` that names each. */
  private val namesByKey: Seq[(String, String)] = {
    val base = JournalTestSupport.schema
    Seq(
      JournalColumnsDefConfig.partitionKeyColumnNameKey  -> base.partitionKey.value,
      JournalColumnsDefConfig.sortKeyColumnNameKey       -> base.sortKey.value,
      JournalColumnsDefConfig.persistenceIdColumnNameKey -> base.persistenceId.value,
      JournalColumnsDefConfig.sequenceNrColumnNameKey    -> base.sequenceNr.value,
      JournalColumnsDefConfig.deletedColumnNameKey       -> base.deleted.value,
      JournalColumnsDefConfig.messageColumnNameKey       -> base.message.value,
      JournalColumnsDefConfig.orderingColumnNameKey      -> base.ordering.value,
      JournalColumnsDefConfig.tagsColumnNameKey          -> base.tags.value
    )
  }

  /** The ten column names of a schema, with the column of `renamedKey` (if any) named as the default write-token. */
  private final case class Names(renamedKey: Option[String]) {
    private def nameOf(key: String): AttributeName =
      AttributeName(if (renamedKey.contains(key)) tokenName else namesByKey.toMap.apply(key))

    val table: TableName                 = JournalTestSupport.schema.table
    val index: IndexName                 = JournalTestSupport.schema.journalRowsIndex
    val partitionKey: AttributeName      = nameOf(JournalColumnsDefConfig.partitionKeyColumnNameKey)
    val sortKey: AttributeName           = nameOf(JournalColumnsDefConfig.sortKeyColumnNameKey)
    val persistenceIdName: AttributeName = nameOf(JournalColumnsDefConfig.persistenceIdColumnNameKey)
    val sequenceNr: AttributeName        = nameOf(JournalColumnsDefConfig.sequenceNrColumnNameKey)
    val deleted: AttributeName           = nameOf(JournalColumnsDefConfig.deletedColumnNameKey)
    val message: AttributeName           = nameOf(JournalColumnsDefConfig.messageColumnNameKey)
    val ordering: AttributeName          = nameOf(JournalColumnsDefConfig.orderingColumnNameKey)
    val tags: AttributeName              = nameOf(JournalColumnsDefConfig.tagsColumnNameKey)
  }

  /** The two public ways to build a schema from the ten column names. */
  private val builders: Seq[(String, Names => JournalSchema)] = Seq(
    "the constructor" -> { names =>
      new JournalSchema(
        names.table,
        names.index,
        names.partitionKey,
        names.sortKey,
        names.persistenceIdName,
        names.sequenceNr,
        names.deleted,
        names.message,
        names.ordering,
        names.tags
      )
    },
    "the apply of the ten column names" -> { names =>
      JournalSchema(
        names.table,
        names.index,
        names.partitionKey,
        names.sortKey,
        names.persistenceIdName,
        names.sequenceNr,
        names.deleted,
        names.message,
        names.ordering,
        names.tags
      )
    }
  )

  /** Counts the PutItem requests that reach the table. */
  private final class CountingPuts(delegate: InMemoryDdbAdapter) extends DdbClientAdapter {
    val puts = new AtomicInteger(0)

    override val capabilities: CapabilityProfile = delegate.capabilities

    override def run(operation: Operation): Source[OperationResult, NotUsed] = {
      operation match {
        case _: Operation.Put => puts.incrementAndGet()
        case _                => ()
      }
      delegate.run(operation)
    }

    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = delegate.queryAll(query)

    override def close(): Unit = ()
  }

  /** Builds the schema, a store over it, and writes one new event with it: the path a journal takes from its schema to
    * its first write. The result is the failure of whichever step refused, and the PutItem requests that were sent.
    */
  private def buildAndWrite(names: Names, build: Names => JournalSchema): (Try[Unit], Int) = {
    val table = new CountingPuts(
      new InMemoryDdbAdapter(Map(names.table -> Vector(names.partitionKey, names.sortKey)))
    )
    val result = Try {
      val schema = build(names)
      val store = new JournalRowStore(
        schema = schema,
        partitionKeyResolver = partitionKeyResolver,
        sortKeyResolver = sortKeyResolver,
        adapter = table,
        queryBatchSize = 2,
        consistentRead = false,
        batchWriteLimit = 25,
        readBackoffConfig = disabledBackoff,
        writeBackoffConfig = disabledBackoff,
        headConfig = None
      )
      Await.result(store.write(Seq(row(persistenceId, 1L, "e1"))).runWith(Sink.ignore), 30.seconds)
      ()
    }
    (result, table.puts.get())
  }

  for ((buildName, build) <- builders) {
    s"a schema built with $buildName whose column has the name of the write-token column" - {
      for ((key, _) <- namesByKey) {
        s"is refused before its first write, naming $key" in {
          val (result, puts) = buildAndWrite(Names(Some(key)), build)
          result match {
            case Failure(refusal) =>
              val message = Option(refusal.getMessage).getOrElse("")
              withClue(s"the message <$message> names the key that shares the name: ")(message should include(key))
              withClue(s"the message <$message> names the shared name: ")(message should include(tokenName))
              withClue(s"the message <$message> tells to set the write-token column to another name: ") {
                message should include(JournalColumnsDefConfig.writeTokenColumnNameKey)
              }
            case Success(_) =>
              fail(s"expected the schema whose $key is named $tokenName to be refused, but the write succeeded")
          }
          withClue("nothing is written with the refused schema: ")(puts shouldBe 0)
        }
      }
    }

    s"a schema built with $buildName whose columns share no name with the write-token column writes" in {
      val (result, puts) = buildAndWrite(Names(None), build)
      result shouldBe Success(())
      puts shouldBe 1
    }
  }
}
