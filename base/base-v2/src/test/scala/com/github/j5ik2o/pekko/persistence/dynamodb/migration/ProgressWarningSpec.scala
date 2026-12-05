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
package com.github.j5ik2o.pekko.persistence.dynamodb.migration

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.slf4j.Logger

import java.lang.reflect.Proxy
import java.util.concurrent.{ Callable, CyclicBarrier, Executors, TimeUnit }
import java.util.concurrent.atomic.AtomicInteger
import scala.util.Try

final class ProgressWarningSpec extends AnyWordSpec with Matchers {
  private val message = "event=progress_callback_failed operation=key_verification mode=verify"

  private def logger(write: String => Unit): Logger =
    Proxy
      .newProxyInstance(
        classOf[Logger].getClassLoader,
        Array(classOf[Logger]),
        (_, method, args) => {
          require(method.getName == "warn" && args.length == 1)
          write(args(0).asInstanceOf[String])
          null
        }
      ).asInstanceOf[Logger]

  private def together[A](n: Int)(f: => A): Vector[A] = {
    val start = new CyclicBarrier(n)
    val pool  = Executors.newFixedThreadPool(n)
    try {
      val futures = Vector.fill(n)(pool.submit(new Callable[A] {
        override def call(): A = {
          start.await(10, TimeUnit.SECONDS)
          f
        }
      }))
      futures.map(_.get(10, TimeUnit.SECONDS))
    } finally pool.shutdownNow()
  }

  private val broken: String => Unit = _ => throw new IllegalStateException("private fixture detail")

  "Progress warnings" should {
    "log only after the result and claim one attempt for concurrent notifications" in {
      val calls     = new AtomicInteger()
      val delivered = new AtomicInteger()
      val tracker = new ProgressWarning(
        message,
        () =>
          logger { text =>
            text shouldBe message
            calls.incrementAndGet()
            ()
          }
      )
      val result = tracker.run[String, Int](_ => { delivered.incrementAndGet(); broken("") }) { notify =>
        together(4)(notify("private fixture data"))
        calls.get() shouldBe 0
        delivered.get()
      }
      result shouldBe 4
      calls.get() shouldBe 1
    }

    "handle late notifications and keep concurrent or consecutive runs independent" in {
      val calls   = new AtomicInteger()
      val tracker = new ProgressWarning(message, () => logger(_ => { calls.incrementAndGet(); () }))
      val late    = tracker.run(broken)(notify => () => notify(""))
      calls.get() shouldBe 0
      together(4)(late())
      calls.get() shouldBe 1
      tracker.run[String, Unit](_ => ())(notify => notify(""))
      calls.get() shouldBe 1
      together(2)(tracker.run(broken)(notify => { notify(""); notify("") }))
      calls.get() shouldBe 3
      tracker.run(broken)(notify => notify(""))
      calls.get() shouldBe 4
    }

    "keep the original result and exception when acquiring or writing to the logger fails" in {
      for {
        failAcquire <- Seq(false, true)
        bodyFails <- Seq(false, true)
      } {
        val acquire = new AtomicInteger()
        val writes  = new AtomicInteger()
        val primary = new IllegalStateException("fixture SDK failure")
        val tracker = new ProgressWarning(
          message,
          () => {
            acquire.incrementAndGet()
            if (failAcquire) throw new IllegalStateException("fixture logger lookup")
            logger { _ => writes.incrementAndGet(); throw new IllegalStateException("fixture logger write") }
          }
        )
        val result = Try(tracker.run(broken) { notify =>
          notify(""); notify("")
          acquire.get() shouldBe 0
          if (bodyFails) throw primary
          42
        })
        if (bodyFails) (result.failed.get eq primary) shouldBe true
        else result.get shouldBe 42
        acquire.get() shouldBe 1
        writes.get() shouldBe (if (failAcquire) 0 else 1)
      }
    }

    "leave fatal notification errors and unrelated body exceptions alone" in {
      val calls   = new AtomicInteger()
      val tracker = new ProgressWarning(message, () => { calls.incrementAndGet(); logger(_ => ()) })
      val fatal   = new LinkageError("fixture")
      val failure = new IllegalStateException("fixture")
      val thrown = intercept[LinkageError] {
        tracker.run[String, Unit](s => if (s.isEmpty) broken(s) else throw fatal) { notify =>
          notify(""); notify("fatal")
        }
      }
      (thrown eq fatal) shouldBe true
      (intercept[IllegalStateException](tracker.run(broken)(_ => throw failure)) eq failure) shouldBe true
      calls.get() shouldBe 0
    }
  }
}
