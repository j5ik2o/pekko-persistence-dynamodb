package com.github.j5ik2o.pekko.persistence.dynamodb.schemacheck

import java.nio.file.Files
import scala.util.matching.Regex

final case class VersionProblem(id: String, detail: String)

object VersionDeclarations {

  private val SbtToolVersion: Regex    = """(?m)^sbt\s+(\S+)\s*$""".r
  private val SbtBuildProperty: Regex  = """(?m)^sbt\.version\s*=\s*(\S+)\s*$""".r
  private val CiJdkMatrix: Regex       = """(?m)^\s*jdk:\s*\[([^\]]*)\]\s*$""".r
  private val Release17Flag: Regex     = """"-release:17"""".r
  private val LegacyJavaTarget: Regex  = """-(?:target:jvm-1\.8|Xtarget:8)\b""".r
  private val Scala212Token: Regex     = """\b2\.12(?:\.\d+|\.x)?\b""".r
  private val Scala213Token: Regex     = """(?<![0-9.])2\.13(?:\.\d+|\.x)?(?![0-9])""".r
  private val Scala3Token: Regex       = """(?<![0-9.])3(?:\.\d+|\.x)(?:\.\d+|\.x)?(?![0-9])""".r
  private val LegacyJdkInAgents: Regex = """(?:Java\s+1\.8\+|\b(?:11|19)\b)""".r
  private val CrossScalaBlock: Regex   = """(?s)crossScalaVersions\s*:=\s*Seq\(([^)]*)\)""".r
  private val PekkoVersionDecl: Regex  = """val\s+pekkoVersion\s*=\s*"([^"]+)"""".r
  private val Slf4jVersionDecl: Regex  = """val\s+slf4jVersion\s*=\s*"([^"]+)"""".r
  private val SemVer20: Regex          = """^2\.0\.(\d+)$""".r
  private val LegacySourceDirs: Seq[String] = Seq(
    "base/base/src/main/scala-2.11",
    "base/base/src/main/scala-2.12"
  )
  private val JournalTckFiles: Seq[String] = Seq(
    "journal/journal-v1/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/DynamoDBJournalV1SyncSpec.scala",
    "journal/journal-v1/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/DynamoDBJournalV1AsyncSpec.scala",
    "journal/journal-v1/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/DynamoDBJournalV1HardDeleteTck.scala",
    "journal/journal-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/DynamoDBJournalV2SyncSpec.scala",
    "journal/journal-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/DynamoDBJournalV2AsyncSpec.scala",
    "journal/journal-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/DynamoDBJournalV2HardDeleteTck.scala",
    "journal/journal-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/DynamoDBJournalV2SyncRefreshSpec.scala"
  )

  private val DocumentedJavaClaims: Seq[String] = Seq("README.md", "docs/src/sphinx/overview.md")

  def check(repo: Repo): Seq[VersionProblem] = {
    val testedJdks = jdkMatrix(repo.read(repo.root.resolve(".github/workflows/ci.yml")))
    val ciProblems =
      if (testedJdks.isEmpty) {
        Seq(
          VersionProblem("ci-jdk-matrix-missing", ".github/workflows/ci.yml has no 'jdk: [ ... ]' test matrix")
        )
      } else {
        DocumentedJavaClaims.flatMap { path =>
          javaProblemsFor(path, repo.read(repo.root.resolve(path)), testedJdks)
        }
      }

    sbtProblems(
      repo.read(repo.root.resolve(".tool-versions")),
      repo.read(repo.root.resolve("project/build.properties"))
    ) ++ ciProblems
  }

