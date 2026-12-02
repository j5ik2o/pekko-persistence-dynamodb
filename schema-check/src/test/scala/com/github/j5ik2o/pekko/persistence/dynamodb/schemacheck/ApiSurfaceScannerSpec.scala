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
package com.github.j5ik2o.pekko.persistence.dynamodb.schemacheck

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }

final class ApiSurfaceScannerSpec extends AnyFreeSpec with Matchers {

  "the scanner records a package object and its members, and a removal is detected" in {
    val root = Files.createTempDirectory("api-surface-")
    val dir  = root.resolve("base/base/src/main/scala/example")
    Files.createDirectories(dir)
    val file = dir.resolve("package.scala")

    write(
      file,
      "package example\n\npackage object serialization {\n  def encodeTags(value: String): String = value\n  def decodeTags(value: String): String = value\n}\n"
    )
    val before  = PublicApiSurface.of(root)
    val members = before.map(declaration => (declaration.owner, declaration.header))
    members should contain(("serialization", "def encodeTags(value: String): String"))
    members should contain(("serialization", "def decodeTags(value: String): String"))
    members should contain(("", "package object serialization"))

    write(
      file,
      "package example\n\npackage object serialization {\n  def encodeTags(value: String): String = value\n}\n"
    )
    val after = PublicApiSurface.of(root)
    PublicApiSurface.missing(before, after).map(_.header) should contain("def decodeTags(value: String): String")
  }

  "multiline implementations keep local declarations opaque and preserve following members" in {
    val declarations = scan("""class Store {
      |  def load: Int =
      |    List(1).map { value =>
      |      val localDef = value
      |      localDef
      |    }.head
      |  val cached: Int =
      |    List(1).map { value =>
      |      val localVal = value
      |      localVal
      |    }.head
      |  var updated: Int =
      |    {
      |      val localVar = 1
      |      localVar
      |    }
      |  def following: Int = 1
      |}
      |""".stripMargin)
    declarations.map(d => (d.owner, d.header)) should contain theSameElementsAs Vector(
      ""      -> "class Store",
      "Store" -> "def load: Int",
      "Store" -> "val cached: Int",
      "Store" -> "var updated: Int",
      "Store" -> "def following: Int"
    )
  }

  "multiline type headers retain inheritance and distinct member owners" in {
    val source = """object Rejections {
      |  case class First(value: Int)
      |      extends Rejection {
      |    override def convert: Int = value
      |  }
      |  case class Second(
      |      value: Int
      |  )
      |      extends Rejection
      |      with Product {
      |    override def convert: Int = value
      |  }
      |  class Store[A] extends Parent[
      |    A
      |  ] {
      |    def get: A
      |  }
      |  class Separate
      |  class Next
      |  {
      |    val member: Int = 1
      |  }
      |}
      |""".stripMargin
    val before = scan(source)
    before.map(d => (d.owner, d.header)) should contain allOf (
      "Rejections"        -> "case class First(value: Int) extends Rejection",
      "Rejections"        -> "case class Second( value: Int ) extends Rejection with Product",
      "Rejections.First"  -> "override def convert: Int",
      "Rejections.Second" -> "override def convert: Int",
      "Rejections.Store"  -> "def get: A",
      "Rejections"        -> "class Separate",
      "Rejections.Next"   -> "val member: Int"
    )
    val method = "override def convert: Int = value"
    Vector(source.indexOf(method), source.lastIndexOf(method))
      .zip(
        Vector("Rejections.First", "Rejections.Second")
      ).foreach { case (offset, owner) =>
        val after = scan(source.patch(offset, "", method.length))
        PublicApiSurface.missing(before, after).map(_.owner) shouldBe Vector(owner)
      }
  }

  "abstract signatures and type aliases do not swallow following declarations" in {
    val declarations = scan("""trait Api {
      |  def abstractMethod[A](value: A): A
      |  val abstractValue: Int
      |  type Alias = List[
      |    String
      |  ]
      |  def concrete: String = "value"
      |  def following: Int = 1
      |}
      |""".stripMargin)
    declarations.map(_.header) should contain allOf (
      "def abstractMethod[A](value: A): A",
      "val abstractValue: Int",
      "type Alias",
      "def concrete: String",
      "def following: Int"
    )
  }

