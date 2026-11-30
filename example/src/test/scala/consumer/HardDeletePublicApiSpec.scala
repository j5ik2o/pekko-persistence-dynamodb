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
package consumer

import com.github.j5ik2o.pekko.persistence.dynamodb.ddb._
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.v1.V1ClientAdapter
import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.v2.V2ClientAdapter
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.store.JournalRowStore
import org.apache.pekko.NotUsed
import org.apache.pekko.stream.scaladsl.Source
import org.scalatest.freespec.AnyFreeSpec

final class HardDeletePublicApiSpec extends AnyFreeSpec {
  // Compiled outside the library namespace, as an existing third-party implementation.
  private object ExistingAdapter extends DdbClientAdapter {
    override def capabilities: CapabilityProfile                                 = CapabilityProfile.V1
    override def run(op: Operation): Source[OperationResult, NotUsed]            = Source.empty
    override def queryAll(query: Operation.Query): Source[AttributeMap, NotUsed] = Source.empty
    override def close(): Unit                                                   = ()
  }

  // Downstream projects can compile this exhaustive match with warnings as errors.
  private def publicKind(action: TransactItem): String = action match {
    case _: TransactItem.Put    => "put"
    case _: TransactItem.Update => "update"
    case _: TransactItem.Delete => "delete"
  }

  "a consumer can still implement the adapter and construct the public transaction cases" in {
    assertCompiles("""
      def transaction(t: TableName, k: RowKey, item: AttributeMap, updates: Vector[AttributeUpdate]) =
        ExistingAdapter.run(Operation.TransactWrite(Vector(
          TransactItem.Put(t, item), TransactItem.Update(t, k, updates), TransactItem.Delete(t, k))))
    """)
    assert(publicKind(TransactItem.Put(TableName("journal"), AttributeMap.empty)) == "put")
    assert(!ExistingAdapter.capabilities.transactWrite)
  }

  "the neutral adapter has no arbitrary hard-delete transaction entry" in {
    assertTypeError("def send(a: DdbClientAdapter, items: Vector[TransactItem]) = a.runHardDeleteTransactWrite(items)")
  }

  "the ordinary v1 adapter has no arbitrary hard-delete transaction entry" in {
    assertTypeError("def access(a: V1ClientAdapter) = a.forHardDelete")
    assertTypeError("def send(a: V1ClientAdapter, items: Vector[TransactItem]) = a.runHardDeleteTransactWrite(items)")
  }

  "the ordinary v2 adapter has no arbitrary hard-delete transaction entry" in {
    assertTypeError("def access(a: V2ClientAdapter) = a.forHardDelete")
    assertTypeError("def send(a: V2ClientAdapter, items: Vector[TransactItem]) = a.runHardDeleteTransactWrite(items)")
  }

  "a consumer cannot construct the private check-only action" in {
    assertTypeError("def check(k: RowKey, c: Condition) = TransactItem.ConditionCheck(k, c)")
    assertTypeError("classOf[com.github.j5ik2o.pekko.persistence.dynamodb.ddb.internal.HardDeleteSlot]")
    assertTypeError("classOf[com.github.j5ik2o.pekko.persistence.dynamodb.ddb.internal.HardDeleteTransport]")
    assertTypeError("classOf[com.github.j5ik2o.pekko.persistence.dynamodb.ddb.internal.HardDeletePlan]")
  }

  "the retry budget is owned by the store" in {
    assertTypeError("JournalRowStore.MaxTombstoneRejections")
  }
}
