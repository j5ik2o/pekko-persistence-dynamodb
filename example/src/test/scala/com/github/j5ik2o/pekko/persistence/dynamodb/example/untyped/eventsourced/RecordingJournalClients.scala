package com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced

import com.github.j5ik2o.pekko.persistence.dynamodb.context.PluginContext
import org.apache.pekko.actor.ActorSystem

import java.lang.reflect.{ InvocationHandler, InvocationTargetException, Method, Proxy }
import java.util.concurrent.ConcurrentLinkedQueue
import scala.collection.concurrent.TrieMap
import scala.jdk.CollectionConverters._
import scala.reflect.ClassTag

/** Records which methods each client supplied through the public factory actually receives. */
private[eventsourced] object RecordingJournalClients {
  private val records = TrieMap.empty[ActorSystem, ConcurrentLinkedQueue[ConcurrentLinkedQueue[String]]]

  def withClients[A](system: ActorSystem)(f: (() => Vector[Vector[String]]) => A): A = {
    val clients = new ConcurrentLinkedQueue[ConcurrentLinkedQueue[String]]
    require(records.putIfAbsent(system, clients).isEmpty)
    try f(() => clients.asScala.map(_.asScala.toVector).toVector)
    finally records.remove(system)
  }

  def record[T <: AnyRef: ClassTag](ctx: PluginContext, delegate: T): T = {
    val calls = new ConcurrentLinkedQueue[String]()
    records(ctx.system).add(calls)
    val api = implicitly[ClassTag[T]].runtimeClass
    Proxy
      .newProxyInstance(
        api.getClassLoader,
        Array(api),
        new InvocationHandler {
          override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
            calls.add(method.getName)
            try method.invoke(delegate, Option(args).getOrElse(Array.empty[AnyRef]): _*)
            catch { case e: InvocationTargetException => throw e.getCause }
          }
        }
      ).asInstanceOf[T]
  }
}