  "implementation delimiters, strings, lambdas and hidden owners preserve sibling declarations" in {
    val declarations = scan("""class Api[A](default: String = "}") {
      |  def parenthesized: Int =
      |    List(1).map(value => {
      |      val local = value
      |      local
      |    }).head
      |  val chained: Int = List(1)
      |    .map { value =>
      |      val local = value
      |      local
      |    }.head
      |  def strings: String = "{not a body}"
      |    def character: Char = '{'
      |  private class Hidden[
      |    B
      |  ]
      |      extends Parent[B] {
      |    def hidden: B
      |  }
      |  def following: A
      |}
      |""".stripMargin)
    declarations.map(d => (d.owner, d.header)) should contain theSameElementsAs Vector(
      ""    -> "class Api[A](default: String = \"}\")",
      "Api" -> "def parenthesized: Int",
      "Api" -> "val chained: Int",
      "Api" -> "def strings: String",
      "Api" -> "def character: Char",
      "Api" -> "def following: A"
    )
  }

  "the repository records the affected WriteRejection and durable store members under their owners" in {
    val declarations = PublicApiSurface.of(Repo.locate().root)
    Vector("NonContiguousSequenceNumbers", "TransactionTooLarge").foreach { name =>
      declarations.filter(d => d.owner == s"WriteRejection.$name").map(_.header) should contain(
        "override def toJournalHeadException: JournalHeadException"
      )
    }
    Vector("V1", "V2").foreach { version =>
      val members = declarations.filter(_.owner == s"DynamoDBDurableStateStore$version").map(_.header)
      Vector("getRawObject", "getObject", "upsertObject").foreach { name =>
        members.exists(_.startsWith(s"override def $name(")) shouldBe true
      }
      members.count(_.startsWith("override def deleteObject(")) shouldBe 2
    }
  }

  "an excluded package and its subpackages stay outside the surface, and a sibling package does not" in {
    val internal = PublicApiSurface.ExcludedPackages.keys.find(_.endsWith(".ddb.internal")).get
    val parent   = internal.stripSuffix(".ddb.internal")
    def headers(packageName: String): Vector[String] = {
      val (outer, inner) = packageName.splitAt(packageName.lastIndexOf('.'))
      scanIn(packageName, s"package $outer\npackage ${inner.drop(1)}\n\nfinal case class Rendered(value: String)\n")
        .map(_.header)
    }
    val recorded = Vector("final case class Rendered(value: String)")
    headers(internal) shouldBe empty
    headers(s"$internal.nested") shouldBe empty
    headers(s"${internal}x") shouldBe recorded
    headers(parent) shouldBe recorded
  }

  "the repository surface holds no declaration of ddb.internal" in {
    val declarations = PublicApiSurface.of(Repo.locate().root)
    declarations.filter(_.path.contains("/ddb/internal/")) shouldBe empty
    declarations.exists(_.path.contains("/ddb/")) shouldBe true
  }

  "unqualified protected members are recorded while qualified protected and private members stay hidden" in {
    val beforeSource = """class Helper {
      |  def openMethod: Int = 1
      |  protected val configValue: Int = 1
      |  protected lazy val lazyValue: String = "v"
      |  protected var mutableValue: Int = 0
      |  protected def hook(x: Int): Int = x
      |  override protected def overriddenHook: Unit = ()
      |  protected type Element = String
      |  protected class Extension {
      |    def visibleInExtension: Int = 1
      |    protected def protectedInExtension: Int = 2
      |    private def privateInExtension: Int = 3
      |  }
      |  protected[this] val instanceOnly: Int = 1
      |  protected[example] def packageProtected: Int = 1
      |  protected[example] class PackageProtectedOwner {
      |    def hiddenMember: Int = 1
      |  }
      |  private val secretVal: Int = 1
      |  private[this] def secretThis: Int = 1
      |  private[example] def secretPkg: Int = 1
      |  private[example] class PackagePrivateOwner {
      |    def hiddenPrivateMember: Int = 1
      |  }
      |}
      |""".stripMargin

    val before = scan(beforeSource)
    before.map(d => (d.owner, d.header)) should contain theSameElementsAs Vector(
      ""                 -> "class Helper",
      "Helper"           -> "def openMethod: Int",
      "Helper"           -> "protected val configValue: Int",
      "Helper"           -> "protected lazy val lazyValue: String",
      "Helper"           -> "protected var mutableValue: Int",
      "Helper"           -> "protected def hook(x: Int): Int",
      "Helper"           -> "override protected def overriddenHook: Unit",
      "Helper"           -> "protected type Element",
      "Helper"           -> "protected class Extension",
      "Helper.Extension" -> "def visibleInExtension: Int",
      "Helper.Extension" -> "protected def protectedInExtension: Int"
    )

    val narrowed = scan(beforeSource.replace("def openMethod: Int = 1", "protected def openMethod: Int = 1"))
    PublicApiSurface.missing(before, narrowed).map(_.header) shouldBe Vector("def openMethod: Int")
    PublicApiSurface.added(before, narrowed).map(_.header) shouldBe Vector("protected def openMethod: Int")

    val removed = scan(beforeSource.replace("  protected def hook(x: Int): Int = x\n", ""))
    PublicApiSurface.missing(before, removed).map(_.header) shouldBe Vector("protected def hook(x: Int): Int")
  }

