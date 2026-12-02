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

import java.util.regex.PatternSyntaxException

final class PersistenceIdOps(self: PersistenceId, separator: String) {
  private def value      = self.asString
  def hasHyphen: Boolean = value.contains(separator)

  private def legacyElement(index: Int): Option[String] =
    try Some(value.split(separator)(index))
    catch {
      case _: PatternSyntaxException | _: ArrayIndexOutOfBoundsException => None
    }

  def prefix: Option[String] =
    if (!hasHyphen) None
    else legacyElement(0).orElse(PersistenceIdKeyParts.split(self, separator).map(_._1))

  def body: Option[String] =
    if (!hasHyphen) None
    else legacyElement(1).orElse(PersistenceIdKeyParts.split(self, separator).map(_._2))
}

trait ToPersistenceIdOps {

  def separator: String

  implicit def ToPersistenceIdOps(self: PersistenceId): PersistenceIdOps = new PersistenceIdOps(self, separator)

}
