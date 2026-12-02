package com.github.j5ik2o.pekko.persistence.dynamodb.schemacheck

import java.net.SocketTimeoutException

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import releasedplugins.ReleasedPluginsRetry
import releasedplugins.ReleasedPluginsRetry.{ FailureDetail, RetryPolicy }

final class ReleasedPluginsRetrySpec extends AnyFreeSpec with Matchers {

  private val fastPolicy = RetryPolicy(
    maxAttempts = 4,
    initialDelayMillis = 100L,
    maxDelayMillis = 250L,
    jitterRatio = 0.25
  )

  "isTransientFailure" - {
    "classifies HTTP 429, 5xx, timeout, and connection reset messages as transient" in {
      val transientMessages = Seq(
        "download error: Caught java.io.IOException (Server returned HTTP response code: 429 for URL: https://repo1.maven.org/maven2/x.pom)",
        "download error: Caught java.io.IOException (Server returned HTTP response code: 503 for URL: https://repo1.maven.org/maven2/x.pom)",
        "Server returned HTTP response code: 500 for URL: https://repo1.maven.org/maven2/x.pom",
        "Server returned HTTP response code: 502 for URL: https://repo1.maven.org/maven2/x.pom",
        "Server returned HTTP response code: 504 for URL: https://repo1.maven.org/maven2/x.pom",
        "HTTP 429 Too Many Requests",
        "download error: Caught java.net.SocketTimeoutException (Read timed out)",
        "download error: Caught java.net.SocketException (Connection reset)"
      )
      transientMessages.foreach { msg =>
        withClue(s"message: $msg -> ") {
          ReleasedPluginsRetry.isTransientFailure(msg) shouldBe true
        }
      }
    }

    "classifies 404, 403, and generic non-transient errors as permanent" in {
      val permanentMessages = Seq(
        "not found: https://repo1.maven.org/maven2/com/example/missing_3/9.9.9/missing_3-9.9.9.pom",
        "Server returned HTTP response code: 404 for URL: https://repo1.maven.org/maven2/x.pom",
        "Server returned HTTP response code: 403 for URL: https://repo1.maven.org/maven2/x.pom",
        "Error downloading com.example:missing_3:9.9.9"
      )
      permanentMessages.foreach { msg =>
        withClue(s"message: $msg -> ") {
          ReleasedPluginsRetry.isTransientFailure(msg) shouldBe false
        }
      }
    }
  }

  "computeDelayMillis" - {
    "applies exponential backoff with jitter and caps at maxDelayMillis" in {
      // randomUnit = 0.5 produces jitter factor 1.0 (exact base delay).
      ReleasedPluginsRetry.computeDelayMillis(1, fastPolicy, 0.5) shouldBe 100L
      ReleasedPluginsRetry.computeDelayMillis(2, fastPolicy, 0.5) shouldBe 200L
      ReleasedPluginsRetry.computeDelayMillis(3, fastPolicy, 0.5) shouldBe 250L
      ReleasedPluginsRetry.computeDelayMillis(10, fastPolicy, 0.5) shouldBe 250L

      // randomUnit = 0.0 -> -25% jitter, randomUnit = 1.0 -> +25% jitter (still capped at maxDelayMillis).
      ReleasedPluginsRetry.computeDelayMillis(1, fastPolicy, 0.0) shouldBe 75L
      ReleasedPluginsRetry.computeDelayMillis(1, fastPolicy, 1.0) shouldBe 125L
      ReleasedPluginsRetry.computeDelayMillis(3, fastPolicy, 1.0) shouldBe 250L
    }
  }

