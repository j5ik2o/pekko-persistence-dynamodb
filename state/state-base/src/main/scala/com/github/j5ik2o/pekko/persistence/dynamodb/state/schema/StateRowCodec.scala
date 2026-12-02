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
package com.github.j5ik2o.pekko.persistence.dynamodb.state.schema

import com.github.j5ik2o.pekko.persistence.dynamodb.ddb._
import com.github.j5ik2o.pekko.persistence.dynamodb.model.{ PersistenceId, Revision, Tag }

import scala.util.Try

final class StateRowCodec(val schema: StateSchema, val tableSpec: StateTableSpec) {

  def key(persistenceId: PersistenceId): RowKey = tableSpec.keyOf(persistenceId)

  def encode(row: StateRow): AttributeMap = {
    val required = key(PersistenceId(row.persistenceId)).values.merge(
      AttributeMap(
        Vector(
          schema.persistenceId -> DdbValue.Str(row.persistenceId),
          schema.revision      -> DdbValue.Num(BigDecimal(row.revision)),
          schema.payload       -> DdbValue.Bin(row.payload.toVector),
          schema.serializerId  -> DdbValue.Num(BigDecimal(row.serializerId)),
          schema.ordering      -> DdbValue.Num(BigDecimal(row.ordering))
        )
      )
    )
    val withManifest = row.serializerManifest.fold(required)(manifest =>
      required.updated(schema.serializerManifest, DdbValue.Str(manifest))
    )
    Tag.fromOption(row.tag).fold(withManifest)(tag => withManifest.updated(schema.tags, DdbValue.Str(tag.value)))
  }

  def decode(values: AttributeMap): Either[DecodeError, StateRow] =
    for {
      rawPersistenceId <- string(values, schema.persistenceId)
      persistenceId <- PersistenceId
        .fromString(rawPersistenceId).left.map(DecodeError.InvalidValue(schema.persistenceId, _))
      rawRevision <- long(values, schema.revision)
      revision <- Revision.fromLong(rawRevision).left.map(DecodeError.InvalidValue(schema.revision, _))
      payload <- binary(values, schema.payload)
      serializerId <- int(values, schema.serializerId)
      ordering <- long(values, schema.ordering)
    } yield StateRow(
      persistenceId = persistenceId.asString,
      revision = revision.value,
      payload = payload.toArray,
      serializerId = serializerId,
      serializerManifest = optionalString(values, schema.serializerManifest),
      ordering = ordering,
      tag = Tag.fromOption(optionalString(values, schema.tags)).map(_.value)
    )

  private def string(values: AttributeMap, name: AttributeName): Either[DecodeError, String] =
    values.get(name) match {
      case None                  => Left(DecodeError.Missing(name))
      case Some(DdbValue.Str(v)) => Right(v)
      case Some(_)               => Left(DecodeError.WrongType(name, AttributeKind.S))
    }

  private def optionalString(values: AttributeMap, name: AttributeName): Option[String] =
    values.get(name).collect { case DdbValue.Str(value) => value }

  private def long(values: AttributeMap, name: AttributeName): Either[DecodeError, Long] =
    values.get(name) match {
      case None => Left(DecodeError.Missing(name))
      case Some(DdbValue.Num(v)) =>
        Try(v.toLongExact).toOption.toRight(
          DecodeError.InvalidValue(name, s"$v is not a whole number")
        )
      case Some(_) => Left(DecodeError.WrongType(name, AttributeKind.N))
    }

  private def int(values: AttributeMap, name: AttributeName): Either[DecodeError, Int] =
    values.get(name) match {
      case None => Left(DecodeError.Missing(name))
      case Some(DdbValue.Num(v)) =>
        Try(v.toIntExact).toOption.toRight(
          DecodeError.InvalidValue(name, s"$v is not a 32-bit integer")
        )
      case Some(_) => Left(DecodeError.WrongType(name, AttributeKind.N))
    }

  private def binary(values: AttributeMap, name: AttributeName): Either[DecodeError, Vector[Byte]] =
    values.get(name) match {
      case None                  => Left(DecodeError.Missing(name))
      case Some(DdbValue.Bin(v)) => Right(v)
      case Some(_)               => Left(DecodeError.WrongType(name, AttributeKind.B))
    }
}
