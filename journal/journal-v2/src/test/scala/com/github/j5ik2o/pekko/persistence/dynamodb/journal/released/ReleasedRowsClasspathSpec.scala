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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.released

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class ReleasedRowsClasspathSpec extends AnyWordSpec with Matchers {

  "ReleasedRowsMigrationSpec.resolveReleasedClasspath" should {
    "return the classpath when the released-classpath property is set" in {
      val props = Map(ReleasedRowsMigrationSpec.classpathProperty("1.0.59") -> "/tmp/a.jar:/tmp/b.jar")
      ReleasedRowsMigrationSpec.resolveReleasedClasspath("1.0.59", props) shouldBe Right("/tmp/a.jar:/tmp/b.jar")
    }

    "include the resolution failure cause when the classpath is missing and the error property is set" in {
      val cause = "download error: Caught java.io.IOException (Server returned HTTP response code: 429)"
      val props = Map(ReleasedRowsMigrationSpec.classpathErrorProperty("1.0.59") -> cause)
      val message = ReleasedRowsMigrationSpec
        .resolveReleasedClasspath("1.0.59", props).swap.getOrElse(
          fail("expected Left when released-classpath is missing")
        )
      message should include("1.0.59")
      message should include(ReleasedRowsMigrationSpec.classpathProperty("1.0.59"))
      message should include("HTTP response code: 429")
    }

    "explain to run through sbt when neither classpath nor error property is set" in {
      val message = ReleasedRowsMigrationSpec
        .resolveReleasedClasspath("1.0.59", Map.empty).swap.getOrElse(
          fail("expected Left when released-classpath is missing")
        )
      message should include(ReleasedRowsMigrationSpec.classpathProperty("1.0.59"))
      message should include("sbt")
    }
  }
}
