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

import org.apache.pekko.stream.OverflowStrategy
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.util.Locale
import scala.collection.mutable
import scala.util.Random

object QueueOverflowStrategySettingSpec {

  /** The notice for `dropnew`, word for word as section 3.4 of the 1.5.0 design writes it. */
  val DropNewNotice: String =
    "queue-overflow-strategy = \"dropnew\" keeps the same meaning in pekko-persistence-dynamodb 2.0.0, so you do not need to change this setting. Pekko deprecates OverflowStrategy.dropNew, which 1.x uses for this value, and 2.0.0 uses Source.queue(n), which Pekko documents as having the same semantics."

  /** The names that 1.4.0 compared a value with: `getSimpleName` of the six strategies of Pekko. */
  val OldNames: Seq[String] = Seq("DropHead", "DropTail", "DropBuffer", "DropNew", "Fail", "Backpressure")

  /** The matching of 1.4.0 (`JournalPluginConfig.fromConfig`), with the default locale it used as an argument. */
  def old(value: String, locale: Locale): Option[String] =
    OldNames.find(name => value.toLowerCase(locale) == name.toLowerCase(locale))

  val English: Locale      = Locale.forLanguageTag("en")
  val Turkish: Locale      = Locale.forLanguageTag("tr")
  val Azerbaijani: Locale  = Locale.forLanguageTag("az")
  val Locales: Seq[Locale] = Seq(English, Turkish, Azerbaijani)

  val Kelvin: String         = 0x212a.toChar.toString // KELVIN SIGN, lowercased to an ASCII k in every locale
  val DottedCapitalI: String = 0x130.toChar.toString  // LATIN CAPITAL LETTER I WITH DOT ABOVE
  val DotlessSmallI: String  = 0x131.toChar.toString  // LATIN SMALL LETTER DOTLESS I

  def isAscii(value: String): Boolean = value.forall(_ < 0x80)

  def show(value: String): String =
    value.map(c => if (c >= 0x20 && c < 0x7f) c.toString else f"<U+${c.toInt}%04X>").mkString("\"", "", "\"")

  /** The values that every run checks, before the generated ones. */
  val FixedInputs: Seq[String] = Seq(
    "",
    " ",
    "\t",
    " fail",
    "fail ",
    " fail ",
    "dropne",
    "dropnew2",
    "dropnew",
    "DropNew",
    "DROPNEW",
    "fail",
    "FAIL",
    "Fail",
    "FA" + DottedCapitalI + "L",
    "fa" + DotlessSmallI + "l",
    "drophead",
    "DROPTAIL",
    "dropBuffer",
    "backpressure",
    "Backpressure",
    "bac" + Kelvin + "pressure",
    "BAC" + Kelvin + "PRESSURE",
    "\u65e5\u672c",
    "fail\u00e9"
  )

  private val noise: Seq[String] =
    Seq("a", "e", "i", "I", "k", "K", "p", "z", " ", "-", "_", "0", "\u00e9", "\u03a3", "\u00df", "\u65e5") ++
    Seq(Kelvin, DottedCapitalI, DotlessSmallI)

  /** A name of the six with each letter in a random case; an `i` becomes one of `i`, `I`, `ı`, `İ`, and a `k` is
    * sometimes the Kelvin sign.
    */
  private def spelled(name: String, rnd: Random): String =
    name.map { c =>
      c.toLower match {
        case 'i'                        => Seq("i", "I", DotlessSmallI, DottedCapitalI)(rnd.nextInt(4))
        case 'k' if rnd.nextInt(3) == 0 => Kelvin
        case lower                      => if (rnd.nextBoolean()) lower.toString else lower.toUpper.toString
      }
    }.mkString

  def generated(rnd: Random): String = {
    val name = OldNames(rnd.nextInt(OldNames.size))
    rnd.nextInt(10) match {
      case n if n < 6 => spelled(name, rnd)
      case 6 => // one character more
        val s = spelled(name, rnd)
        val i = rnd.nextInt(s.length + 1)
        s.take(i) + noise(rnd.nextInt(noise.size)) + s.drop(i)
      case 7 => // one character less
        val s = spelled(name, rnd)
        val i = rnd.nextInt(s.length)
        s.take(i) + s.drop(i + 1)
      case 8 => // white space around, or white space only
        val space = Seq(" ", "\t", "  ")
        if (rnd.nextInt(4) == 0) space(rnd.nextInt(space.size))
        else
          (if (rnd.nextBoolean()) space(rnd.nextInt(space.size)) else "") + spelled(name, rnd) +
          (if (rnd.nextBoolean()) space(rnd.nextInt(space.size)) else " ")
      case _ => // anything, mostly Unicode
        Seq.fill(rnd.nextInt(8))(noise(rnd.nextInt(noise.size))).mkString
    }
  }

