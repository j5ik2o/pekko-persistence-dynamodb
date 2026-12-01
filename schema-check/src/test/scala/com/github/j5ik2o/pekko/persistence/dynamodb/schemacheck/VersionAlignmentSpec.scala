package com.github.j5ik2o.pekko.persistence.dynamodb.schemacheck

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

final class VersionAlignmentSpec extends AnyFreeSpec with Matchers {

  "the sbt declarations and the documented Java versions agree with the build and CI" in {
    val repo     = Repo.locate()
    val problems = VersionDeclarations.check(repo)

    problems.foreach(problem => info(s"version problem: ${problem.id}\n  ${problem.detail}"))

    withClue(s"${problems.size} version declaration problem(s):\n") {
      problems shouldBe empty
    }
  }

  "the build targets Java 17+ and drops Scala 2.12 and legacy Scala 2.11/2.12 sources" in {
    val repo     = Repo.locate()
    val problems = VersionDeclarations.checkBuildMatrix(repo)

    problems.foreach(problem => info(s"build matrix problem: ${problem.id}\n  ${problem.detail}"))

    withClue(s"${problems.size} build matrix problem(s):\n") {
      problems shouldBe empty
    }
  }

  "the documented Scala versions and AGENTS.md build matrix agree with CI and drop Scala 2.12 and Java 11/19" in {
    val repo     = Repo.locate()
    val problems = VersionDeclarations.checkDocumentedMatrix(repo)

    problems.foreach(problem => info(s"documented matrix problem: ${problem.id}\n  ${problem.detail}"))

    withClue(s"${problems.size} documented matrix problem(s):\n") {
      problems shouldBe empty
    }
  }

  "the build uses Pekko 2.0.x, SLF4J 2.0.20+, drops legacy dropNew/DropNewNotice, and enables Pekko 2.0 mandatory Journal TCK suites" in {
    val repo     = Repo.locate()
    val problems = VersionDeclarations.checkPekko2Dependencies(repo)

    problems.foreach(problem => info(s"pekko 2.0 contract problem: ${problem.id}\n  ${problem.detail}"))

    withClue(s"${problems.size} Pekko 2.0 contract problem(s):\n") {
      problems shouldBe empty
    }
  }

  "scalaProblemsFor checks Scala 2.13 and Scala 3 independently at version boundaries" in {
    VersionDeclarations.scalaProblemsFor(
      "README.md",
      "Java 17, 21, or 25. Scala 2.13.x or 3.x.x."
    ) shouldBe empty

    VersionDeclarations
      .scalaProblemsFor("README.md", "Java 17, 21, or 25. Scala 2.13.x.")
      .map(_.id) should contain("scala-213-or-3-missing:README.md")

    VersionDeclarations
      .scalaProblemsFor("README.md", "Java 17, 21, or 25. Scala 3.x.x.")
      .map(_.id) should contain("scala-213-or-3-missing:README.md")

    VersionDeclarations
      .scalaProblemsFor("README.md", "Java 17, 21, or 25. Scala 2.12.x, 2.13.x, or 3.x.x.")
      .map(_.id) should contain("scala-212-claimed:README.md")
  }
}
