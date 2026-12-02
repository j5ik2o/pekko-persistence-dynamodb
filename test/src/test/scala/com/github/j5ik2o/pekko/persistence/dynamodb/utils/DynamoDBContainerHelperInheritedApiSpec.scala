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
package com.github.j5ik2o.pekko.persistence.dynamodb.utils

import com.github.dockerjava.api.DockerClient
import com.github.dockerjava.core.DockerClientConfig
import com.github.dockerjava.transport.DockerHttpClient
import com.github.j5ik2o.dockerController.DockerController
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.{ Args, Status, TestSuite }
import org.slf4j.Logger

final class DynamoDBContainerHelperInheritedApiSpec extends AnyFreeSpec with Matchers {

  private final case class MethodSignature(
      name: String,
      parameterTypes: Vector[Class[_]],
      returnType: Class[_]
  )

  private def publicSignaturesOf(clazz: Class[_]): Set[MethodSignature] =
    clazz.getMethods.iterator
      .map(m => MethodSignature(m.getName, m.getParameterTypes.toVector, m.getReturnType))
      .toSet

  private val UnitType: Class[_] = java.lang.Void.TYPE

  private val containerHookParams: Vector[Class[_]] = Vector(classOf[DockerController], classOf[Option[_]])

  // Compile-time source-compatibility contract; never instantiated so no Docker daemon is contacted.
  private trait CompileContract extends TestSuite with DynamoDBContainerHelper {
    def contractAccessors(): (
        DockerClient,
        String,
        DockerClientConfig,
        DockerHttpClient,
        Vector[DockerController],
        Map[DockerController, WaitPredicateSetting]
    ) = (dockerClient, dockerHost, dockerClientConfig, dockerHttpClient, dockerControllers, waitPredicatesSettings)

    def contractDispose(): Unit = disposeResources()

    override def beforeCreateContainers(): Unit = super.beforeCreateContainers()
    override def afterCreateContainers(): Unit  = super.afterCreateContainers()
    override def beforeStartContainers(): Unit  = super.beforeStartContainers()
    override def afterStartContainers(): Unit   = super.afterStartContainers()
    override def beforeStopContainers(): Unit   = super.beforeStopContainers()
    override def afterStopContainers(): Unit    = super.afterStopContainers()
    override def beforeRemoveContainers(): Unit = super.beforeRemoveContainers()
    override def afterRemoveContainers(): Unit  = super.afterRemoveContainers()

    override def beforeDockerContainerCreate(controller: DockerController, testName: Option[String]): Unit =
      super.beforeDockerContainerCreate(controller, testName)
    override def afterDockerContainerCreated(controller: DockerController, testName: Option[String]): Unit =
      super.afterDockerContainerCreated(controller, testName)
    override def beforeDocketContainerStart(controller: DockerController, testName: Option[String]): Unit =
      super.beforeDocketContainerStart(controller, testName)
    override def afterDocketContainerStarted(controller: DockerController, testName: Option[String]): Unit =
      super.afterDocketContainerStarted(controller, testName)
    override def beforeDockerContainerStop(controller: DockerController, testName: Option[String]): Unit =
      super.beforeDockerContainerStop(controller, testName)
    override def afterDockerContainerStopped(controller: DockerController, testName: Option[String]): Unit =
      super.afterDockerContainerStopped(controller, testName)
    override def beforeDockerContainerRemove(controller: DockerController, testName: Option[String]): Unit =
      super.beforeDockerContainerRemove(controller, testName)
    override def afterDockerContainerRemoved(controller: DockerController, testName: Option[String]): Unit =
      super.afterDockerContainerRemoved(controller, testName)
  }

  "DockerControllerHelperUtil exposes the inherited DockerControllerHelper contract" in {
    val methods = publicSignaturesOf(classOf[DockerControllerHelperUtil])
    val expected = Vector(
      MethodSignature("dockerClient", Vector.empty, classOf[DockerClient]),
      MethodSignature("dockerHost", Vector.empty, classOf[String]),
      MethodSignature("dockerClientConfig", Vector.empty, classOf[DockerClientConfig]),
      MethodSignature("dockerHttpClient", Vector.empty, classOf[DockerHttpClient]),
      MethodSignature("logger", Vector.empty, classOf[Logger]),
      MethodSignature("dockerControllers", Vector.empty, classOf[Vector[_]]),
      MethodSignature("waitPredicatesSettings", Vector.empty, classOf[Map[_, _]]),
      MethodSignature("createDockerContainer", containerHookParams, UnitType),
      MethodSignature("startDockerContainer", containerHookParams, UnitType),
      MethodSignature("stopDockerContainer", containerHookParams, UnitType),
      MethodSignature("removeDockerContainer", containerHookParams, UnitType),
      MethodSignature("beforeDockerContainerCreate", containerHookParams, UnitType),
      MethodSignature("afterDockerContainerCreated", containerHookParams, UnitType),
      MethodSignature("beforeDocketContainerStart", containerHookParams, UnitType),
      MethodSignature("afterDocketContainerStarted", containerHookParams, UnitType),
      MethodSignature("beforeDockerContainerStop", containerHookParams, UnitType),
      MethodSignature("afterDockerContainerStopped", containerHookParams, UnitType),
      MethodSignature("beforeDockerContainerRemove", containerHookParams, UnitType),
      MethodSignature("afterDockerContainerRemoved", containerHookParams, UnitType)
    )
    expected.foreach { signature =>
      withClue(s"Missing inherited signature $signature on DockerControllerHelperUtil: ") {
        methods should contain(signature)
      }
    }
  }

  "DynamoDBContainerHelper exposes the inherited DockerControllerSpecSupport contract" in {
    val methods = publicSignaturesOf(classOf[DynamoDBContainerHelper])
    val expected = Vector(
      MethodSignature("disposeResources", Vector.empty, UnitType),
      MethodSignature("beforeCreateContainers", Vector.empty, UnitType),
      MethodSignature("afterCreateContainers", Vector.empty, UnitType),
      MethodSignature("beforeStartContainers", Vector.empty, UnitType),
      MethodSignature("afterStartContainers", Vector.empty, UnitType),
      MethodSignature("beforeStopContainers", Vector.empty, UnitType),
      MethodSignature("afterStopContainers", Vector.empty, UnitType),
      MethodSignature("beforeRemoveContainers", Vector.empty, UnitType),
      MethodSignature("afterRemoveContainers", Vector.empty, UnitType),
      MethodSignature("run", Vector(classOf[Option[_]], classOf[Args]), classOf[Status]),
      MethodSignature("runTest", Vector(classOf[String], classOf[Args]), classOf[Status])
    )
    expected.foreach { signature =>
      withClue(s"Missing inherited signature $signature on DynamoDBContainerHelper: ") {
        methods should contain(signature)
      }
    }
    classOf[CompileContract].isInterface shouldBe true
  }
}