  def checkBuildMatrix(repo: Repo): Seq[VersionProblem] = {
    val buildSbt     = repo.read(repo.root.resolve("build.sbt"))
    val dependencies = repo.read(repo.root.resolve("project/Dependencies.scala"))
    val baseline     = repo.read(repo.root.resolve("schema-check/public-api-baseline.txt"))
    val problems     = Vector.newBuilder[VersionProblem]

    CrossScalaBlock.findFirstMatchIn(buildSbt).map(_.group(1)) match {
      case None =>
        problems += VersionProblem("build-cross-scala-missing", "build.sbt has no crossScalaVersions Seq(...)")
      case Some(block) =>
        if (block.contains("scala212Version") || Scala212Token.findFirstIn(block).isDefined) {
          problems += VersionProblem(
            "build-cross-scala-212",
            "build.sbt crossScalaVersions must drop Scala 2.12 for PPD 2.0.0"
          )
        }
        if (!block.contains("scala213Version") || !block.contains("scala3Version")) {
          problems += VersionProblem(
            "build-cross-scala-missing-targets",
            "build.sbt crossScalaVersions must list both scala213Version and scala3Version"
          )
        }
    }

    if (LegacyJavaTarget.findFirstIn(buildSbt).isDefined) {
      problems += VersionProblem(
        "build-java8-target",
        "build.sbt still sets -target:jvm-1.8 or -Xtarget:8 instead of -release:17"
      )
    }
    val release17Count = Release17Flag.findAllIn(buildSbt).size
    if (release17Count < 2) {
      problems += VersionProblem(
        "build-release17-missing",
        s"build.sbt must set '-release:17' for both Scala 2.13 and Scala 3 (found $release17Count)"
      )
    }
    if (buildSbt.contains("scalaCollectionCompat")) {
      problems += VersionProblem(
        "build-scala-collection-compat",
        "build.sbt still declares scalaCollectionCompat for Scala 2.12"
      )
    }
    if (dependencies.contains("scala212Version") || dependencies.contains("scalaCollectionCompat")) {
      problems += VersionProblem(
        "dependencies-scala-212",
        "project/Dependencies.scala still declares scala212Version or scalaCollectionCompat"
      )
    }

    LegacySourceDirs.foreach { dir =>
      if (Files.exists(repo.root.resolve(dir))) {
        problems += VersionProblem(
          s"legacy-source-dir:$dir",
          s"$dir must be removed when Scala 2.12 is dropped"
        )
      }
    }
    if (!Files.isDirectory(repo.root.resolve("base/base/src/main/scala-2.13"))) {
      problems += VersionProblem(
        "scala-213-source-dir-missing",
        "base/base/src/main/scala-2.13 must stay for Scala 2.13 compatibility"
      )
    }
    if (baseline.contains("scala-2.11/") || baseline.contains("scala-2.12/")) {
      problems += VersionProblem(
        "public-api-baseline-legacy-scala",
        "schema-check/public-api-baseline.txt still lists scala-2.11 or scala-2.12 declarations; regenerate it with ApiBaseline"
      )
    }

    problems.result()
  }

  def checkDocumentedMatrix(repo: Repo): Seq[VersionProblem] = {
    val ci         = repo.read(repo.root.resolve(".github/workflows/ci.yml"))
    val testedJdks = jdkMatrix(ci)
    val problems   = Vector.newBuilder[VersionProblem]

    if (testedJdks.isEmpty || testedJdks.exists(_ < 17)) {
      problems += VersionProblem(
        "ci-jdk-below-17",
        s".github/workflows/ci.yml must test Java 17 or newer only (found ${testedJdks.mkString(", ")})"
      )
    }

    DocumentedJavaClaims.foreach { path =>
      val text = repo.read(repo.root.resolve(path))
      problems ++= javaProblemsFor(path, text, testedJdks)
      scalaProblemsFor(path, text).foreach(problems += _)
    }

    val agents = repo.read(repo.root.resolve("AGENTS.md"))
    Seq("## Keep binary compatibility", "## Build matrix", "## Verification commands").foreach { heading =>
      val body = markdownSection(agents, heading)
      if (body.isEmpty) {
        problems += VersionProblem(s"agents-section-missing:$heading", s"AGENTS.md has no '$heading' section")
      } else if (Scala212Token.findFirstIn(body).isDefined) {
        problems += VersionProblem(
          s"agents-scala-212:$heading",
          s"AGENTS.md '$heading' still references Scala 2.12"
        )
      }
    }

    val buildMatrixSection = markdownSection(agents, "## Build matrix")
    if (buildMatrixSection.nonEmpty) {
      if (LegacyJdkInAgents.findFirstIn(buildMatrixSection).isDefined) {
        problems += VersionProblem(
          "agents-build-matrix-legacy-java",
          "AGENTS.md '## Build matrix' still references Java 1.8+, 11, or 19"
        )
      }
      testedJdks.foreach { jdk =>
        if (!s"\\b$jdk\\b".r.findFirstIn(buildMatrixSection).isDefined) {
          problems += VersionProblem(
            s"agents-build-matrix-missing-jdk:$jdk",
            s"AGENTS.md '## Build matrix' does not mention Java $jdk from ci.yml"
          )
        }
      }
    }

    problems.result()
  }

