import Dependencies._
import Dependencies.Versions._
import com.typesafe.tools.mima.core._

ThisBuild / organization := "io.github.j5ik2o"
ThisBuild / organizationName := "io.github.j5ik2o"
ThisBuild / homepage := Some(url("https://github.com/j5ik2o/pekko-persistence-dynamodb"))
ThisBuild / licenses := List("Apache-2.0" -> url("https://www.apache.org/licenses/LICENSE-2.0"))
ThisBuild / developers := List(
  Developer(
    id = "j5ik2o",
    name = "Junichi Kato",
    email = "j5ik2o@gmail.com",
    url = url("https://blog.j5ik2o.me")
  )
)
ThisBuild / scmInfo := Some(
  ScmInfo(
    url("https://github.com/j5ik2o/pekko-persistence-dynamodb"),
    "scm:git@github.com:j5ik2o/pekko-persistence-dynamodb.git"
  )
)
ThisBuild / scalaVersion := Versions.scala213Version
ThisBuild / crossScalaVersions := Seq(
  Versions.scala212Version,
  Versions.scala213Version,
  Versions.scala3Version
)
val commonFlags = Seq(
  "-feature",
  "-deprecation",
  "-unchecked",
  "-encoding",
  "UTF-8"
)
def extraFlags(scalaVer: String): Seq[String] =
  CrossVersion.partialVersion(scalaVer) match {
    case Some((3, _)) =>
      Seq(
        "-source:3.0-migration",
        "-Xignore-scala2-macros",
        "-Xtarget:8",
        "-Wunused:all"
      )
    case Some((2, _)) =>
      Seq(
        "-language:_",
        "-Ydelambdafy:method",
        "-target:jvm-1.8",
        "-Yrangepos",
        "-Ywarn-unused"
      )
    case _ => Nil
  }
ThisBuild / scalacOptions ++= commonFlags ++ extraFlags(scalaVersion.value)
ThisBuild / resolvers ++= Seq(
  "DynamoDB Local Repository" at "https://s3-us-west-2.amazonaws.com/dynamodb-local/release"
)
ThisBuild / semanticdbEnabled := true
ThisBuild / semanticdbVersion := scalafixSemanticdb.revision
ThisBuild / Test / publishArtifact := false
ThisBuild / Test / fork := true
ThisBuild / Test / parallelExecution := false
ThisBuild / Compile / doc / sources := {
  val old = (Compile / doc / sources).value
  if (scalaVersion.value == scala3Version) {
    Nil
  } else {
    old
  }
}
ThisBuild / envVars := Map(
  "AWS_REGION"                                   -> "ap-northeast-1",
  "AWS_JAVA_V1_DISABLE_DEPRECATION_ANNOUNCEMENT" -> "true"
)
ThisBuild / scalaBinaryVersion := CrossVersion.binaryScalaVersion(scalaVersion.value)
ThisBuild / dynverSonatypeSnapshots := true
ThisBuild / dynverSeparator := "-"
ThisBuild / publishMavenStyle := true
ThisBuild / pomIncludeRepository := (_ => false)
ThisBuild / credentials += Credentials(Path.userHome / ".sbt" / "1.0" / "sonatype_credentials")

// MiMa compares each published module with this release on Maven Central.
// Set it to the new version after each release is on Maven Central (docs/src/sphinx/release-notes.md).
// A fixed value, not the previous dynver tag, so that a tag whose artifacts are not yet on Maven Central
// and a checkout without tags compare with the same, resolvable release.
val mimaPreviousVersion = "1.5.0"

// Every published module uses these settings. Add an accepted incompatibility to
// mimaBinaryIssueFilters of the module, with the comment that AGENTS.md requires.
lazy val publishedModuleSettings = Seq(
  mimaPreviousArtifacts := Set(organization.value %% name.value % mimaPreviousVersion)
)

// A project that is not published has no previous artifact to compare with.
lazy val unpublishedModuleSettings = Seq(
  publish / skip := true,
  mimaFailOnNoPrevious := false
)

lazy val test = (project in file("test"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-test",
    libraryDependencies ++= Seq(
      pekko.stream(pekkoVersion),
      amazonaws.dynamodb,
      javaDevJnv.jna,
      ("com.github.j5ik2o" %% "docker-controller-scala-scalatest" % "1.15.34")
        .exclude("org.seasar.util", "s2util"),
      ("com.github.j5ik2o" %% "docker-controller-scala-dynamodb-local" % "1.15.34")
        .exclude("org.seasar.util", "s2util")
    ),
    libraryDependencies ++= {
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((2L, scalaMajor)) if scalaMajor == 12 =>
          Seq(
            scalaLangModules.scalaCollectionCompat
          )
        case _ =>
          Seq.empty
      }
    }
  )

