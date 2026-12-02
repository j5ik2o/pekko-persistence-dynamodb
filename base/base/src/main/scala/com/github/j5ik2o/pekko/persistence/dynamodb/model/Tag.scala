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
package com.github.j5ik2o.pekko.persistence.dynamodb.model

import java.util.regex.Pattern

private[dynamodb] final class Tag private (val value: String) extends AnyVal {
  def asString: String = value

  override def toString: String = s"Tag($value)"
}

private[dynamodb] object Tag {

  def fromString(value: String): Option[Tag] =
    if (value == null || value.isEmpty) None else Some(new Tag(value))

  def fromOption(value: Option[String]): Option[Tag] =
    value.flatMap(fromString)

  def parse(value: String): Either[String, Tag] =
    fromString(value).toRight("Tag must not be empty")

  def encodeAll(tags: Set[Tag], separator: String): Option[String] =
    if (tags.isEmpty) None else Some(tags.map(_.value).mkString(separator))

  def decodeAll(encoded: Option[String], separator: String): Set[Tag] =
    encoded match {
      case None => Set.empty[Tag]
      case Some(raw) if raw == null || raw.isEmpty =>
        Set.empty[Tag]
      case Some(raw) if separator == null || separator.isEmpty =>
        fromString(raw).toSet
      case Some(raw) =>
        raw.split(Pattern.quote(separator), -1).iterator.flatMap(fromString).toSet
    }

}
