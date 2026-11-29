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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.schema

import com.github.j5ik2o.pekko.persistence.dynamodb.ddb.{ AttributeName, IndexName, TableName }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.ArrayList
import java.util.concurrent.TimeUnit

/** Loaded just before the constructor runs, so the log of the loading of classes marks where the constructor starts. */
object JournalSchemaFirstTouchMarker {
  def touch(): Unit = ()
}

/** Runs in a JVM of its own, where nothing has touched the companion of `JournalSchema`: the constructor of ten column
  * names is the first code that touches it. The program names no member of the companion (not even
  * `JournalSchema.defaultWriteToken`) and no helper of the tests that does, so the companion is initialized from the
  * body of the schema, if at all.
  */
object JournalSchemaFirstTouchMain {

  def main(args: Array[String]): Unit = {
    val message = args.headOption.getOrElse("message")
    JournalSchemaFirstTouchMarker.touch()
    val outcome =
      try {
        val schema = new JournalSchema(
          TableName("Journal"),
          IndexName("GetJournalRowsIndex"),
          AttributeName("pkey"),
          AttributeName("skey"),
          AttributeName("persistence-id"),
          AttributeName("sequence-nr"),
          AttributeName("deleted"),
          AttributeName(message),
          AttributeName("ordering"),
          AttributeName("tags")
        )
        "BUILT " + schema.writeToken.value
      } catch {
        case t: Throwable => "THREW " + describe(t)
      }
    System.out.println("OUTCOME " + outcome)
    System.out.flush()
  }

  /** The class and message of the throwable and of each of its causes. */
  private def describe(t: Throwable): String = {
    val chain = Iterator.iterate(t)(_.getCause).takeWhile(_ != null).take(8).toList
    chain.map(c => c.getClass.getName + ": " + c.getMessage).mkString(" <- caused by ")
  }
}

/** The order of initialization of the companion (#1026, the hand-over of the write-token column): when the first code
  * that touches the companion of `JournalSchema` is the constructor of ten column names, the body still checks the
  * write-token column, without a `NullPointerException` from a field of the companion that is not yet set.
  *
  * The tests of this module run in one forked JVM, where other tests touch the companion first, so each case starts a
  * JVM of its own with `JournalSchemaFirstTouchMain`, on the class path of this JVM. The child runs with
  * `-verbose:class`; the test reads that log and requires the companion (`JournalSchema$`) to be loaded only after the
  * marker that the program loads just before the constructor. A class is initialized only after it is loaded, so the
  * constructor is the first to touch the companion.
  */
final class JournalSchemaFirstTouchSpec extends AnyFreeSpec with Matchers {

  import JournalSchemaFirstTouchSpec.Child

  private val schemaClass    = classOf[JournalSchema].getName
  private val companionClass = schemaClass + "$"
  private val markerClass    = JournalSchemaFirstTouchMarker.getClass.getName

  /** The name of the class in a line of `-verbose:class`, on Java 8 (`[Loaded x from y]`) and on Java 9 and later
    * (`[...][class,load] x source: y`).
    */
  private val LoadedClass = """.*(?:\[Loaded |\[class,load\]\s+)(\S+).*""".r

  private def runChild(args: String*): Child = {
    val javaBin   = new File(new File(System.getProperty("java.home"), "bin"), "java").getPath
    val classPath = System.getProperty("java.class.path")
    val log       = Files.createTempFile("journal-schema-first-touch", ".log")
    try {
      val command = new ArrayList[String]()
      Seq(javaBin, "-verbose:class", "-cp", classPath, JournalSchemaFirstTouchMain.getClass.getName.stripSuffix("$"))
        .foreach(command.add)
      args.foreach(command.add)
      val process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile).start()
      val ended   = process.waitFor(2, TimeUnit.MINUTES)
      if (!ended) process.destroyForcibly()
      withClue("the child JVM ends within two minutes: ")(ended shouldBe true)
      val lines = new String(Files.readAllBytes(log), StandardCharsets.UTF_8).split("\r?\n").toVector
      Child(
        exitCode = process.exitValue(),
        outcome = lines.collectFirst { case line if line.startsWith("OUTCOME ") => line.stripPrefix("OUTCOME ") },
        loaded = lines.collect { case LoadedClass(name) => name },
        output = lines.filterNot { case LoadedClass(_) => true; case _ => false }
      )
    } finally Files.deleteIfExists(log)
  }

  /** The companion is loaded, and only after the marker: no code before the constructor touched it. */
  private def expectFirstTouchByTheConstructor(child: Child): Unit = {
    val marker    = child.loaded.indexOf(markerClass)
    val companion = child.loaded.indexOf(companionClass)
    withClue(s"the child loads the marker $markerClass (output: ${child.output.take(20).mkString(" | ")}): ") {
      marker should be >= 0
    }
    withClue(s"the child loads the companion $companionClass: ")(companion should be >= 0)
    withClue(s"the companion $companionClass is loaded only after the marker: ")(companion should be > marker)
  }

  "when the constructor is the first to touch the companion, it refuses a column named write-token" in {
    val child = runChild("write-token")
    withClue(s"output: ${child.output.mkString(" | ")}: ")(child.exitCode shouldBe 0)
    expectFirstTouchByTheConstructor(child)
    child.outcome shouldBe Some(
      "THREW java.lang.IllegalArgumentException: " +
      WriteTokenColumnSupport.clashMessage("message-column-name", "write-token")
    )
  }

  "when the constructor is the first to touch the companion, it builds a schema with the default column" in {
    val child = runChild("message")
    withClue(s"output: ${child.output.mkString(" | ")}: ")(child.exitCode shouldBe 0)
    expectFirstTouchByTheConstructor(child)
    child.outcome shouldBe Some("BUILT write-token")
  }
}

object JournalSchemaFirstTouchSpec {

  /** What the child JVM gave: its exit code, its outcome line, the classes it loaded in order, and its other lines. */
  final case class Child(exitCode: Int, outcome: Option[String], loaded: Vector[String], output: Vector[String])
}
