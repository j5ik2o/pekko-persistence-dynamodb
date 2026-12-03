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

import com.github.dockerjava.api.DockerClient
import com.github.dockerjava.api.DockerClientDelegate
import com.github.dockerjava.api.command.{
  CreateContainerCmd,
  CreateContainerResponse,
  InspectContainerCmd,
  InspectContainerResponse,
  PullImageCmd,
  RemoveContainerCmd,
  StartContainerCmd
}
import com.github.dockerjava.api.exception.NotFoundException
import com.github.dockerjava.api.model.{ ExposedPort, NetworkSettings, Ports }
import com.github.j5ik2o.dockerController.DockerController
import com.github.j5ik2o.dockerController.dynamodbLocal.DynamoDBLocalController
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.lang.reflect.{ InvocationHandler, Method, Proxy }
import java.util.{ Collections, Map => JMap }
import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration._

class DockerPortBindingResolverSpec extends AnyFreeSpec with Matchers {

  private val DynamoDbPort: ExposedPort = ExposedPort.tcp(DynamoDBLocalController.DefaultContainerPort)

  "DockerPortBindingResolver.observe" - {
    "returns NotReady for every null, empty, or invalid binding layer" in {
      DockerPortBindingResolver.observe(null, DynamoDbPort) shouldBe a[DockerPortBindingResolver.NotReady]

      val nullNetworkSettings = new InspectContainerResponse {
        override def getId: String                       = "c-null-ns"
        override def getNetworkSettings: NetworkSettings = null
      }
      DockerPortBindingResolver.observe(nullNetworkSettings, DynamoDbPort) shouldBe
      a[DockerPortBindingResolver.NotReady]

      val nullPorts = inspectResponse(id = "c-null-ports", ports = null)
      DockerPortBindingResolver.observe(nullPorts, DynamoDbPort) shouldBe a[DockerPortBindingResolver.NotReady]

      val nullBindingsPorts = new Ports {
        override def getBindings: JMap[ExposedPort, Array[Ports.Binding]] = null
      }
      val nullBindings = inspectResponse(id = "c-null-bindings", ports = nullBindingsPorts)
      DockerPortBindingResolver.observe(nullBindings, DynamoDbPort) shouldBe a[DockerPortBindingResolver.NotReady]

      val nullValuePorts = new Ports()
      nullValuePorts.bind(DynamoDbPort, null)
      DockerPortBindingResolver.observe(
        inspectResponse(id = "c-null-value", ports = nullValuePorts),
        DynamoDbPort
      ) shouldBe a[DockerPortBindingResolver.NotReady]

      val emptyArrayPorts = new Ports {
        override def getBindings: JMap[ExposedPort, Array[Ports.Binding]] =
          Collections.singletonMap(DynamoDbPort, Array.empty[Ports.Binding])
      }
      DockerPortBindingResolver.observe(
        inspectResponse(id = "c-empty-array", ports = emptyArrayPorts),
        DynamoDbPort
      ) shouldBe a[DockerPortBindingResolver.NotReady]

      val invalidBindingCases: Vector[Array[Ports.Binding]] = Vector(
        Array(null.asInstanceOf[Ports.Binding]),
        Array(Ports.Binding.empty()),
        Array(new Ports.Binding("127.0.0.1", "")),
        Array(new Ports.Binding("127.0.0.1", "   ")),
        Array(new Ports.Binding("127.0.0.1", "abc")),
        Array(new Ports.Binding("127.0.0.1", "32768-32769")),
        Array(new Ports.Binding("127.0.0.1", "0")),
        Array(new Ports.Binding("127.0.0.1", "-1")),
        Array(new Ports.Binding("127.0.0.1", "65536"))
      )
      invalidBindingCases.foreach { bindingsArray =>
        val ports = new Ports {
          override def getBindings: JMap[ExposedPort, Array[Ports.Binding]] =
            Collections.singletonMap(DynamoDbPort, bindingsArray)
        }
        DockerPortBindingResolver.observe(
          inspectResponse(id = "c-invalid-spec", ports = ports),
          DynamoDbPort
        ) shouldBe a[DockerPortBindingResolver.NotReady]
      }
    }

    "returns Bound when a valid hostPortSpec is present" in {
      val response = inspectResponse(id = "c-bound", ports = boundPorts(DynamoDbPort, 49152))
      DockerPortBindingResolver.observe(response, DynamoDbPort) shouldBe DockerPortBindingResolver.Bound(49152)
    }

    "skips null and empty entries to select the first valid binding" in {
      val mixedPorts = new Ports {
        override def getBindings: JMap[ExposedPort, Array[Ports.Binding]] =
          Collections.singletonMap(
            DynamoDbPort,
            Array(null.asInstanceOf[Ports.Binding], Ports.Binding.empty(), Ports.Binding.bindPort(49152))
          )
      }
      val response = inspectResponse(id = "c-mixed", ports = mixedPorts)
      DockerPortBindingResolver.observe(response, DynamoDbPort) shouldBe DockerPortBindingResolver.Bound(49152)
    }
  }

