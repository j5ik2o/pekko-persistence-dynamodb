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
package com.github.j5ik2o.pekko.persistence.dynamodb.config.client.v1

import com.github.j5ik2o.pekko.persistence.dynamodb.config.client.{ CommonConfigKeys, V1CommonConfigKeys }
import net.ceedubs.ficus.Ficus._
import com.github.j5ik2o.pekko.persistence.dynamodb.utils.{ ClassCheckUtils, LoggingSupport }
import com.typesafe.config.{ Config, ConfigFactory }

import scala.collection.immutable._

object DynamoDBClientV1Config extends LoggingSupport {

  val clientConfigurationKey = "client-configuration"
  val requestMetricCollectorProviderClassNameKey =
    "request-metric-collector-provider-class-name"
  val requestMetricCollectorClassNameKey = "request-metric-collector-class-name"
  val monitoringListenerProviderClassNameKey =
    "monitoring-listener-provider-class-name"
  val monitoringListenerClassNameKey = "monitoring-listener-class-name"
  val requestHandlersProviderClassNameKey =
    "request-handlers-provider-class-name"
  val requestHandlerClassNamesKey = "request-handler-class-names"
  val csmConfigurationProviderProviderClassNameKey =
    "csm-configuration-provider-provider-class-name"
  val csmConfigurationProviderClassNameKey =
    "csm-configuration-provider-class-name"
  private[dynamodb] val syncClientBuilderCustomizerClassNameKey =
    "sync-client-builder-customizer-class-name"
  private[dynamodb] val asyncClientBuilderCustomizerClassNameKey =
    "async-client-builder-customizer-class-name"

  private[dynamodb] val ClientBuilderCustomizerClassName =
    "java.util.function.Consumer"

  val RequestMetricCollectorClassName =
    "com.amazonaws.metrics.RequestMetricCollector"
  val MonitoringListenerClassName =
    "com.amazonaws.monitoring.MonitoringListener"
  val RequestHandlerClassName = "com.amazonaws.handlers.RequestHandler2"
  val CsmConfigurationProviderClassName =
    "com.amazonaws.monitoring.CsmConfigurationProvider"

  val RequestMetricCollectorProviderClassName =
    "com.github.j5ik2o.pekko.persistence.dynamodb.client.v1.RequestMetricCollectorProvider"

  val MonitoringListenerProviderClassName =
    "com.github.j5ik2o.pekko.persistence.dynamodb.client.v1.MonitoringListenerProvider"

  val RequestHandlersProviderClassName =
    "com.github.j5ik2o.pekko.persistence.dynamodb.client.v1.RequestHandlersProvider"

  val CsmConfigurationProviderProviderClassName =
    "com.github.j5ik2o.pekko.persistence.dynamodb.client.v1.CsmConfigurationProviderProvider"

