package com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced

import java.io.IOException
import java.net.{ InetAddress, ServerSocket, Socket }
import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, Executors, TimeUnit }
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._

/** Observe the client end of each HTTP connection to this suite's private endpoint. Only EOF from the SDK satisfies the
  * latch. Closing the observer itself cannot pass the test.
  */
private[eventsourced] final class JournalClientConnections(upstreamPort: Int) extends AutoCloseable {
  private val loopback = InetAddress.getByName("127.0.0.1")
  private val server   = new ServerSocket(0, 16, loopback)
  private val workers  = Executors.newCachedThreadPool()
  private final class Connection(val client: Socket, val upstream: Socket) {
    val clientEof = new CountDownLatch(1)
    def close(): Unit = try client.close()
    finally upstream.close()
  }
  private val connections = new ConcurrentLinkedQueue[Connection]

  private def forward(from: Socket, to: Socket, onEof: () => Unit): Unit =
    try {
      from.getInputStream.transferTo(to.getOutputStream)
      onEof()
      to.shutdownOutput()
    } catch {
      case _: IOException if server.isClosed => ()
    }

  workers.execute(() => {
    try {
      while (!server.isClosed) {
        val client = server.accept()
        val pair   = new Connection(client, new Socket(loopback, upstreamPort))
        connections.add(pair)
        workers.execute(() => forward(pair.client, pair.upstream, () => pair.clientEof.countDown()))
        workers.execute(() => forward(pair.upstream, pair.client, () => ()))
      }
    } catch {
      case _: IOException if server.isClosed => ()
    }
  })

  def port: Int            = server.getLocalPort
  def openConnections: Int = connections.asScala.count(_.clientEof.getCount != 0)
  def remainingPortsAfterDispose(timeout: FiniteDuration): Set[Int] = {
    val deadline = timeout.fromNow
    connections.asScala
      .filterNot(_.clientEof.await(deadline.timeLeft.toNanos, TimeUnit.NANOSECONDS))
      .map(_.upstream.getLocalPort).toSet
  }

  override def close(): Unit = {
    server.close()
    connections.asScala.foreach(_.close())
    workers.shutdownNow()
    ()
  }
}