  "DockerPortBindingResolver.awaitHostPort" - {
    "retries across null and empty responses until port binding appears" in {
      val nullValuePorts = new Ports()
      nullValuePorts.bind(DynamoDbPort, null)
      val emptyArrayPorts = new Ports {
        override def getBindings: JMap[ExposedPort, Array[Ports.Binding]] =
          Collections.singletonMap(DynamoDbPort, Array.empty[Ports.Binding])
      }
      val responses = Vector(
        new InspectContainerResponse {
          override def getId: String                       = "c-retry"
          override def getNetworkSettings: NetworkSettings = null
        },
        inspectResponse(id = "c-retry", ports = nullValuePorts),
        inspectResponse(id = "c-retry", ports = emptyArrayPorts),
        inspectResponse(id = "c-retry", ports = boundPorts(DynamoDbPort, 49152))
      )

      var nowNanos = 0L
      val sleeps   = ArrayBuffer.empty[Long]
      var attempt  = 0

      val port = DockerPortBindingResolver.awaitHostPort(
        containerId = Some("c-retry"),
        inspect = () => {
          val idx = math.min(attempt, responses.size - 1)
          attempt += 1
          responses(idx)
        },
        exposedPort = DynamoDbPort,
        timeout = 1.second,
        pollInterval = 100.milliseconds,
        nowNanos = () => nowNanos,
        sleep = millis => {
          sleeps += millis
          nowNanos += millis * 1000000L
        }
      )

      port shouldBe 49152
      attempt shouldBe 4
      sleeps.toVector shouldBe Vector(100L, 100L, 100L)
    }

    "treats transient NotFoundException as NotReady and succeeds once inspect returns a bound port" in {
      var nowNanos = 0L
      val sleeps   = ArrayBuffer.empty[Long]
      var attempt  = 0

      val port = DockerPortBindingResolver.awaitHostPort(
        containerId = Some("c-notfound-retry"),
        inspect = () => {
          attempt += 1
          if (attempt == 1) throw new NotFoundException("no such container yet")
          else inspectResponse(id = "c-notfound-retry", ports = boundPorts(DynamoDbPort, 49152))
        },
        exposedPort = DynamoDbPort,
        timeout = 1.second,
        pollInterval = 100.milliseconds,
        nowNanos = () => nowNanos,
        sleep = millis => {
          sleeps += millis
          nowNanos += millis * 1000000L
        }
      )

      port shouldBe 49152
      attempt shouldBe 2
      sleeps.toVector shouldBe Vector(100L)
    }

    "times out with IllegalStateException when NotFoundException persists" in {
      var nowNanos = 0L
      val sleeps   = ArrayBuffer.empty[Long]

      val error = intercept[IllegalStateException] {
        DockerPortBindingResolver.awaitHostPort(
          containerId = Some("c-notfound-timeout"),
          inspect = () => throw new NotFoundException("container gone"),
          exposedPort = DynamoDbPort,
          timeout = 250.milliseconds,
          pollInterval = 100.milliseconds,
          nowNanos = () => nowNanos,
          sleep = millis => {
            sleeps += millis
            nowNanos += millis * 1000000L
          }
        )
      }

      error.getMessage should include("c-notfound-timeout")
      error.getMessage should include("NotFoundException")
      sleeps.toVector shouldBe Vector(100L, 100L, 50L)
    }

    "times out with diagnostic IllegalStateException when binding remains null" in {
      val nullValuePorts = new Ports()
      nullValuePorts.bind(DynamoDbPort, null)
      val runningNull = inspectResponse(
        id = "c-timeout",
        ports = nullValuePorts,
        status = Some("running"),
        running = Some(true)
      )

      var nowNanos = 0L
      val sleeps   = ArrayBuffer.empty[Long]

      val error = intercept[IllegalStateException] {
        DockerPortBindingResolver.awaitHostPort(
          containerId = Some("c-timeout"),
          inspect = () => runningNull,
          exposedPort = DynamoDbPort,
          timeout = 250.milliseconds,
          pollInterval = 100.milliseconds,
          nowNanos = () => nowNanos,
          sleep = millis => {
            sleeps += millis
            nowNanos += millis * 1000000L
          }
        )
      }

      error.getMessage should include("c-timeout")
      error.getMessage should include("8000/tcp")
      error.getMessage should include("250 milliseconds")
      error.getMessage should include("attempts=4")
      error.getMessage should include("null")
      error.getMessage should include("status=running")
      sleeps.toVector shouldBe Vector(100L, 100L, 50L)
    }

    "fails fast without sleeping when container exits with OOMKilled" in {
      val nullValuePorts = new Ports()
      nullValuePorts.bind(DynamoDbPort, null)
      val exitedResponse = inspectResponse(
        id = "c-oom",
        ports = nullValuePorts,
        status = Some("exited"),
        running = Some(false),
        oomKilled = Some(true),
        exitCode = Some(137L)
      )

      val sleeps = ArrayBuffer.empty[Long]
      val error = intercept[IllegalStateException] {
        DockerPortBindingResolver.awaitHostPort(
          containerId = Some("c-oom"),
          inspect = () => exitedResponse,
          exposedPort = DynamoDbPort,
          timeout = 10.seconds,
          pollInterval = 100.milliseconds,
          nowNanos = () => 0L,
          sleep = millis => sleeps += millis
        )
      }

      sleeps shouldBe empty
      error.getMessage should include("c-oom")
      error.getMessage should include("exited")
      error.getMessage should include("exitCode=137")
      error.getMessage should include("oomKilled=true")
    }

    "fails fast without sleeping when container status is dead" in {
      val deadResponse = inspectResponse(
        id = "c-dead",
        ports = null,
        status = Some("dead"),
        running = Some(false),
        dead = Some(true),
        exitCode = Some(1L)
      )

      val sleeps = ArrayBuffer.empty[Long]
      val error = intercept[IllegalStateException] {
        DockerPortBindingResolver.awaitHostPort(
          containerId = Some("c-dead"),
          inspect = () => deadResponse,
          exposedPort = DynamoDbPort,
          timeout = 10.seconds,
          pollInterval = 100.milliseconds,
          nowNanos = () => 0L,
          sleep = millis => sleeps += millis
        )
      }

      sleeps shouldBe empty
      error.getMessage should include("c-dead")
      error.getMessage should include("dead")
    }

    "continues retrying when container is in transient created or restarting state" in {
      Vector("created", "restarting").foreach { transientStatus =>
        val responses = Vector(
          inspectResponse(
            id = s"c-$transientStatus",
            ports = null,
            status = Some(transientStatus),
            running = Some(false),
            restarting = Some(transientStatus == "restarting")
          ),
          inspectResponse(
            id = s"c-$transientStatus",
            ports = boundPorts(DynamoDbPort, 49152),
            status = Some("running"),
            running = Some(true)
          )
        )

        var nowNanos = 0L
        val sleeps   = ArrayBuffer.empty[Long]
        var attempt  = 0

        val port = DockerPortBindingResolver.awaitHostPort(
          containerId = Some(s"c-$transientStatus"),
          inspect = () => {
            val idx = math.min(attempt, responses.size - 1)
            attempt += 1
            responses(idx)
          },
          exposedPort = DynamoDbPort,
          timeout = 1.second,
          pollInterval = 100.milliseconds,
          nowNanos = () => nowNanos,
          sleep = millis => {
            sleeps += millis
            nowNanos += millis * 1000000L
          }
        )

        port shouldBe 49152
        sleeps.toVector shouldBe Vector(100L)
      }
    }
  }