  def random(seed: Long): Random = new Random(new java.util.SplittableRandom(seed).nextLong())

  /** The fixed values with every locale, then generated values with a random locale. */
  val Inputs: Seq[(String, Locale)] =
    FixedInputs.flatMap(value => Locales.map(value -> _)) ++
    (0 until 4000).map { i =>
      val rnd = random(0x150L + i)
      generated(rnd) -> Locales(rnd.nextInt(Locales.size))
    }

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

  /** The six values of `queue-overflow-strategy`, each with the type of PPD that it selects (design of 2.0.0, section
    * 4.7). `name` of a type is the value as the setting writes it, in lower case.
    */
  val Types: Seq[(String, QueueOverflowStrategy)] = Seq(
    "drophead"     -> QueueOverflowStrategy.DropHead,
    "droptail"     -> QueueOverflowStrategy.DropTail,
    "dropbuffer"   -> QueueOverflowStrategy.DropBuffer,
    "dropnew"      -> QueueOverflowStrategy.DropNew,
    "fail"         -> QueueOverflowStrategy.Fail,
    "backpressure" -> QueueOverflowStrategy.Backpressure
  )

  /** A name that 1.4.0 used, as `name` of the type of PPD writes it. */
  def settingName(oldName: String): String = oldName.toLowerCase(Locale.ROOT)

  def chosenName(answer: Either[String, (QueueOverflowStrategy, Option[String])]): Option[String] =
    answer.toOption.map(_._1.name)
}

/** `queue-overflow-strategy` of 1.5.0 (design sections 3.4, 3.5, 6.1 I2 and I3, tests T1 to T3). Since stage 1 of 2.0.0
  * (design section 4.7), `parse` returns a type of PPD, [[QueueOverflowStrategy]], instead of a strategy of Pekko,
  * because Pekko 2.0 has no strategy for `dropnew`.
  *
  * The expected answers come from the matching of 1.4.0, copied into [[QueueOverflowStrategySettingSpec.old]] with the
  * locale as an argument, never from the expression that the implementation uses.
  */
final class QueueOverflowStrategySettingSpec extends AnyFreeSpec with Matchers {
  import QueueOverflowStrategySettingSpec._