lazy val `schema-check` = (project in file("schema-check"))
  .dependsOn(
    `base`,
    `journal-base`  % "test->compile",
    `snapshot-base` % "test->compile",
    `state-base`    % "test->compile"
  )
  .settings(
    name := "pekko-persistence-dynamodb-schema-check",
    unpublishedModuleSettings,
    libraryDependencies ++= Seq(
      scalatest.scalatest(scalaTest32Version) % Test
    ),
    libraryDependencies ++= {
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((2L, scalaMajor)) if scalaMajor == 12 =>
          Seq(
            scalaLangModules.scalaCollectionCompat
          )
        case _ =>
          Seq.empty
      }
    },
    Test / javaOptions += s"-Drepo.root=${baseDirectory.value.getParentFile.getAbsolutePath}",
    Test / unmanagedSources += baseDirectory.value.getParentFile / "project" / "ModuleBoundaryCheck.scala"
  )

lazy val `base` = (project in file("base/base"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-base",
    libraryDependencies ++= Seq(
      slf4j.api,
      iheart.ficus,
      pekko.slf4j(pekkoVersion),
      pekko.stream(pekkoVersion),
      "org.scala-lang.modules"               %% "scala-java8-compat" % "1.0.2",
      pekko.testkit(pekkoVersion)             % Test,
      logback.classic                         % Test,
      slf4j.julToSlf4J                        % Test,
      pekko.streamTestkit(pekkoVersion)       % Test,
      scalatest.scalatest(scalaTest32Version) % Test
    ),
    libraryDependencies ++= {
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((2L, scalaMajor)) if scalaMajor == 12 =>
          Seq(
            scalaLangModules.scalaCollectionCompat
          )
        case _ =>
          Seq.empty
      }
    }
  ).dependsOn(test % "test->compile")