  "annotations mentioning protected or private in arguments do not hide public declarations" in {
    val declarations = scan("""class Annotated {
      |  @deprecated("use protected[example] instead", "2.0") def withQualifiedText: Int = 1
      |  @deprecated("avoid private (v1) api", "2.0") protected def withParenInText: Int = 2
      |  @deprecated("replace private", "2.0") protected[example] def hiddenAnnotated: Int = 3
      |}
      |""".stripMargin)
    declarations.map(d => (d.owner, d.header)) should contain theSameElementsAs Vector(
      ""          -> "class Annotated",
      "Annotated" -> """@deprecated("use protected[example] instead", "2.0") def withQualifiedText: Int""",
      "Annotated" -> """@deprecated("avoid private (v1) api", "2.0") protected def withParenInText: Int"""
    )
  }

  "annotations with nested parentheses or a parenthesis in a literal still expose the declaration" in {
    val declarations = scan("""class Nested {
      |  @Mark(((1))) protected def nestedParens: Int = 1
      |  @Mark('x') protected def charArgument: Int = 2
      |  @Mark(')') protected def closingParenInChar: Int = 3
      |  @Mark((")"), '(', (1)) protected def mixedArguments: Int = 4
      |  @Mark((1)) private def hiddenByNested: Int = 5
      |}
      |""".stripMargin)
    declarations.map(d => (d.owner, d.header)) should contain theSameElementsAs Vector(
      ""       -> "class Nested",
      "Nested" -> "@Mark(((1))) protected def nestedParens: Int",
      "Nested" -> "@Mark('x') protected def charArgument: Int",
      "Nested" -> "@Mark(')') protected def closingParenInChar: Int",
      "Nested" -> """@Mark((")"), '(', (1)) protected def mixedArguments: Int"""
    )
  }

  "the repository surface records unqualified protected members of DockerControllerHelperUtil" in {
    val declarations = PublicApiSurface.of(Repo.locate().root)
    val members      = declarations.filter(_.owner == "DockerControllerHelperUtil").map(_.header)
    members should contain("override protected lazy val dockerControllers: Vector[DockerController]")
    members should contain("protected lazy val dynamoDBClient: AmazonDynamoDB")
    members should contain("protected def waitDynamoDBLocal(tableNames: Seq[String]): Unit")
    members should contain("protected def createJournalTable(): Unit")
  }

  private def scan(source: String): Vector[ApiDeclaration] = {
    val root = Files.createTempDirectory("api-surface-")
    val file = root.resolve("base/base/src/main/scala/example/Api.scala")
    Files.createDirectories(file.getParent)
    write(file, source)
    PublicApiSurface.of(root)
  }

  private def scanIn(packageName: String, source: String): Vector[ApiDeclaration] = {
    val root = Files.createTempDirectory("api-surface-")
    val file = root.resolve(s"base/base/src/main/scala/${packageName.replace('.', '/')}/Api.scala")
    Files.createDirectories(file.getParent)
    write(file, source)
    PublicApiSurface.of(root)
  }

  private def write(path: Path, text: String): Unit =
    Files.write(path, text.getBytes(StandardCharsets.UTF_8))
}
