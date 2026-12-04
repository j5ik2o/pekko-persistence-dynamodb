/*
 * Copyright 2022 Junichi Kato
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
package com.github.j5ik2o.pekko.persistence.dynamodb.journal

import com.github.j5ik2o.pekko.persistence.dynamodb.journal.dao.JournalRowWriteDriver

trait JournalRowWriteDriverFactory {
  def create: JournalRowWriteDriver
}

private[dynamodb] object DaxJournalClients {
  def create[C](daxClient: => C, directClient: => C)(close: C => Unit)(
      build: (C, C) => JournalRowWriteDriver
  ): JournalRowWriteDriver = {
    val dax = daxClient
    closeOnFailure(close(dax)) {
      val direct = directClient
      closeOnFailure(close(direct))(build(dax, direct))
    }
  }

  private def closeOnFailure[A](release: => Unit)(build: => A): A =
    try build
    catch {
      case failure: Throwable =>
        try release
        catch {
          case scala.util.control.NonFatal(closeFailure) =>
            if ((closeFailure ne failure) && !failure.getSuppressed.exists(_ eq closeFailure))
              failure.addSuppressed(closeFailure)
        }
        throw failure
    }
}