lazy val `base-v1` = (project in file("base/base-v1"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-base-v1",
    libraryDependencies ++= Seq(
      slf4j.api,
      amazonaws.dynamodb,
      amazonaws.dax,
      logback.classic  % Test,
      slf4j.julToSlf4J % Test
    )
  ).dependsOn(base, test % "test->compile")

lazy val `base-v2` = (project in file("base/base-v2"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-base-v2",
    libraryDependencies ++= Seq(
      slf4j.api,
      softwareamazon.dynamodb,
      "software.amazon.dax" % "amazon-dax-client" % "2.0.10",
      logback.classic       % Test,
      slf4j.julToSlf4J      % Test
    )
  ).dependsOn(base, test % "test->compile")

lazy val `journal-base` = (project in file("journal/journal-base"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-journal-base",
    mimaBinaryIssueFilters ++= Seq(
      // #1068 changes the queueOverflowStrategy parameter of JournalPluginConfig.apply from Pekko's OverflowStrategy
      // to QueueOverflowStrategy.
      // 2.0.0 is a major release for Pekko 2.0 only, and the queue-overflow-strategy setting reads the same strings.
      ProblemFilters.exclude[IncompatibleMethTypeProblem](
        "com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig.apply"
      ),
      // #1068 changes the queueOverflowStrategy parameter of JournalPluginConfig.copy from Pekko's OverflowStrategy
      // to QueueOverflowStrategy.
      // 2.0.0 is a major release for Pekko 2.0 only, and the queue-overflow-strategy setting reads the same strings.
      ProblemFilters.exclude[IncompatibleMethTypeProblem](
        "com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig.copy"
      ),
      // #1068 changes the queueOverflowStrategy parameter of the JournalPluginConfig constructor from Pekko's
      // OverflowStrategy to QueueOverflowStrategy.
      // 2.0.0 is a major release for Pekko 2.0 only, and the queue-overflow-strategy setting reads the same strings.
      ProblemFilters.exclude[IncompatibleMethTypeProblem](
        "com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig.this"
      ),
      // #1068 changes the result type of JournalPluginConfig.queueOverflowStrategy from Pekko's OverflowStrategy
      // to QueueOverflowStrategy.
      // 2.0.0 is a major release for Pekko 2.0 only, and the queue-overflow-strategy setting reads the same strings.
      ProblemFilters.exclude[IncompatibleResultTypeProblem](
        "com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig.queueOverflowStrategy"
      ),
      // #1068 changes the result type of JournalPluginConfig.copy$default$30, the default of queueOverflowStrategy,
      // from Pekko's OverflowStrategy to QueueOverflowStrategy.
      // 2.0.0 is a major release for Pekko 2.0 only, and the queue-overflow-strategy setting reads the same strings.
      ProblemFilters.exclude[IncompatibleResultTypeProblem](
        "com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig.copy$default$30"
      ),
      // #1068 changes the result type of JournalPluginConfig._30, the accessor of queueOverflowStrategy, from
      // Pekko's OverflowStrategy to QueueOverflowStrategy.
      // 2.0.0 is a major release for Pekko 2.0 only, and the queue-overflow-strategy setting reads the same strings.
      ProblemFilters.exclude[IncompatibleResultTypeProblem](
        "com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalPluginConfig._30"
      )
    ),
    libraryDependencies ++= Seq(
      pekko.persistence(pekkoVersion),
      pekko.testkit(pekkoVersion)             % Test,
      pekko.streamTestkit(pekkoVersion)       % Test,
      pekko.persistenceTck(pekkoVersion)      % Test,
      scalatest.scalatest(scalaTest32Version) % Test,
      "ch.qos.logback"                        % "logback-classic" % logbackVersion % Test,
      "org.slf4j"                             % "jul-to-slf4j"    % slf4jVersion   % Test
    )
  ).dependsOn(base)

lazy val `journal-v1` = (project in file("journal/journal-v1"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-journal-v1",
    libraryDependencies ++= Seq(
      pekko.persistence(pekkoVersion),
      pekko.testkit(pekkoVersion)             % Test,
      pekko.streamTestkit(pekkoVersion)       % Test,
      pekko.persistenceTck(pekkoVersion)      % Test,
      scalatest.scalatest(scalaTest32Version) % Test,
      "ch.qos.logback"                        % "logback-classic" % logbackVersion % Test,
      "org.slf4j"                             % "jul-to-slf4j"    % slf4jVersion   % Test
    )
  ).dependsOn(`journal-base`, base % "test->test", `base-v1`, `snapshot-base` % "test->compile")

lazy val `journal-v2` = (project in file("journal/journal-v2"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-journal-v2",
    // ReleasedRowsMigrationSpec runs the published plugins of earlier releases in a separate JVM (issue #1027).
    ReleasedPlugins.settings,
    libraryDependencies ++= Seq(
      pekko.persistence(pekkoVersion),
      pekko.testkit(pekkoVersion)             % Test,
      pekko.streamTestkit(pekkoVersion)       % Test,
      pekko.persistenceTck(pekkoVersion)      % Test,
      scalatest.scalatest(scalaTest32Version) % Test,
      // RejectedJournalRowSpec checks the classification of rejected rows with ScalaCheck properties (#1026).
      "org.scalatestplus" %% "scalacheck-1-17" % s"$scalaTest32Version.0" % Test,
      "ch.qos.logback"     % "logback-classic" % logbackVersion           % Test,
      "org.slf4j"          % "jul-to-slf4j"    % slf4jVersion             % Test
    )
  ).dependsOn(
    `journal-base`,
    base % "test->test",
    `base-v2`,
    `snapshot-base` % "test->compile",
    `snapshot-v2`   % "test->compile"
  )

lazy val `snapshot-base` = (project in file("snapshot/snapshot-base"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-snapshot-base",
    libraryDependencies ++= Seq(
      pekko.persistence(pekkoVersion),
      scalatest.scalatest(scalaTest32Version) % Test
    )
  ).dependsOn(base)

lazy val `snapshot-v1` = (project in file("snapshot/snapshot-v1"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-snapshot-v1",
    libraryDependencies ++= Seq(
      pekko.persistence(pekkoVersion),
      pekko.testkit(pekkoVersion)             % Test,
      pekko.streamTestkit(pekkoVersion)       % Test,
      pekko.persistenceTck(pekkoVersion)      % Test,
      scalatest.scalatest(scalaTest32Version) % Test,
      logback.classic                         % Test,
      slf4j.julToSlf4J                        % Test
    )
  ).dependsOn(`snapshot-base`, base % "test->test", `base-v1`)

lazy val `snapshot-v2` = (project in file("snapshot/snapshot-v2"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-snapshot-v2",
    libraryDependencies ++= Seq(
      logback.classic  % Test,
      slf4j.julToSlf4J % Test,
      pekko.persistence(pekkoVersion),
      pekko.testkit(pekkoVersion)             % Test,
      pekko.streamTestkit(pekkoVersion)       % Test,
      pekko.persistenceTck(pekkoVersion)      % Test,
      scalatest.scalatest(scalaTest32Version) % Test
    )
  ).dependsOn(`snapshot-base`, base % "test->test", `base-v2`)

lazy val `state-base` = (project in file("state/state-base"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-state-base",
    libraryDependencies ++= Seq(
      pekko.persistence(pekkoVersion),
      pekko.testkit(pekkoVersion)             % Test,
      pekko.streamTestkit(pekkoVersion)       % Test,
      pekko.persistenceTck(pekkoVersion)      % Test,
      scalatest.scalatest(scalaTest32Version) % Test,
      "ch.qos.logback"                        % "logback-classic" % logbackVersion % Test,
      "org.slf4j"                             % "jul-to-slf4j"    % slf4jVersion   % Test
    )
  ).dependsOn(base)

lazy val `state-v1` = (project in file("state/state-v1"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-state-v1",
    libraryDependencies ++= Seq(
      pekko.persistence(pekkoVersion),
      pekko.testkit(pekkoVersion)             % Test,
      pekko.streamTestkit(pekkoVersion)       % Test,
      pekko.persistenceTck(pekkoVersion)      % Test,
      scalatest.scalatest(scalaTest32Version) % Test,
      "ch.qos.logback"                        % "logback-classic" % logbackVersion % Test,
      "org.slf4j"                             % "jul-to-slf4j"    % slf4jVersion   % Test
    )
  ).dependsOn(
    base         % "test->test",
    `state-base` % "test->test;compile->compile",
    `base-v1`,
    `snapshot-base` % "test->compile"
  )

lazy val `state-v2` = (project in file("state/state-v2"))
  .settings(
    publishedModuleSettings,
    name := "pekko-persistence-dynamodb-state-v2",
    libraryDependencies ++= Seq(
      pekko.persistence(pekkoVersion),
      pekko.testkit(pekkoVersion)             % Test,
      pekko.streamTestkit(pekkoVersion)       % Test,
      pekko.persistenceTck(pekkoVersion)      % Test,
      scalatest.scalatest(scalaTest32Version) % Test,
      "ch.qos.logback"                        % "logback-classic" % logbackVersion % Test,
      "org.slf4j"                             % "jul-to-slf4j"    % slf4jVersion   % Test
    )
  ).dependsOn(
    base         % "test->test",
    `state-base` % "test->test;compile->compile",
    `base-v2`,
    `snapshot-base` % "test->compile"
  )

lazy val benchmark = (project in file("benchmark"))
  .settings(
    name := "pekko-persistence-dynamodb-benchmark",
    unpublishedModuleSettings,
    libraryDependencies ++= Seq(
      logback.classic,
      slf4j.api,
      slf4j.julToSlf4J,
      pekko.slf4j(pekkoVersion),
      pekko.persistenceTyped(pekkoVersion)
    )
  )
  .enablePlugins(JmhPlugin)
  .dependsOn(test, `journal-v1`, `journal-v2`, `snapshot-v1`, `snapshot-v2`)

lazy val example = (project in file("example"))
  .settings(
    name := "pekko-persistence-dynamodb-example",
    unpublishedModuleSettings,
    libraryDependencies ++= Seq(
      logback.classic,
      slf4j.api,
      slf4j.julToSlf4J,
      fasterxml.jacksonModuleScala,
      pekko.slf4j(pekkoVersion),
      pekko.persistenceTyped(pekkoVersion),
      pekko.serializationJackson(pekkoVersion),
      scalatest.scalatest(scalaTest32Version) % Test,
      ("com.github.j5ik2o"                   %% "docker-controller-scala-scalatest" % "1.15.34")
        .exclude("org.seasar.util", "s2util")
    )
  )
  .dependsOn(
    test,
    base % "test->test",
    `journal-v1`,
    `journal-v2`,
    `snapshot-v1`,
    `snapshot-v2`,
    `state-v1`,
    `state-v2`
  )

lazy val root = (project in file("."))
  .settings(
    name := "pekko-persistence-dynamodb-root",
    unpublishedModuleSettings
  )
  .aggregate(
    test,
    `schema-check`,
    base,
    `base-v1`,
    `base-v2`,
    `journal-base`,
    `journal-v1`,
    `journal-v2`,
    `snapshot-base`,
    `snapshot-v1`,
    `snapshot-v2`,
    `state-base`,
    `state-v1`,
    `state-v2`,
    benchmark,
    example
  )

// --- Custom commands
addCommandAlias("lint", ";scalafmtCheck;test:scalafmtCheck;scalafmtSbtCheck;scalafixAll --check;checkModuleBoundaries")
addCommandAlias("fmt", ";scalafmtAll;scalafmtSbt;scalafix RemoveUnused")
