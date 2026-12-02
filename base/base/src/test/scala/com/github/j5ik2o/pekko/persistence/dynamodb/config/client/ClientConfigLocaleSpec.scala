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
package com.github.j5ik2o.pekko.persistence.dynamodb.config.client

import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.v1.{ ClientConfiguration, Protocol }
import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.v2.DynamoDBClientV2Config
import com.typesafe.config.{ Config, ConfigFactory }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.Locale

final class ClientConfigLocaleSpec extends AnyFreeSpec with Matchers {

  private val TurkishLocale: Locale = Locale.forLanguageTag("tr-TR")

  private val baseV1ClientConfig: Config =
    ConfigFactory.defaultReference().getConfig("j5ik2o.dynamo-db-defaults.dynamo-db-client.v1.client-configuration")

  private val baseV2ClientConfig: Config =
    ConfigFactory.defaultReference().getConfig("j5ik2o.dynamo-db-defaults.dynamo-db-client.v2")

  private def withDefaultLocale[A](locale: Locale)(body: => A): A = {
    val saved        = Locale.getDefault
    val savedDisplay = Locale.getDefault(Locale.Category.DISPLAY)
    val savedFormat  = Locale.getDefault(Locale.Category.FORMAT)
    Locale.setDefault(locale)
    try body
    finally {
      Locale.setDefault(saved)
      Locale.setDefault(Locale.Category.DISPLAY, savedDisplay)
      Locale.setDefault(Locale.Category.FORMAT, savedFormat)
    }
  }

  private def v1ConfigWith(overrides: String): ClientConfiguration = {
    val config = ConfigFactory.parseString(overrides).withFallback(baseV1ClientConfig)
    ClientConfiguration.fromConfig(config, classNameValidation = false)
  }

  private def v2ConfigWith(overrides: String): DynamoDBClientV2Config = {
    val config = ConfigFactory.parseString(overrides).withFallback(baseV2ClientConfig)
    DynamoDBClientV2Config.fromConfig(config, classNameValidation = false, legacyConfigFormat = false)
  }

  "ClientConfiguration" - {
    "parses retry-mode and protocol independent of the default locale (tr-TR)" in {
      withDefaultLocale(TurkishLocale) {
        "i".toUpperCase shouldBe "\u0130"

        Seq(
          "adaptive" -> RetryMode.ADAPTIVE,
          "Adaptive" -> RetryMode.ADAPTIVE,
          "ADAPTIVE" -> RetryMode.ADAPTIVE,
          "standard" -> RetryMode.STANDARD,
          "legacy"   -> RetryMode.LEGACY
        ).foreach { case (raw, expected) =>
          withClue(s"v1 retry-mode=$raw: ") {
            v1ConfigWith(s"""retry-mode = "$raw"""").retryMode shouldBe Some(expected)
          }
        }

        Seq(
          "http"  -> Protocol.HTTP,
          "Http"  -> Protocol.HTTP,
          "HTTP"  -> Protocol.HTTP,
          "https" -> Protocol.HTTPS,
          "Https" -> Protocol.HTTPS,
          "HTTPS" -> Protocol.HTTPS
        ).foreach { case (raw, expected) =>
          withClue(s"v1 protocol=$raw: ") {
            v1ConfigWith(s"""protocol = "$raw"""").protocol shouldBe Some(expected)
          }
        }
      }
    }
  }

  "DynamoDBClientV2Config" - {
    "parses retry-mode independent of the default locale (tr-TR)" in {
      withDefaultLocale(TurkishLocale) {
        "i".toUpperCase shouldBe "\u0130"

        Seq(
          "adaptive" -> RetryMode.ADAPTIVE,
          "Adaptive" -> RetryMode.ADAPTIVE,
          "ADAPTIVE" -> RetryMode.ADAPTIVE,
          "standard" -> RetryMode.STANDARD,
          "legacy"   -> RetryMode.LEGACY
        ).foreach { case (raw, expected) =>
          withClue(s"v2 retry-mode=$raw: ") {
            v2ConfigWith(s"""retry-mode = "$raw"""").retryMode shouldBe Some(expected)
          }
        }
      }
    }
  }
}
