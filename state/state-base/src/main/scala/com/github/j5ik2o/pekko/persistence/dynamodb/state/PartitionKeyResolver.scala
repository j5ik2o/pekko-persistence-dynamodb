/*
 * Copyright 2022 Junichi Kato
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

import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, PersistenceIdKeyParts }
import net.ceedubs.ficus.Ficus._

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.DecimalFormat

final case class PartitionKey(private val value: String) {
  PersistenceIdKeyParts
    .checkedKey(value, PersistenceIdKeyParts.MaxPartitionKeyBytes).left.foreach(reason =>
      throw new IllegalArgumentException(reason)
    )
  def asString: String = value
}

trait PartitionKeyResolver {

  def resolve(persistenceId: PersistenceId): PartitionKey

}

trait PartitionKeyResolverProvider {

  def create: PartitionKeyResolver

}

object PartitionKeyResolverProvider {

  def create(pluginContext: StatePluginContext): PartitionKeyResolverProvider = {
    val className = pluginContext.pluginConfig.partitionKeyResolverProviderClassName
    pluginContext.newDynamicAccessor[PartitionKeyResolverProvider]().createThrow(className)
  }

  final class Default(pluginContext: StatePluginContext) extends PartitionKeyResolverProvider {

    override def create: PartitionKeyResolver = {
      val className = pluginContext.pluginConfig.partitionKeyResolverClassName
      pluginContext.newDynamicAccessor[PartitionKeyResolver]().createThrow(className)
    }

  }
}

object PartitionKeyResolver {

  /** The shard of the id, `md5(persistenceId.reverse) % shardCount + 1`, in 40 digits. */
  private[state] def shardOf(persistenceId: PersistenceId, shardCount: Int): String = {
    val md5   = MessageDigest.getInstance("MD5")
    val df    = new DecimalFormat("0000000000000000000000000000000000000000")
    val bytes = persistenceId.asString.reverse.getBytes(StandardCharsets.UTF_8)
    val hash  = BigInt(md5.digest(bytes))
    df.format((hash.abs % shardCount) + 1)
  }

  /** The partition key of `PlainTextPersistenceIdBased`: `${prefix}-${shard}`, or the shard alone without a prefix. A
    * prefix that would make the key exceed 2,048 bytes is replaced with its marked SHA-256 (see
    * `PersistenceIdKeyParts.partitionKey`).
    */
  private[state] def persistenceIdBased(
      persistenceId: PersistenceId,
      prefix: Option[String],
      shardCount: Int
  ): PartitionKey =
    PartitionKey(PersistenceIdKeyParts.partitionKey(prefix, shardOf(persistenceId, shardCount)))

  /** The partition key of `PersistenceIdBased`, using the original, unhashed prefix. */
  private[state] def legacyPersistenceIdBased(
      persistenceId: PersistenceId,
      prefix: Option[String],
      shardCount: Int
  ): PartitionKey = {
    val shard = shardOf(persistenceId, shardCount)
    prefix match {
      case Some(modelName) => PartitionKey("%s-%s".format(modelName, shard))
      case None            => PartitionKey(shard) // fallback
    }
  }

  /** Opt-in non-colliding resolver (issues #1009, #1020). The prefix is the text before the first
    * `persistence-id-separator`, matched as plain text, bounded to 2,048 UTF-8 bytes. Select it by its class name.
    */
  final class PlainTextPersistenceIdBased(pluginContext: StatePluginContext)
      extends PartitionKeyResolver
      with ToPersistenceIdOps {
    import pluginContext._

    override def separator: String =
      pluginConfig.sourceConfig.getAs[String]("persistence-id-separator").getOrElse(PersistenceId.Separator)

    // ${the text before the first separator}-${md5(persistenceId.reverse) % shardCount}
    override def resolve(persistenceId: PersistenceId): PartitionKey =
      persistenceIdBased(
        persistenceId,
        PersistenceIdKeyParts.split(persistenceId, separator).map(_._1),
        pluginConfig.shardCount
      )

  }

  final class PersistenceIdBased(pluginContext: StatePluginContext)
      extends PartitionKeyResolver
      with ToPersistenceIdOps {

    import pluginContext._

    override def separator: String =
      pluginConfig.sourceConfig.getAs[String]("persistence-id-separator").getOrElse(PersistenceId.Separator)

    // ${persistenceId.prefix}-${md5(persistenceId.reverse) % shardCount}
    override def resolve(persistenceId: PersistenceId): PartitionKey =
      legacyPersistenceIdBased(persistenceId, persistenceId.prefix, pluginConfig.shardCount)

  }

}
