package com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced

import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import com.typesafe.config.ConfigFactory

import java.net.{ InetSocketAddress, URI }
import java.net.http.{ HttpClient, HttpRequest, HttpResponse }
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.{ CompletableFuture, ConcurrentLinkedQueue, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }
import scala.jdk.CollectionConverters._

/** Forwards only to this suite's loopback DynamoDB Local. Drop the response after Local commits a chosen Delete. */
private[eventsourced] final class LowerDeleteReplyProxy(
    localPort: Int,
    beforeQuery: () => Unit = () => (),
    requestTimeout: Duration = Duration.ofSeconds(10),
    onRequest: (String, Map[String, String]) => Unit = (_, _) => ()
) extends AutoCloseable {
  private val server               = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
  private val local                = URI.create(s"http://127.0.0.1:$localPort/")
  private val client               = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
  private val dropped              = new AtomicBoolean()
  @volatile private var selected   = Option.empty[(String, String)]
  private val putPorts             = new ConcurrentLinkedQueue[Int]()
  def ordinaryWritePorts: Set[Int] = putPorts.asScala.toSet
  private val refuseOnce           = new AtomicReference[Option[String]](None)
  def refuseNext(operation: String): Unit = {
    completed.clear()
    refuseOnce.set(Some(operation))
  }
  final case class Transmission(
      operation: String,
      key: Option[(String, String)],
      status: Int,
      invocation: Option[String],
      attempt: Option[String]
  )
  private val completed                        = new ConcurrentLinkedQueue[Transmission]()
  def trace: Vector[Transmission]              = completed.asScala.toVector
  def arm(key: Option[(String, String)]): Unit = { completed.clear(); selected = key }
  def lost: Boolean                            = dropped.get()
  def port: Int                                = server.getAddress.getPort

  private def relay(exchange: HttpExchange): Unit = try {
    val bytes = exchange.getRequestBody.readAllBytes()
    val req = HttpRequest.newBuilder(local).timeout(requestTimeout).POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
    val headers = exchange.getRequestHeaders
    headers.asScala.foreach { case (k, values) =>
      if (
        !Set("host", "content-length", "connection", "expect", "transfer-encoding", "upgrade").contains(
          k.toLowerCase(java.util.Locale.ROOT)
        )
      )
        values.asScala.foreach(v => req.header(k, v))
    }
    val op = headers.getFirst("X-Amz-Target").split("\\.").last
    val capturedHeaders = headers.asScala.collect {
      case (k, values) if values != null && !values.isEmpty =>
        k.toLowerCase(java.util.Locale.ROOT) -> values.get(0)
    }.toMap
    onRequest(op, capturedHeaders)
    if (op == "Query") beforeQuery()
    if (op == "PutItem") putPorts.add(exchange.getRemoteAddress.getPort)
    val key = if (op == "DeleteItem") {
      val item = ConfigFactory.parseString(new String(bytes, StandardCharsets.UTF_8)).getConfig("Key")
      Some(item.getString("pkey.S") -> item.getString("skey.S"))
    } else None
    def record(status: Int): Unit = completed.add(
      Transmission(
        op,
        key,
        status,
        Option(headers.getFirst("amz-sdk-invocation-id")),
        Option(headers.getFirst("amz-sdk-request"))
      )
    )
    val pending = refuseOnce.get()
    if (pending.contains(op) && refuseOnce.compareAndSet(pending, None)) {
      record(503)
      exchange.sendResponseHeaders(503, -1)
    } else {
      val started = System.nanoTime()
      val result  = client.send(req.build(), HttpResponse.BodyHandlers.ofInputStream())
      val input   = result.body()
      val body =
        try {
          val read      = CompletableFuture.supplyAsync(() => input.readAllBytes())
          val remaining = requestTimeout.toNanos - (System.nanoTime() - started)
          read.get(remaining, TimeUnit.NANOSECONDS)
        } finally input.close() // Cancels an incomplete response even after its headers have arrived.
      record(result.statusCode())
      if (!(key.nonEmpty && key == selected && result.statusCode() == 200 && dropped.compareAndSet(false, true))) {
        result.headers().map().asScala.foreach { case (k, values) =>
          if (!Set("content-length", "transfer-encoding", "connection").contains(k.toLowerCase(java.util.Locale.ROOT)))
            values.asScala.foreach(v => exchange.getResponseHeaders.add(k, v))
        }
        exchange.sendResponseHeaders(result.statusCode(), body.length.toLong)
        exchange.getResponseBody.write(body)
      }
    }
  } finally exchange.close()

  server.createContext("/", exchange => relay(exchange))
  server.start()
  override def close(): Unit = server.stop(0)
}