  def checkPekko2Dependencies(repo: Repo): Seq[VersionProblem] = {
    val dependencies = repo.read(repo.root.resolve("project/Dependencies.scala"))
    val strategyFile = repo.read(
      repo.root.resolve(
        "journal/journal-base/src/main/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/config/QueueOverflowStrategy.scala"
      )
    )
    val settingFile = repo.read(
      repo.root.resolve(
        "journal/journal-base/src/main/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/config/QueueOverflowStrategySetting.scala"
      )
    )
    val problems = Vector.newBuilder[VersionProblem]

    val pekkoVersion = PekkoVersionDecl.findFirstMatchIn(dependencies).map(_.group(1))
    val pekkoIs20 = pekkoVersion match {
      case Some(SemVer20(_)) => true
      case other =>
        problems += VersionProblem(
          "dependencies-pekko-version",
          s"project/Dependencies.scala pekkoVersion must be 2.0.x (e.g. 2.0.0) for PPD 2.0.0, found ${other.getOrElse("<missing>")}"
        )
        false
    }

    Slf4jVersionDecl.findFirstMatchIn(dependencies).map(_.group(1)) match {
      case Some(SemVer20(patch)) if patch.toInt >= 20 => ()
      case other =>
        problems += VersionProblem(
          "dependencies-slf4j-version",
          s"project/Dependencies.scala slf4jVersion must be 2.0.20 or newer 2.0.x for Pekko 2.0.0, found ${other.getOrElse("<missing>")}"
        )
    }

    if (strategyFile.contains("OverflowStrategy.dropNew") || strategyFile.contains("pekkoDropNew")) {
      problems += VersionProblem(
        "queue-overflow-strategy-legacy-dropnew",
        "QueueOverflowStrategy.scala still references OverflowStrategy.dropNew or pekkoDropNew removed in Pekko 2.0.0"
      )
    }

    if (settingFile.contains("DropNewNotice")) {
      problems += VersionProblem(
        "queue-overflow-strategy-setting-dropnew-notice",
        "QueueOverflowStrategySetting.scala still defines 1.5.0 DropNewNotice removed in PPD 2.0.0"
      )
    }

    JournalTckFiles.foreach { path =>
      val resolved = repo.root.resolve(path)
      if (!Files.isRegularFile(resolved)) {
        problems += VersionProblem(s"journal-tck-missing:$path", s"Expected Journal TCK suite $path is missing")
      } else {
        val text = repo.read(resolved)
        if (!text.contains("extends JournalSpec(")) {
          problems += VersionProblem(
            s"journal-tck-not-extending-journalspec:$path",
            s"$path must extend org.apache.pekko.persistence.journal.JournalSpec so Pekko 2.0 mandatory TCK cases run automatically"
          )
        }
      }
    }
    if (!pekkoIs20) {
      problems += VersionProblem(
        "journal-tck-pekko2-mandatory-inactive",
        "Pekko 2.0.0 mandatory JournalSpec TCK tests (4 cases) are not active while pekkoVersion is on 1.x"
      )
    }

    problems.result()
  }

