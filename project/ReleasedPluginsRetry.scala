package releasedplugins

import java.io.EOFException
import java.net.{ SocketException, SocketTimeoutException }
import scala.annotation.tailrec
import scala.util.control.NonFatal
import scala.util.matching.Regex

// Compiled twice: by the sbt meta-build for ReleasedPlugins, and by the schema-check tests on every Scala
// version in the cross build, so it uses only the standard library.
object ReleasedPluginsRetry {

  final case class RetryPolicy(
      maxAttempts: Int,
      initialDelayMillis: Long,
      maxDelayMillis: Long,
      jitterRatio: Double
  ) {
    require(maxAttempts >= 1, s"maxAttempts must be >= 1, got $maxAttempts")
    require(initialDelayMillis >= 0L, s"initialDelayMillis must be >= 0, got $initialDelayMillis")
    require(
      maxDelayMillis >= initialDelayMillis,
      s"maxDelayMillis ($maxDelayMillis) must be >= initialDelayMillis ($initialDelayMillis)"
    )
    require(jitterRatio >= 0.0 && jitterRatio <= 1.0, s"jitterRatio must be in [0.0, 1.0], got $jitterRatio")
  }

  val DefaultPolicy: RetryPolicy = RetryPolicy(
    maxAttempts = 4,
    initialDelayMillis = 2000L,
    maxDelayMillis = 30000L,
    jitterRatio = 0.25
  )

  final case class FailureDetail(reason: String, transient: Boolean)

  final case class RetryResult[A](
      value: Either[FailureDetail, A],
      attempts: Int,
      delaysMillis: Vector[Long]
  )

  private val TransientPattern: Regex =
    """(?i)(?:(?:http(?:\s+response)?\s+code|status(?:\s+code)?)\s*[:=]?\s*(?:429|5\d\d)\b|\bhttp\s+(?:429|5\d\d)\b|\b429\s+too\s+many\s+requests\b|\btoo\s+many\s+requests\b|\b(?:500|502|503|504)\s+(?:internal\s+server\s+error|bad\s+gateway|service\s+unavailable|gateway\s+timeout)\b|timed\s*out|connection\s+reset|unexpected\s+end\s+of\s+file|sockettimeoutexception)""".r

  private val SpecificDiagnosticPattern: Regex =
    """(?i)(?:download\s+error|not\s+found|(?:http(?:\s+response)?\s+code|status(?:\s+code)?)\s*[:=]?\s*\d{3}\b|\bhttp\s+\d{3}\b|unauthorized|forbidden|checksum|timed\s*out|connection\s+reset|connection\s+refused|unknown\s+host|unresolved\s+dependency)""".r

  private val MaxCauseDepth = 16

  def isTransientFailure(message: String): Boolean =
    message != null && TransientPattern.findFirstIn(message).isDefined

  def isTransientThrowable(throwable: Throwable): Boolean = {
    val chain = causeChain(throwable)
    chain.exists {
      case _: SocketTimeoutException | _: SocketException | _: EOFException => true
      case other                                                            => isTransientFailure(other.getMessage)
    }
  }

  def throwableMessages(throwable: Throwable): Seq[String] =
    causeChain(throwable).flatMap { t =>
      val msg = Option(t.getMessage).map(_.trim).filter(_.nonEmpty)
      msg.map(m => s"${t.getClass.getSimpleName}: $m").orElse(Some(t.getClass.getName))
    }.distinct

  def computeDelayMillis(attempt: Int, policy: RetryPolicy, randomUnit: Double): Long = {
    val shift = math.max(0, math.min(attempt - 1, 30))
    val exp   = 1L << shift
    val base =
      if (policy.initialDelayMillis == 0L) 0L
      else if (policy.initialDelayMillis > policy.maxDelayMillis / exp) policy.maxDelayMillis
      else math.min(policy.initialDelayMillis * exp, policy.maxDelayMillis)

    val clampedRandom = math.max(0.0, math.min(1.0, randomUnit))
    val factor        = 1.0 + (clampedRandom * 2.0 - 1.0) * policy.jitterRatio
    val jittered      = math.round(base.toDouble * factor)
    math.max(0L, math.min(policy.maxDelayMillis, jittered))
  }