  "DockerAssignedPort.dynamoDBPort" - {
    "retries when inspectContainer initially returns null ports and succeeds once bound" in {
      var ownerCloses  = 0
      var removed      = false
      var attempts     = 0
      val ownerClient  = trackingClient(() => ownerCloses += 1)
      val helperClient = trackingClient(() => ())

      val responses = Vector(
        inspectResponse(id = "container-retry", ports = null),
        inspectResponse(id = "container-retry", ports = boundPorts(DynamoDbPort, 49152))
      )

      val fakeController = new FakeDynamoDBLocalController(
        ownerClient = ownerClient,
        onRemove = () => removed = true,
        onInspect = () => {
          val idx = math.min(attempts, responses.size - 1)
          attempts += 1
          responses(idx)
        }
      )

      val helper = new FakeDockerAssignedPort(helperClient, fakeController)
      try {
        helper.dynamoDBPort shouldBe 49152
        attempts shouldBe 2
        removed shouldBe false
        ownerCloses shouldBe 0
      } finally helper.closeTransport()
    }

    "fails with IllegalStateException and cleans up when container exits with null port binding" in {
      var ownerCloses  = 0
      var removed      = false
      val ownerClient  = trackingClient(() => ownerCloses += 1)
      val helperClient = trackingClient(() => ())

      val portsWithNull = new Ports()
      portsWithNull.bind(DynamoDbPort, null)

      val exitedResponse = inspectResponse(
        id = "container-exited",
        ports = portsWithNull,
        status = Some("exited"),
        running = Some(false),
        oomKilled = Some(true),
        exitCode = Some(137L)
      )

      val fakeController = new FakeDynamoDBLocalController(
        ownerClient = ownerClient,
        onRemove = () => removed = true,
        onInspect = () => exitedResponse
      )

      val helper = new FakeDockerAssignedPort(helperClient, fakeController)
      try {
        val error = intercept[IllegalStateException](helper.dynamoDBPort)
        error.getMessage should include("container-exited")
        error.getMessage should include("exited")
        removed shouldBe true
        ownerCloses shouldBe 1
      } finally helper.closeTransport()
    }

    "cleans up and restores the interrupt status when the binding wait is interrupted" in {
      var ownerCloses  = 0
      var removed      = false
      val ownerClient  = trackingClient(() => ownerCloses += 1)
      val helperClient = trackingClient(() => ())

      val portsWithNull = new Ports()
      portsWithNull.bind(DynamoDbPort, null)
      val notReadyResponse = inspectResponse(
        id = "container-interrupted",
        ports = portsWithNull,
        status = Some("running"),
        running = Some(true)
      )

      val inspected = new CountDownLatch(1)
      val fakeController = new FakeDynamoDBLocalController(
        ownerClient = ownerClient,
        onRemove = () => removed = true,
        onInspect = () => {
          inspected.countDown()
          notReadyResponse
        }
      )

      val helper      = new FakeDockerAssignedPort(helperClient, fakeController)
      val thrown      = new AtomicReference[Throwable]()
      val interrupted = new AtomicBoolean(false)
      val worker = new Thread(new Runnable {
        override def run(): Unit =
          try helper.dynamoDBPort
          catch {
            case error: Throwable =>
              thrown.set(error)
              interrupted.set(Thread.currentThread().isInterrupted)
          } finally {
            Thread.interrupted()
          }
      })

      try {
        worker.start()
        inspected.await(5, TimeUnit.SECONDS) shouldBe true
        worker.interrupt()
        worker.join(5000L)
        worker.isAlive shouldBe false

        thrown.get() shouldBe a[InterruptedException]
        removed shouldBe true
        ownerCloses shouldBe 1
        interrupted.get() shouldBe true
      } finally {
        worker.interrupt()
        worker.join(1000L)
        helper.closeTransport()
      }
    }

    "rethrows the same InterruptedException and honors ownership when cleanup fails during an interrupted wait" in {
      val interruptError = new InterruptedException("synthetic interrupt")
      val removalFailure = new IllegalStateException("synthetic removal failure")

      Vector(true, false).foreach { autoClose =>
        var ownerCloses  = 0
        var helperCloses = 0
        val ownerClient  = trackingClient(() => ownerCloses += 1)
        val helperClient = trackingClient(() => helperCloses += 1)

        val fakeController = new FakeDynamoDBLocalController(
          ownerClient = ownerClient,
          onRemove = () => throw removalFailure,
          onInspect = () => throw interruptError,
          autoClose = autoClose
        )

        val helper = new FakeDockerAssignedPort(helperClient, fakeController)
        try {
          val error = intercept[InterruptedException](helper.dynamoDBPort)
          error should be theSameInstanceAs interruptError
          error.getSuppressed.map(_.getMessage) should contain("synthetic removal failure")
          if (autoClose) ownerCloses shouldBe 1 else ownerCloses shouldBe 0
          helperCloses shouldBe 0
        } finally {
          Thread.interrupted()
          helper.closeTransport()
        }
      }
    }

    "preserves the original wait exception and still closes the client when removal is interrupted" in {
      val original     = new InterruptedException("wait interrupted")
      val secondary    = new InterruptedException("remove interrupted")
      var ownerCloses  = 0
      val ownerClient  = trackingClient(() => ownerCloses += 1)
      val helperClient = trackingClient(() => ())

      val fakeController = new FakeDynamoDBLocalController(
        ownerClient = ownerClient,
        onRemove = () => throw secondary,
        onInspect = () => throw original
      )

      val helper = new FakeDockerAssignedPort(helperClient, fakeController)
      try {
        val error = intercept[InterruptedException](helper.dynamoDBPort)
        error should be theSameInstanceAs original
        error.getSuppressed.map(_.getMessage).toList shouldBe List("remove interrupted")
        ownerCloses shouldBe 1
        Thread.currentThread().isInterrupted shouldBe true
      } finally {
        Thread.interrupted()
        helper.closeTransport()
      }
    }

    "preserves the original wait exception when the owned client close is also interrupted" in {
      val original       = new InterruptedException("wait interrupted")
      val closeInterrupt = new InterruptedException("close interrupted")
      var ownerCloses    = 0
      val ownerClient = new DockerClientDelegate {
        override def close(): Unit = { ownerCloses += 1; throw closeInterrupt }
      }
      val helperClient = trackingClient(() => ())

      val fakeController = new FakeDynamoDBLocalController(
        ownerClient = ownerClient,
        onRemove = () => (),
        onInspect = () => throw original
      )

      val helper = new FakeDockerAssignedPort(helperClient, fakeController)
      try {
        val error = intercept[InterruptedException](helper.dynamoDBPort)
        error should be theSameInstanceAs original
        error.getSuppressed.map(_.getMessage).toList shouldBe List("close interrupted")
        ownerCloses shouldBe 1
        Thread.currentThread().isInterrupted shouldBe true
      } finally {
        Thread.interrupted()
        helper.closeTransport()
      }
    }

    "does not self-suppress when removal raises the same InterruptedException instance" in {
      val original     = new InterruptedException("wait interrupted")
      var ownerCloses  = 0
      val ownerClient  = trackingClient(() => ownerCloses += 1)
      val helperClient = trackingClient(() => ())

      val fakeController = new FakeDynamoDBLocalController(
        ownerClient = ownerClient,
        onRemove = () => throw original,
        onInspect = () => throw original
      )

      val helper = new FakeDockerAssignedPort(helperClient, fakeController)
      try {
        val error = intercept[InterruptedException](helper.dynamoDBPort)
        error should be theSameInstanceAs original
        error.getSuppressed shouldBe empty
        ownerCloses shouldBe 1
      } finally {
        Thread.interrupted()
        helper.closeTransport()
      }
    }

    "restores the interrupt status when removal is interrupted after an ordinary wait failure" in {
      val original     = new IllegalStateException("ordinary wait failure")
      val secondary    = new InterruptedException("remove interrupted")
      var ownerCloses  = 0
      val ownerClient  = trackingClient(() => ownerCloses += 1)
      val helperClient = trackingClient(() => ())

      val fakeController = new FakeDynamoDBLocalController(
        ownerClient = ownerClient,
        onRemove = () => throw secondary,
        onInspect = () => throw original
      )

      val helper = new FakeDockerAssignedPort(helperClient, fakeController)
      try {
        val error = intercept[IllegalStateException](helper.dynamoDBPort)
        error should be theSameInstanceAs original
        error.getSuppressed.map(_.getMessage).toList shouldBe List("remove interrupted")
        ownerCloses shouldBe 1
        Thread.currentThread().isInterrupted shouldBe true
      } finally {
        Thread.interrupted()
        helper.closeTransport()
      }
    }

    "restores the interrupt status when the owned client close is interrupted after an ordinary wait failure" in {
      val original       = new IllegalStateException("ordinary wait failure")
      val closeInterrupt = new InterruptedException("close interrupted")
      var ownerCloses    = 0
      val ownerClient = new DockerClientDelegate {
        override def close(): Unit = { ownerCloses += 1; throw closeInterrupt }
      }
      val helperClient = trackingClient(() => ())

      val fakeController = new FakeDynamoDBLocalController(
        ownerClient = ownerClient,
        onRemove = () => (),
        onInspect = () => throw original
      )

      val helper = new FakeDockerAssignedPort(helperClient, fakeController)
      try {
        val error = intercept[IllegalStateException](helper.dynamoDBPort)
        error should be theSameInstanceAs original
        error.getSuppressed.map(_.getMessage).toList shouldBe List("close interrupted")
        ownerCloses shouldBe 1
        Thread.currentThread().isInterrupted shouldBe true
      } finally {
        Thread.interrupted()
        helper.closeTransport()
      }
    }

    "preserves the original exception and keeps cleaning up when container removal fails" in {
      var ownerCloses    = 0
      val ownerClient    = trackingClient(() => ownerCloses += 1)
      val helperClient   = trackingClient(() => ())
      val removalFailure = new IllegalStateException("synthetic removal failure")

      val portsWithNull = new Ports()
      portsWithNull.bind(DynamoDbPort, null)
      val exitedResponse = inspectResponse(
        id = "container-exited-cleanup-failure",
        ports = portsWithNull,
        status = Some("exited"),
        running = Some(false),
        oomKilled = Some(true),
        exitCode = Some(137L)
      )

      val fakeController = new FakeDynamoDBLocalController(
        ownerClient = ownerClient,
        onRemove = () => throw removalFailure,
        onInspect = () => exitedResponse
      )

      val helper = new FakeDockerAssignedPort(helperClient, fakeController)
      try {
        val error = intercept[IllegalStateException](helper.dynamoDBPort)
        error.getMessage should include("container-exited-cleanup-failure")
        error.getSuppressed.map(_.getMessage) should contain("synthetic removal failure")
        ownerCloses shouldBe 1
        Thread.currentThread().isInterrupted shouldBe false
      } finally helper.closeTransport()
    }
  }