  "retry" - {
    "retries transient HTTP 429 failures and succeeds when a later attempt succeeds" in {
      val slept = scala.collection.mutable.ArrayBuffer.empty[Long]
      val result = ReleasedPluginsRetry.retry(
        policy = fastPolicy,
        sleep = slept += _,
        nextRandom = () => 0.5
      ) { attempt =>
        if (attempt < 3) {
          val reason = "download error: Caught java.io.IOException (Server returned HTTP response code: 429)"
          Left(FailureDetail(reason, ReleasedPluginsRetry.isTransientFailure(reason)))
        } else {
          Right("resolved-classpath")
        }
      }

      result.value shouldBe Right("resolved-classpath")
      result.attempts shouldBe 3
      result.delaysMillis shouldBe Vector(100L, 200L)
      slept.toVector shouldBe Vector(100L, 200L)
    }

    "retries thrown SocketTimeoutException and succeeds on a later attempt" in {
      val slept = scala.collection.mutable.ArrayBuffer.empty[Long]
      val result = ReleasedPluginsRetry.retry(
        policy = fastPolicy,
        sleep = slept += _,
        nextRandom = () => 0.5
      ) { attempt =>
        if (attempt == 1) throw new SocketTimeoutException("Read timed out")
        else Right("ok")
      }

      result.value shouldBe Right("ok")
      result.attempts shouldBe 2
      slept.toVector shouldBe Vector(100L)
    }

    "stops immediately without sleeping on a permanent error" in {
      val slept  = scala.collection.mutable.ArrayBuffer.empty[Long]
      val reason = "not found: https://repo1.maven.org/maven2/com/example/missing_3/9.9.9/missing_3-9.9.9.pom"
      val result = ReleasedPluginsRetry.retry(
        policy = fastPolicy,
        sleep = slept += _,
        nextRandom = () => 0.5
      ) { _ =>
        Left(FailureDetail(reason, ReleasedPluginsRetry.isTransientFailure(reason)))
      }

      result.value shouldBe Left(FailureDetail(reason, transient = false))
      result.attempts shouldBe 1
      result.delaysMillis shouldBe empty
      slept shouldBe empty
    }

    "stops at maxAttempts on persistent HTTP 429 and propagates the failure reason" in {
      val slept = scala.collection.mutable.ArrayBuffer.empty[Long]
      val reason =
        "download error: Caught java.io.IOException (Server returned HTTP response code: 429 for URL: https://repo1.maven.org/x.pom)"
      val result = ReleasedPluginsRetry.retry(
        policy = fastPolicy,
        sleep = slept += _,
        nextRandom = () => 0.5
      ) { _ =>
        Left(FailureDetail(reason, ReleasedPluginsRetry.isTransientFailure(reason)))
      }

      result.value match {
        case Left(detail) =>
          detail.transient shouldBe true
          detail.reason should include("HTTP response code: 429")
        case Right(other) =>
          fail(s"expected Left, got Right($other)")
      }
      result.attempts shouldBe fastPolicy.maxAttempts
      result.delaysMillis shouldBe Vector(100L, 200L, 250L)
      slept.toVector shouldBe Vector(100L, 200L, 250L)
    }
  }

  "summarizeFailure and sanitizeSystemPropertyValue" - {
    "extracts the underlying HTTP 429 line when the fallback message only says Error downloading" in {
      val summary = ReleasedPluginsRetry.summarizeFailure(
        messages = Seq(
          "  download error: Caught java.io.IOException (Server returned HTTP response code: 429 for URL: https://repo1.maven.org/x.pom)",
          "  not found: /local/ivy/x.pom"
        ),
        fallback = "Error downloading"
      )
      summary should include("HTTP response code: 429")
      ReleasedPluginsRetry.isTransientFailure(summary) shouldBe true
    }

    "collapses newlines and caps length for JVM system property propagation" in {
      val raw       = "line 1\n  line 2\r\n" + ("x" * 500)
      val sanitized = ReleasedPluginsRetry.sanitizeSystemPropertyValue(raw, maxLength = 80)
      sanitized should not include "\n"
      sanitized should not include "\r"
      sanitized.length should be <= 80
    }
  }

  "DefaultPolicy" - {
    "retries multiple times with bounded backoff and jitter" in {
      ReleasedPluginsRetry.DefaultPolicy.maxAttempts should be >= 3
      ReleasedPluginsRetry.DefaultPolicy.initialDelayMillis should be > 0L
      ReleasedPluginsRetry.DefaultPolicy.maxDelayMillis should be >= ReleasedPluginsRetry.DefaultPolicy.initialDelayMillis
      ReleasedPluginsRetry.DefaultPolicy.jitterRatio should be > 0.0
      ReleasedPluginsRetry.DefaultPolicy.jitterRatio should be <= 1.0
    }
  }
}