  "QueueOverflowStrategySetting.parse" - {

    "T1: agrees with the matching of 1.4.0 except for an I or a dotted capital I under Turkish or Azerbaijani" in {
      val premiseP1  = mutable.Map.empty[String, Int].withDefaultValue(0)
      var gained     = 0 // 1.4.0 refused, 1.5.0 accepts: Turkish or Azerbaijani and an I
      var lost       = 0 // 1.4.0 accepted, 1.5.0 refuses: Turkish or Azerbaijani and a dotted capital I
      var kelvinBoth = 0 // the Kelvin sign, and both versions choose Backpressure
      Inputs.foreach { case (value, locale) =>
        withClue(s"value ${show(value)}, locale $locale:") {
          val before = old(value, locale).map(settingName)
          val answer = QueueOverflowStrategySetting.parse(value)
          val after  = chosenName(answer)

          // P1: a value of ASCII only that 1.4.0 accepted is accepted, with the same strategy
          if (before.isDefined && isAscii(value)) {
            premiseP1(before.get) += 1
            after shouldBe before
          }

          // P2: the answers differ only under Turkish or Azerbaijani, for a value with an I or a dotted capital I
          if (after != before) {
            Seq(Turkish, Azerbaijani) should contain(locale)
            assert(value.contains("I") || value.contains(DottedCapitalI))
            if (before.isEmpty && value.contains("I")) gained += 1
            if (after.isEmpty && value.contains(DottedCapitalI)) lost += 1
          }

          if (value.contains(Kelvin) && before.contains("backpressure") && after.contains("backpressure"))
            kelvinBoth += 1

          answer match {
            // P3: the notice comes with DropNew only, and it is the text of section 3.4
            case Right((strategy, notice)) =>
              if (strategy == QueueOverflowStrategy.DropNew) notice shouldBe Some(DropNewNotice)
              else notice shouldBe None
            // P4: the refusal names the value and the six values that are accepted
            case Left(message) =>
              message should include(value)
              Seq("drophead", "droptail", "dropbuffer", "dropnew", "fail", "backpressure").foreach { name =>
                message.toLowerCase(Locale.ROOT) should include(name)
              }
          }
        }
      }
      info(
        s"${Inputs.size} inputs; P1 premise per name " +
        s"${OldNames.map(settingName).map(n => s"$n ${premiseP1(n)}").mkString(", ")}; " +
        s"gained $gained, lost $lost, Kelvin with Backpressure in both $kelvinBoth"
      )
      withClue(s"P1 premise per name $premiseP1:") {
        OldNames.foreach(name => premiseP1(settingName(name)) should be >= 1)
      }
      withClue("1.4.0 refused and 1.5.0 accepts (an I under tr or az):")(gained should be >= 1)
      withClue("1.4.0 accepted and 1.5.0 refuses (a dotted capital I under tr or az):")(lost should be >= 1)
      withClue("the Kelvin sign, Backpressure in both versions:")(kelvinBoth should be >= 1)
    }

    "T1: refuses or accepts the fixed values as the design says" in {
      chosenName(QueueOverflowStrategySetting.parse("dropnew")) shouldBe Some("dropnew")
      QueueOverflowStrategySetting.parse("FA" + DottedCapitalI + "L") shouldBe a[Left[_, _]]
      chosenName(QueueOverflowStrategySetting.parse("bac" + Kelvin + "pressure")) shouldBe Some("backpressure")
      Seq(" fail", "fail ", "", "dropne", "dropnew2").foreach { value =>
        withClue(show(value))(QueueOverflowStrategySetting.parse(value) shouldBe a[Left[_, _]])
      }
    }

    "returns each of the six types of PPD for its value in any case, with the notice for dropnew only" in {
      Types.foreach { case (value, strategy) =>
        withClue(s"value $value:") {
          strategy.name shouldBe value
          val notice = if (value == "dropnew") Some(DropNewNotice) else None
          Seq(value, value.toUpperCase(Locale.ROOT), value.capitalize).foreach { written =>
            withClue(s"written ${show(written)}:") {
              QueueOverflowStrategySetting.parse(written) shouldBe Right((strategy, notice))
            }
          }
        }
      }
      Types.map(_._2).distinct should have size 6
      Types.map(_._1) shouldBe OldNames.map(settingName)
    }

    "T2: gives the same answers whatever the default locale of the JVM is" in {
      val values = Inputs.map(_._1).distinct
      val before = Locale.getDefault
      val answers = Locales.map { locale =>
        withDefaultLocale(locale) {
          // the default locale is in effect: under Turkish an I lowercases to a dotless i
          if (locale == Turkish) "I".toLowerCase shouldBe DotlessSmallI
          values.map(QueueOverflowStrategySetting.parse)
        }
      }
      Locale.getDefault shouldBe before
      values.indices.foreach { i =>
        withClue(s"value ${show(values(i))}:") {
          answers(1)(i) shouldBe answers(0)(i)
          answers(2)(i) shouldBe answers(0)(i)
        }
      }
    }

    "T3: the notice for dropnew says that the value keeps its meaning in 2.0.0 and recommends nothing else" in {
      val notice = QueueOverflowStrategySetting.parse("dropnew").toOption.flatMap(_._2)
      notice shouldBe Some(DropNewNotice)
      Seq("2.0.0", "same meaning", "do not need to change").foreach(text => notice.get should include(text))
      Seq("backpressure", "JournalWriteQueueBusyException", "stops working").foreach { text =>
        notice.get.toLowerCase(Locale.ROOT) should not include text.toLowerCase(Locale.ROOT)
      }
    }
  }

  "the names that the matching of 1.4.0 used" - {
    "are getSimpleName of the five strategies that Pekko does not deprecate, and DropNew (holds on 1.4.0)" in {
      Seq(
        OverflowStrategy.dropHead,
        OverflowStrategy.dropTail,
        OverflowStrategy.dropBuffer,
        OverflowStrategy.fail,
        OverflowStrategy.backpressure
      ).map(_.getClass.getSimpleName) shouldBe OldNames.filterNot(_ == "DropNew")
    }
  }
}