  private def boundPorts(exposedPort: ExposedPort, hostPort: Int): Ports = {
    val ports = new Ports()
    ports.bind(exposedPort, Ports.Binding.bindPort(hostPort))
    ports
  }

  private def inspectResponse(
      id: String,
      ports: Ports,
      status: Option[String] = Some("running"),
      running: Option[Boolean] = Some(true),
      dead: Option[Boolean] = Some(false),
      oomKilled: Option[Boolean] = Some(false),
      restarting: Option[Boolean] = Some(false),
      exitCode: Option[Long] = Some(0L),
      error: Option[String] = Some("")
  ): InspectContainerResponse =
    new InspectContainerResponse {
      override def getId: String = id
      override def getNetworkSettings: NetworkSettings =
        new NetworkSettings {
          override def getPorts: Ports = ports
        }
      override def getState: InspectContainerResponse#ContainerState =
        new ContainerState {
          override def getStatus: String                = status.orNull
          override def getRunning: java.lang.Boolean    = running.map(java.lang.Boolean.valueOf).orNull
          override def getDead: java.lang.Boolean       = dead.map(java.lang.Boolean.valueOf).orNull
          override def getOOMKilled: java.lang.Boolean  = oomKilled.map(java.lang.Boolean.valueOf).orNull
          override def getRestarting: java.lang.Boolean = restarting.map(java.lang.Boolean.valueOf).orNull
          override def getExitCodeLong: java.lang.Long  = exitCode.map(java.lang.Long.valueOf).orNull
          override def getError: String                 = error.orNull
        }
    }

