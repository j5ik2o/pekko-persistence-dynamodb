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

import org.apache.pekko.persistence.journal.JournalSpec
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import scala.collection.mutable

/** Verifies at runtime that the test classpath resolves the Pekko 2.0 `JournalSpec` TCK (which includes the 4 new
  * mandatory windowed-replay / TCK cases and the `supportsReplayWindowSpanningDeletedPrefix` capability flag).
  */
final class Pekko2TckContractSpec extends AnyFreeSpec with Matchers {

  private def allMethodNames(root: Class[_]): Set[String] = {
    val visited = mutable.Set.empty[Class[_]]
    val queue   = mutable.Queue[Class[_]](root)
    val names   = mutable.Set.empty[String]
    while (queue.nonEmpty) {
      val cls = queue.dequeue()
      if (cls != null && visited.add(cls)) {
        cls.getDeclaredMethods.foreach(m => names += m.getName)
        cls.getMethods.foreach(m => names += m.getName)
        if (cls.getSuperclass != null) queue.enqueue(cls.getSuperclass)
        cls.getInterfaces.foreach(queue.enqueue(_))
      }
    }
    names.toSet
  }

  "Pekko 2.0 JournalSpec TCK" - {
    "exposes supportsReplayWindowSpanningDeletedPrefix on the resolved classpath" in {
      val methods = allMethodNames(classOf[JournalSpec])
      withClue("expected Pekko 2.0 JournalSpec with supportsReplayWindowSpanningDeletedPrefix:") {
        methods should contain("supportsReplayWindowSpanningDeletedPrefix")
      }
    }
  }
}