  def fromConfig(
      config: Config,
      classNameValidation: Boolean
  ): DynamoDBClientV1Config = {
    logger.debug("config = {}", config)
    val validateClientClasses =
      classNameValidation && isClassAvailable(RequestMetricCollectorProviderClassName)
    requireClientBuilderCustomizers(config, validateClientClasses)
    val result = DynamoDBClientV1Config(
      sourceConfig = config,
      dispatcherName = config.getAs[String](CommonConfigKeys.dispatcherNameKey),
      clientConfiguration = ClientConfiguration
        .fromConfig(
          config.getAs[Config](clientConfigurationKey).getOrElse(ConfigFactory.empty()),
          validateClientClasses
        ),
      requestMetricCollectorProviderClassName = {
        val className =
          config.as[String](requestMetricCollectorProviderClassNameKey)
        ClassCheckUtils.requireClassByName(
          RequestMetricCollectorProviderClassName,
          className,
          validateClientClasses
        )
      },
      requestMetricCollectorClassName = {
        val className =
          config.getAs[String](requestMetricCollectorClassNameKey)
        ClassCheckUtils.requireClassByName(
          RequestMetricCollectorClassName,
          className,
          validateClientClasses
        )
      },
      monitoringListenerProviderClassName = {
        val className = config.as[String](monitoringListenerProviderClassNameKey)
        ClassCheckUtils.requireClassByName(
          MonitoringListenerProviderClassName,
          className,
          validateClientClasses
        )
      },
      monitoringListenerClassName = {
        val className =
          config.getAs[String](monitoringListenerClassNameKey)
        ClassCheckUtils.requireClassByName(
          MonitoringListenerClassName,
          className,
          validateClientClasses
        )
      },
      requestHandlersProviderClassName = {
        val className = config.as[String](requestHandlersProviderClassNameKey)
        ClassCheckUtils.requireClassByName(
          RequestHandlersProviderClassName,
          className,
          validateClientClasses
        )
      },
      requestHandlerClassNames = {
        val classNames =
          config.getAs[Vector[String]](requestHandlerClassNamesKey).getOrElse(Vector.empty)
        classNames.map { className =>
          ClassCheckUtils.requireClassByName(
            RequestHandlerClassName,
            className,
            validateClientClasses
          )
        }
      },
      csmConfigurationProviderProviderClassName = {
        val className = config.as[String](csmConfigurationProviderProviderClassNameKey)
        ClassCheckUtils.requireClassByName(
          CsmConfigurationProviderProviderClassName,
          className,
          validateClientClasses
        )
      },
      csmConfigurationProviderClassName = {
        val className =
          config.getAs[String](csmConfigurationProviderClassNameKey)
        ClassCheckUtils.requireClassByName(
          CsmConfigurationProviderClassName,
          className,
          validateClientClasses
        )
      },
      awsCredentialsProviderProviderClassName = {
        val className = config.as[String](V1CommonConfigKeys.awsCredentialsProviderProviderClassNameKey)
        ClassCheckUtils.requireClassByName(
          V1CommonConfigKeys.AWSCredentialsProviderProviderClassName,
          className,
          validateClientClasses
        )
      },
      awsCredentialsProviderClassName = {
        val className = config.getAs[String](
          V1CommonConfigKeys.awsCredentialsProviderClassNameKey
        )
        ClassCheckUtils.requireClassByName(
          V1CommonConfigKeys.AWSCredentialsProviderClassName,
          className,
          validateClientClasses
        )
      }
    )
    logger.debug("result = {}", result)
    result
  }

  /** Validates the optional builder customizers of the v1 client. The expected type is the JDK consumer, so a class of
    * another type is rejected as an IllegalArgumentException, while a name without a class is reported as a
    * ClassNotFoundException.
    */
  private def requireClientBuilderCustomizers(config: Config, classNameValidation: Boolean): Unit = {
    Seq(syncClientBuilderCustomizerClassNameKey, asyncClientBuilderCustomizerClassNameKey).foreach { key =>
      config.getAs[String](key).foreach { className =>
        ClassCheckUtils.requireClassByName(ClientBuilderCustomizerClassName, className, classNameValidation)
      }
    }
  }

  private[dynamodb] def syncClientBuilderCustomizerClassName(sourceConfig: Config): Option[String] =
    sourceConfig.getAs[String](syncClientBuilderCustomizerClassNameKey)

  private[dynamodb] def asyncClientBuilderCustomizerClassName(sourceConfig: Config): Option[String] =
    sourceConfig.getAs[String](asyncClientBuilderCustomizerClassNameKey)

  /** Whether the expected types of this client version are on the classpath. Those types live in the v1 client module,
    * which a deployment that selects another version does not carry; without that module the names of this version
    * cannot be validated, and the missing module surfaces when that client is built.
    */
  private def isClassAvailable(className: String): Boolean =
    try {
      Class.forName(className, false, getClass.getClassLoader)
      true
    } catch {
      case _: ClassNotFoundException => false
    }
}

final case class DynamoDBClientV1Config(
    sourceConfig: Config,
    dispatcherName: Option[String],
    clientConfiguration: ClientConfiguration,
    requestMetricCollectorProviderClassName: String,
    requestMetricCollectorClassName: Option[String],
    monitoringListenerProviderClassName: String,
    monitoringListenerClassName: Option[String],
    requestHandlersProviderClassName: String,
    requestHandlerClassNames: Seq[String],
    csmConfigurationProviderProviderClassName: String,
    csmConfigurationProviderClassName: Option[String],
    awsCredentialsProviderProviderClassName: String,
    awsCredentialsProviderClassName: Option[String]
)
