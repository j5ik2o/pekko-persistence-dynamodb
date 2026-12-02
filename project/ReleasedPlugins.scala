import releasedplugins.ReleasedPluginsRetry
import sbt._
import sbt.Keys._
import sbt.librarymanagement.{ ModuleDescriptorConfiguration, UnresolvedWarningConfiguration, UpdateConfiguration }

import scala.collection.mutable.ArrayBuffer

/** The published journal-v2 and snapshot-v2 of earlier releases, which `ReleasedRowsMigrationSpec` runs in a separate
  * JVM to write the rows that the key migration moves (issue #1027).
  *
  * They have the package and the class names of this code base, so they cannot share the test classpath, and a
  * configuration of the project would share its conflict resolution, which drops the modules of this build and raises
  * the other dependencies to the versions of this build. Each release is therefore resolved on its own, as a user of
  * that release resolves it, and passed to the forked test JVM as a system property. Nothing of it reaches the POM.
  */
object ReleasedPlugins {

  val versions: Seq[String] = Seq("1.0.59", "1.3.0", "1.4.0")

  def property(version: String): String = s"pekko-persistence-dynamodb.released-classpath.$version"

  def errorProperty(version: String): String = s"pekko-persistence-dynamodb.released-classpath-error.$version"

  val releasedPluginResolutions: TaskKey[Seq[(String, Either[String, Seq[File]])]] =
    taskKey[Seq[(String, Either[String, Seq[File]])]](
      "The resolution result (runtime classpath or failure reason) for each release in versions."
    )

  val releasedPluginClasspaths: TaskKey[Seq[(String, Seq[File])]] =
    taskKey[Seq[(String, Seq[File])]]("The runtime classpath of the published plugins of each release in versions.")

  private final class CapturingLogger(delegate: sbt.util.Logger) extends sbt.util.Logger {
    private val buffer = ArrayBuffer.empty[(sbt.util.Level.Value, String)]

    override def trace(t: => Throwable): Unit = delegate.trace(t)

    override def success(message: => String): Unit = delegate.success(message)

    override def log(level: sbt.util.Level.Value, message: => String): Unit = {
      val msg = message
      if (level == sbt.util.Level.Warn || level == sbt.util.Level.Error) {
        buffer.synchronized {
          buffer += (level -> msg)
        }
      } else {
        delegate.log(level, msg)
      }
    }

    def capturedWarningsAndErrors: Seq[String] =
      buffer.synchronized {
        buffer.map(_._2).toVector
      }

    def replayToDelegate(): Unit = {
      val entries = buffer.synchronized(buffer.toVector)
      entries.foreach { case (level, msg) => delegate.log(level, msg) }
    }
  }

  lazy val settings: Seq[Def.Setting[_]] = Seq(
    releasedPluginResolutions := {
      val lm     = dependencyResolution.value
      val log    = streams.value.log
      val org    = organization.value
      val smi    = scalaModuleInfo.value
      val types  = classpathTypes.value
      val policy = ReleasedPluginsRetry.DefaultPolicy
      versions.map { version =>
        val descriptor = lm.moduleDescriptor(
          ModuleDescriptorConfiguration(ModuleID(org, s"released-plugins-$version", "0"), ModuleInfo("released"))
            .withScalaModuleInfo(smi)
            .withDependencies(
              Vector(
                org %% "pekko-persistence-dynamodb-journal-v2"  % version,
                org %% "pekko-persistence-dynamodb-snapshot-v2" % version
              )
            )
        )
        // Retry transient download errors (HTTP 429, 5xx, timeouts) with exponential backoff and jitter (issue #1057).
        // A release that still does not resolve leaves its classpath property unset and propagates the failure reason
        // through errorProperty so other suites still run and ReleasedRowsMigrationSpec reports the underlying cause.
        var lastLogger: Option[CapturingLogger] = None
        val result = ReleasedPluginsRetry.retry(
          policy = policy,
          onRetry = (attempt, _, delayMillis) =>
            log.warn(
              s"retrying published plugins resolution for $version (attempt $attempt/${policy.maxAttempts}) " +
              s"in ${delayMillis}ms after transient failure"
            )
        ) { _ =>
          val attemptLogger = new CapturingLogger(log)
          lastLogger = Some(attemptLogger)
          lm.update(descriptor, UpdateConfiguration(), UnresolvedWarningConfiguration(), attemptLogger) match {
            case Right(report) =>
              Right(
                report
                  .select(configurationFilter("compile"), moduleFilter(), artifactFilter(`type` = types)).distinct
              )
            case Left(warning) =>
              val messages =
                attemptLogger.capturedWarningsAndErrors ++
                warning.resolveException.messages ++
                ReleasedPluginsRetry.throwableMessages(warning.resolveException)
              val fallback =
                Option(warning.resolveException.getMessage)
                  .filter(_.trim.nonEmpty)
                  .getOrElse(warning.resolveException.getClass.getName)
              val reason = ReleasedPluginsRetry.summarizeFailure(messages, fallback)
              val transient =
                ReleasedPluginsRetry.isTransientFailure(reason) ||
                ReleasedPluginsRetry.isTransientThrowable(warning.resolveException)
              Left(ReleasedPluginsRetry.FailureDetail(reason, transient))
          }
        }
        result.value match {
          case Right(jars) =>
            if (result.attempts > 1) {
              log.info(s"the published plugins of $version resolved on attempt ${result.attempts}")
            }
            version -> Right(jars)
          case Left(failure) =>
            lastLogger.foreach(_.replayToDelegate())
            log.warn(
              s"the published plugins of $version did not resolve after ${result.attempts} attempt(s): ${failure.reason}"
            )
            version -> Left(failure.reason)
        }
      }
    },
    releasedPluginClasspaths := releasedPluginResolutions.value.collect { case (version, Right(jars)) =>
      version -> jars
    },
    Test / javaOptions ++= releasedPluginResolutions.value.map {
      case (version, Right(jars)) =>
        s"-D${property(version)}=${jars.map(_.getAbsolutePath).mkString(java.io.File.pathSeparator)}"
      case (version, Left(reason)) =>
        s"-D${errorProperty(version)}=${ReleasedPluginsRetry.sanitizeSystemPropertyValue(reason)}"
    }
  )
}