  private final class FakeDynamoDBLocalController(
      ownerClient: DockerClient,
      onRemove: () => Unit,
      onInspect: () => InspectContainerResponse,
      autoClose: Boolean = true
  ) extends DynamoDBLocalController(ownerClient, isDockerClientAutoClose = autoClose)(0) {
    private var currentId: Option[String] = None

    override def containerId: Option[String]                                 = currentId
    override def pullImageIfNotExists(f: PullImageCmd => PullImageCmd): Unit = ()
    override def createContainer(f: CreateContainerCmd => CreateContainerCmd): CreateContainerResponse = {
      currentId = Some("fake-container-id")
      new CreateContainerResponse()
    }
    override def startContainer(f: StartContainerCmd => StartContainerCmd): Unit = ()
    override def inspectContainer(f: InspectContainerCmd => InspectContainerCmd): InspectContainerResponse =
      onInspect()
    override def removeContainer(f: RemoveContainerCmd => RemoveContainerCmd): Unit = {
      onRemove()
      currentId = None
    }
  }

  private final class FakeDockerAssignedPort(
      helperClient: DockerClient,
      fakeController: DynamoDBLocalController
  ) extends DockerAssignedPort {
    override protected val dockerClient: DockerClient                                               = helperClient
    override lazy val controller: DynamoDBLocalController                                           = fakeController
    override protected lazy val waitPredicatesSettings: Map[DockerController, WaitPredicateSetting] = Map.empty
    def closeTransport(): Unit = dockerHttpClient.close()
  }

  private def trackingClient(onClose: () => Unit): DockerClient =
    Proxy
      .newProxyInstance(
        classOf[DockerClient].getClassLoader,
        Array[Class[_]](classOf[DockerClient]),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
            if (method.getName == "close") {
              onClose()
              null
            } else throw new UnsupportedOperationException(method.getName)
        }
      ).asInstanceOf[DockerClient]
}