  def summarizeFailure(messages: Seq[String], fallback: String): String = {
    val lines              = splitLines(messages)
    val transientLines     = lines.filter(isTransientFailure)
    val downloadErrorLines = lines.filter(_.toLowerCase.contains("download error"))
    val selected =
      if (transientLines.nonEmpty) transientLines
      else if (downloadErrorLines.nonEmpty) downloadErrorLines
      else if (lines.nonEmpty) lines
      else splitLines(Seq(Option(fallback).getOrElse("unknown resolution failure")))
    sanitizeSystemPropertyValue(selected.mkString("; "))
  }

  def sanitizeSystemPropertyValue(value: String, maxLength: Int = 400): String = {
    val collapsed = collapseWhitespace(Option(value).getOrElse(""))
    if (maxLength <= 0) ""
    else if (collapsed.length <= maxLength) collapsed
    else if (maxLength <= 3) collapsed.take(maxLength)
    else collapsed.take(maxLength - 3) + "..."
  }

  def classifyResolutionFailure(
      resolveMessages: Seq[String],
      capturedLogMessages: Seq[String],
      fallback: String,
      throwable: Option[Throwable] = None
  ): FailureDetail = {
    val resolveLines = splitLines(resolveMessages)
    val effectiveMessages =
      if (hasSpecificDiagnostic(resolveLines)) resolveLines
      else capturedLogMessages ++ resolveMessages
    val reason    = summarizeFailure(effectiveMessages, fallback)
    val transient = isTransientFailure(reason) || throwable.exists(isTransientThrowable)
    FailureDetail(reason, transient)
  }

  def failureFromThrowable(throwable: Throwable): FailureDetail = {
    val messages  = throwableMessages(throwable)
    val reason    = summarizeFailure(messages, throwable.getClass.getName)
    val transient = isTransientThrowable(throwable) || isTransientFailure(reason)
    FailureDetail(reason, transient)
  }

  def retry[A](
      policy: RetryPolicy,
      sleep: Long => Unit = Thread.sleep,
      nextRandom: () => Double = () => scala.util.Random.nextDouble(),
      onRetry: (Int, FailureDetail, Long) => Unit = (_, _, _) => ()
  )(attemptAction: Int => Either[FailureDetail, A]): RetryResult[A] = {
    @tailrec
    def loop(attempt: Int, delays: Vector[Long]): RetryResult[A] = {
      val outcome =
        try attemptAction(attempt)
        catch {
          case NonFatal(e) => Left(failureFromThrowable(e))
        }
      outcome match {
        case Right(value) =>
          RetryResult(Right(value), attempt, delays)
        case Left(failure) if !failure.transient || attempt >= policy.maxAttempts =>
          RetryResult(Left(failure), attempt, delays)
        case Left(failure) =>
          val delay = computeDelayMillis(attempt, policy, nextRandom())
          onRetry(attempt, failure, delay)
          sleep(delay)
          loop(attempt + 1, delays :+ delay)
      }
    }

    loop(attempt = 1, delays = Vector.empty)
  }

  private def causeChain(throwable: Throwable): Vector[Throwable] = {
    @tailrec
    def loop(current: Throwable, acc: Vector[Throwable]): Vector[Throwable] =
      if (current == null || acc.size >= MaxCauseDepth || acc.exists(_ eq current)) acc
      else loop(current.getCause, acc :+ current)

    loop(throwable, Vector.empty)
  }

  private def splitLines(messages: Seq[String]): Seq[String] =
    messages
      .flatMap(m => Option(m).toSeq.flatMap(_.split("\\r?\\n|\\r")))
      .map(collapseWhitespace)
      .filter(_.nonEmpty)
      .distinct

  private def hasSpecificDiagnostic(lines: Seq[String]): Boolean =
    lines.exists(line => isTransientFailure(line) || SpecificDiagnosticPattern.findFirstIn(line).isDefined)

  private def collapseWhitespace(value: String): String =
    value.replaceAll("\\s+", " ").trim
}