  private def sbtProblems(toolVersions: String, buildProperties: String): Seq[VersionProblem] = {
    val fromToolVersions    = SbtToolVersion.findFirstMatchIn(toolVersions).map(_.group(1))
    val fromBuildProperties = SbtBuildProperty.findFirstMatchIn(buildProperties).map(_.group(1))
    (fromToolVersions, fromBuildProperties) match {
      case (Some(toolVersion), Some(buildVersion)) if toolVersion == buildVersion =>
        Seq.empty
      case (toolVersion, buildVersion) =>
        Seq(
          VersionProblem(
            "sbt-version-mismatch",
            s"project/build.properties declares sbt ${buildVersion.getOrElse("<missing>")} and .tool-versions declares sbt ${toolVersion.getOrElse("<missing>")}. Set both to the same version."
          )
        )
    }
  }

  private def javaProblemsFor(source: String, text: String, testedJdks: Seq[Int]): Seq[VersionProblem] =
    javaClaim(text) match {
      case None =>
        Seq(
          VersionProblem(
            s"java-version-missing:$source",
            s"$source has no line that starts with 'Java' and names the supported Java versions"
          )
        )
      case Some(claimed) if claimed == testedJdks.toSet =>
        Seq.empty
      case Some(claimed) =>
        Seq(
          VersionProblem(
            s"java-version-mismatch:$source",
            s"$source claims Java ${claimed.toSeq.sorted.mkString(", ")}, but .github/workflows/ci.yml tests Java ${testedJdks.sorted.mkString(", ")}"
          )
        )
    }

  private[schemacheck] def scalaProblemsFor(source: String, text: String): Seq[VersionProblem] =
    text.linesIterator.map(_.trim).find(_.startsWith("Java")) match {
      case None =>
        Seq(
          VersionProblem(
            s"scala-version-missing:$source",
            s"$source has no Java/Scala support line"
          )
        )
      case Some(line) =>
        val parts = line.split("\\bScala\\b", 2)
        if (parts.length < 2) {
          Seq(VersionProblem(s"scala-version-missing:$source", s"$source Java line does not name Scala versions"))
        } else {
          val scalaPart = parts(1)
          val problems  = Vector.newBuilder[VersionProblem]
          if (Scala212Token.findFirstIn(scalaPart).isDefined) {
            problems += VersionProblem(
              s"scala-212-claimed:$source",
              s"$source still claims Scala 2.12: $line"
            )
          }
          if (Scala213Token.findFirstIn(scalaPart).isEmpty || Scala3Token.findFirstIn(scalaPart).isEmpty) {
            problems += VersionProblem(
              s"scala-213-or-3-missing:$source",
              s"$source must claim both Scala 2.13.x and 3.x.x: $line"
            )
          }
          problems.result()
        }
    }

  private def markdownSection(source: String, heading: String): String = {
    val lines = source.split("\n", -1).toVector
    val start = lines.indexWhere(_.trim == heading)
    if (start < 0) ""
    else lines.drop(start + 1).takeWhile(line => !line.startsWith("## ")).mkString("\n")
  }

  private def jdkMatrix(ci: String): Seq[Int] =
    CiJdkMatrix
      .findFirstMatchIn(ci)
      .map(_.group(1).split(",").toSeq.map(_.trim).filter(_.nonEmpty).map(_.toInt))
      .getOrElse(Seq.empty)

  private def javaClaim(text: String): Option[Set[Int]] =
    text.linesIterator
      .map(_.trim)
      .find(_.startsWith("Java"))
      .map { line =>
        """\d+""".r.findAllIn(line.split("\\bScala\\b").head).map(_.toInt).toSet
      }
}
