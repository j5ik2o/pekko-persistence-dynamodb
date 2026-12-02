/*
 * Copyright 2020 Junichi Kato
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
package com.github.j5ik2o.pekko.persistence.dynamodb.utils

import com.github.dockerjava.api.command.InspectContainerResponse
import com.github.dockerjava.api.exception.NotFoundException
import com.github.dockerjava.api.model.{ ExposedPort, Ports }

import java.util.Locale
import scala.annotation.tailrec
import scala.concurrent.duration._

private[dynamodb] object DockerPortBindingResolver {

  val DefaultTimeout: FiniteDuration      = 10.seconds
  val DefaultPollInterval: FiniteDuration = 100.milliseconds

  private[dynamodb] sealed trait Observation
  private[dynamodb] final case class Bound(port: Int) extends Observation
  private[dynamodb] final case class NotReady(reason: String, stateSummary: String) extends Observation
  private[dynamodb] final case class ContainerStopped(stateSummary: String) extends Observation

  private val TerminalStatuses: Set[String] = Set("exited", "dead", "removing")

  def observe(response: InspectContainerResponse, exposedPort: ExposedPort): Observation = {
    if (response == null) {
      NotReady("inspectContainer returned null", "state=unknown")
    } else {
      val state        = response.getState
      val stateSummary = formatState(state)
      if (isTerminalState(state)) {
        ContainerStopped(stateSummary)
      } else {
        extractPort(response, exposedPort, stateSummary)
      }
    }
  }

  def awaitHostPort(
      containerId: => Option[String],
      inspect: () => InspectContainerResponse,
      exposedPort: ExposedPort,
      timeout: FiniteDuration = DefaultTimeout,
      pollInterval: FiniteDuration = DefaultPollInterval,
      nowNanos: () => Long = () => System.nanoTime(),
      sleep: Long => Unit = Thread.sleep
  ): Int = {
    require(timeout >= Duration.Zero, s"timeout must be non-negative: $timeout")
    require(pollInterval > Duration.Zero, s"pollInterval must be positive: $pollInterval")

    val deadlineNanos = nowNanos() + timeout.toNanos

    @tailrec
    def loop(attempt: Int): Int = {
      val (resolvedId, observation) =
        try {
          val response = inspect()
          val id = Option(response)
            .flatMap(r => Option(r.getId))
            .filter(_.nonEmpty)
            .orElse(containerId.filter(_.nonEmpty))
            .getOrElse("<unknown>")
          (id, observe(response, exposedPort))
        } catch {
          case ex: NotFoundException =>
            val id     = containerId.filter(_.nonEmpty).getOrElse("<unknown>")
            val detail = Option(ex.getMessage).filter(_.nonEmpty).getOrElse(ex.getClass.getSimpleName)
            (id, NotReady(s"inspectContainer threw NotFoundException: $detail", "state=not-found"))
        }

      observation match {
        case Bound(port) =>
          port
        case ContainerStopped(stateSummary) =>
          throw new IllegalStateException(
            s"Container $resolvedId stopped before port binding for $exposedPort became available " +
            s"(attempt=$attempt, $stateSummary)"
          )
        case NotReady(reason, stateSummary) =>
          val remainingNanos = deadlineNanos - nowNanos()
          if (remainingNanos <= 0L) {
            throw new IllegalStateException(
              s"Timed out after $timeout waiting for port binding of container $resolvedId on $exposedPort " +
              s"(attempts=$attempt, lastReason=$reason, $stateSummary)"
            )
          } else {
            val remainingMillis = (remainingNanos + 999999L) / 1000000L
            val sleepMillis     = math.max(1L, math.min(pollInterval.toMillis, remainingMillis))
            sleep(sleepMillis)
            loop(attempt + 1)
          }
      }
    }

    loop(1)
  }

  private def extractPort(
      response: InspectContainerResponse,
      exposedPort: ExposedPort,
      stateSummary: String
  ): Observation = {
    val networkSettings = response.getNetworkSettings
    if (networkSettings == null) {
      NotReady("networkSettings is null", stateSummary)
    } else {
      val ports = networkSettings.getPorts
      if (ports == null) {
        NotReady("networkSettings.ports is null", stateSummary)
      } else {
        val bindings = ports.getBindings
        if (bindings == null) {
          NotReady("networkSettings.ports.bindings is null", stateSummary)
        } else {
          val portBindings = bindings.get(exposedPort)
          if (portBindings == null) {
            NotReady(s"port binding for $exposedPort is null", stateSummary)
          } else if (portBindings.isEmpty) {
            NotReady(s"port binding for $exposedPort is empty", stateSummary)
          } else {
            selectValidPort(portBindings, exposedPort, stateSummary)
          }
        }
      }
    }
  }

  private def selectValidPort(
      portBindings: Array[Ports.Binding],
      exposedPort: ExposedPort,
      stateSummary: String
  ): Observation = {
    var index                   = 0
    var firstInvalidRaw: String = null
    while (index < portBindings.length) {
      val binding = portBindings(index)
      if (binding != null) {
        val raw = binding.getHostPortSpec
        if (raw != null) {
          val trimmed = raw.trim
          if (trimmed.nonEmpty) {
            parsePort(trimmed) match {
              case Some(port) => return Bound(port)
              case None =>
                if (firstInvalidRaw == null) firstInvalidRaw = trimmed
            }
          }
        }
      }
      index += 1
    }
    if (firstInvalidRaw != null) {
      NotReady(s"invalid hostPortSpec '$firstInvalidRaw' for $exposedPort", stateSummary)
    } else {
      NotReady(s"hostPortSpec for $exposedPort is missing or empty", stateSummary)
    }
  }

  private def parsePort(spec: String): Option[Int] =
    spec.toIntOption.filter(port => port >= 1 && port <= 65535)

  private def isTerminalState(state: InspectContainerResponse#ContainerState): Boolean =
    state != null && (
      Option(state.getStatus).exists(s => TerminalStatuses.contains(s.toLowerCase(Locale.ROOT))) ||
      state.getDead == java.lang.Boolean.TRUE ||
      state.getOOMKilled == java.lang.Boolean.TRUE ||
      (state.getStatus == null &&
      state.getRunning == java.lang.Boolean.FALSE &&
      state.getRestarting != java.lang.Boolean.TRUE)
    )

  private def formatState(state: InspectContainerResponse#ContainerState): String = {
    if (state == null) {
      "state=unknown"
    } else {
      val parts = Vector(
        Option(state.getStatus).filter(_.nonEmpty).map(s => s"status=$s"),
        Option(state.getRunning).map(v => s"running=$v"),
        Option(state.getDead).filter(_ == java.lang.Boolean.TRUE).map(_ => "dead=true"),
        Option(state.getOOMKilled).filter(_ == java.lang.Boolean.TRUE).map(_ => "oomKilled=true"),
        Option(state.getExitCodeLong).map(v => s"exitCode=$v"),
        Option(state.getError).filter(_.nonEmpty).map(e => s"error=$e")
      ).flatten
      if (parts.isEmpty) "state=unknown" else parts.mkString(", ")
    }
  }
}
