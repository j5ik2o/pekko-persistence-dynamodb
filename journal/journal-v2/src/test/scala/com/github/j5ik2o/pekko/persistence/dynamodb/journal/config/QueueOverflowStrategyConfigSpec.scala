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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal.config

import ch.qos.logback.classic.{ Level, Logger => LogbackLogger }
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.typesafe.config.{ Config, ConfigFactory }
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import java.util.Locale
import scala.jdk.CollectionConverters._

object QueueOverflowStrategyConfigSpec {

  /** The notice for `dropnew`, word for word as section 3.4 of the 1.5.0 design writes it. journal-base's
    * `QueueOverflowStrategySettingSpec` pins the same text for `QueueOverflowStrategySetting.parse`.
    */
  val DropNewNotice: String =
    "queue-overflow-strategy = \"dropnew\" keeps the same meaning in pekko-persistence-dynamodb 2.0.0, so you do not need to change this setting. Pekko deprecates OverflowStrategy.dropNew, which 1.x uses for this value, and 2.0.0 uses Source.queue(n), which Pekko documents as having the same semantics."

  private lazy val defaults: Config = ConfigFactory.load().getConfig("j5ik2o.dynamo-db-journal")

  /** The journal configuration of reference.conf with the given settings in front. */
  def journalConfig(settings: String): Config = ConfigFactory.parseString(settings).withFallback(defaults)

  def withDefaultLocale[A](locale: Locale)(body: => A): A = {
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

  /** The events that the logger of `JournalPluginConfig` (`LoggingSupport` names it by `getClass`) receives while
    * `body` runs.
    */
  def logged[A](body: => A): (A, Seq[ILoggingEvent]) = {
    val logger   = LoggerFactory.getLogger(JournalPluginConfig.getClass).asInstanceOf[LogbackLogger]
    val appender = new ListAppender[ILoggingEvent]()
    appender.start()
    logger.addAppender(appender)
    try {
      val result = body
      (result, appender.list.asScala.toList)
    } finally {
      logger.detachAppender(appender)
      appender.stop()
    }
  }

  def warnings(events: Seq[ILoggingEvent]): Seq[String] =
    events.filter(_.getLevel == Level.WARN).map(_.getFormattedMessage)
}

/** What `JournalPluginConfig.fromConfig` does with `queue-overflow-strategy` in 1.5.0 (design sections 3.4 and 3.5;
  * tests T2 and T4). Since stage 1 of 2.0.0 (design section 4.7), `JournalPluginConfig.queueOverflowStrategy` is a type
  * of PPD, [[QueueOverflowStrategy]]; the setting keeps its string values. These tests are in journal-v2 because
  * `fromConfig` checks classes that the test class path of journal-base does not have.
  */
final class QueueOverflowStrategyConfigSpec extends AnyFreeSpec with Matchers {
  import QueueOverflowStrategyConfigSpec._

  private val Turkish = Locale.forLanguageTag("tr")

  private def strategyOf(value: String): QueueOverflowStrategy =
    JournalPluginConfig
      .fromConfig(journalConfig(s"""queue-overflow-strategy = "$value""""))
      .queueOverflowStrategy

  /** The six values of the setting, each with the type that it selects. */
  private val Types: Seq[(String, QueueOverflowStrategy)] = Seq(
    "drophead"     -> QueueOverflowStrategy.DropHead,
    "droptail"     -> QueueOverflowStrategy.DropTail,
    "dropbuffer"   -> QueueOverflowStrategy.DropBuffer,
    "dropnew"      -> QueueOverflowStrategy.DropNew,
    "fail"         -> QueueOverflowStrategy.Fail,
    "backpressure" -> QueueOverflowStrategy.Backpressure
  )

  "queue-overflow-strategy" - {

    "T2: FAIL selects Fail under a Turkish default locale" in {
      val before = Locale.getDefault
      withDefaultLocale(Turkish) {
        "I".toLowerCase shouldBe 0x131.toChar.toString
        strategyOf("FAIL") shouldBe QueueOverflowStrategy.Fail
      }
      Locale.getDefault shouldBe before
    }

    "T2: fail selects Fail under a Turkish default locale (holds on 1.4.0)" in {
      withDefaultLocale(Turkish) {
        strategyOf("fail") shouldBe QueueOverflowStrategy.Fail
      }
    }

    "each string value of the setting, in any case, quoted or not, selects its type" in {
      Types.foreach { case (value, strategy) =>
        Seq(value, value.toUpperCase(Locale.ROOT), value.capitalize).foreach { written =>
          withClue(s"queue-overflow-strategy = $written:") {
            strategyOf(written) shouldBe strategy
            // HOCON also reads the value without quotes, as ConfigHelper of the test module writes it.
            JournalPluginConfig
              .fromConfig(journalConfig(s"queue-overflow-strategy = $written"))
              .queueOverflowStrategy shouldBe strategy
          }
        }
      }
    }

    "the value of reference.conf selects Fail" in {
      JournalPluginConfig.fromConfig(journalConfig("")).queueOverflowStrategy shouldBe QueueOverflowStrategy.Fail
    }

    "copy of JournalPluginConfig keeps the type, and takes each of the six" in {
      val config = JournalPluginConfig.fromConfig(journalConfig("""queue-overflow-strategy = "droptail""""))
      config.copy().queueOverflowStrategy shouldBe QueueOverflowStrategy.DropTail
      Types.foreach { case (_, strategy) =>
        val copied = config.copy(queueOverflowStrategy = strategy)
        copied.queueOverflowStrategy shouldBe strategy
        copied.queueBufferSize shouldBe config.queueBufferSize
      }
    }

    "a value that is not one of the six is refused with the text of QueueOverflowStrategySetting.parse" in {
      val value = "dropne"
      val thrown = the[IllegalArgumentException] thrownBy {
        JournalPluginConfig.fromConfig(journalConfig(s"""queue-overflow-strategy = "$value""""))
      }
      thrown.getMessage shouldBe QueueOverflowStrategySetting.parse(value).left.toOption.get
    }

    "T4: dropnew logs one WARN, the notice of section 3.4" in {
      val (config, events) =
        logged(JournalPluginConfig.fromConfig(journalConfig("""queue-overflow-strategy = "dropnew"""")))
      config.queueOverflowStrategy shouldBe QueueOverflowStrategy.DropNew
      warnings(events) shouldBe Seq(DropNewNotice)
    }

    "T4: the WARN for dropnew is the notice that QueueOverflowStrategySetting.parse returns" in {
      val (_, events) = logged(JournalPluginConfig.fromConfig(journalConfig("""queue-overflow-strategy = "dropnew"""")))
      warnings(events) shouldBe QueueOverflowStrategySetting.parse("dropnew").toOption.flatMap(_._2).toList
    }

    "T4: the capture sees the WARN that fromConfig logs for dropnew (holds on 1.4.0)" in {
      val (_, events) = logged(JournalPluginConfig.fromConfig(journalConfig("""queue-overflow-strategy = "dropnew"""")))
      warnings(events) should not be empty
    }

    "T4: the other five values log no WARN (holds on 1.4.0)" in {
      Seq("drophead", "droptail", "dropbuffer", "fail", "backpressure").foreach { value =>
        withClue(s"queue-overflow-strategy = $value:") {
          val (config, events) =
            logged(JournalPluginConfig.fromConfig(journalConfig(s"""queue-overflow-strategy = "$value"""")))
          config.queueOverflowStrategy.name shouldBe value
          warnings(events) shouldBe empty
        }
      }
    }
  }
}
