package com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced

import java.io.IOException
import java.net.{ InetAddress, InetSocketAddress, ServerSocket, Socket }
import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, Executors, TimeUnit }
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._

/** Observe the client end of each HTTP connection to this suite's private endpoint. Only EOF from the SDK satisfies the
  * latch. Closing the observer itself cannot pass the test.
  */
private[eventsourced] final class JournalClientConnections(upstreamPort: Int, beforeRegister: () => Unit = () => ())
    extends AutoCloseable {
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

  private def acceptClient(client: Socket): Unit = {
    val pair    = new Connection(client, new Socket())
    var started = false
    try {
      beforeRegister()
      val registered = synchronized {
        !server.isClosed && connections.add(pair)
      }
      if (registered) {
        pair.upstream.connect(new InetSocketAddress(loopback, upstreamPort), 5000)
        synchronized {
          if (!server.isClosed) {
            workers.execute(() => forward(pair.client, pair.upstream, () => pair.clientEof.countDown()))
            workers.execute(() => forward(pair.upstream, pair.client, () => ()))
            started = true
          }
        }
      }
    } catch {
      case _: IOException => () // An upstream connection failure must also reach the accepted client as EOF.
    } finally {
      if (!started) {
        connections.remove(pair)
        pair.close()
      }
    }
  }

  workers.execute(() => {
    try while (!server.isClosed) acceptClient(server.accept())
    catch { case _: IOException if server.isClosed => () }
  })

  def port: Int            = server.getLocalPort
  def openConnections: Int = connections.asScala.count(_.clientEof.getCount != 0)
  def remainingPortsAfterDispose(timeout: FiniteDuration): Set[Int] = {
    val deadline = timeout.fromNow
    connections.asScala
      .filterNot(_.clientEof.await(deadline.timeLeft.toNanos, TimeUnit.NANOSECONDS))
      .map(_.upstream.getLocalPort).toSet
  }

  private def closeConnections(): Unit = {
    var first: IOException = null
    connections.asScala.foreach { pair =>
      try pair.close()
      catch {
        case error: IOException =>
          if (first == null) first = error
          else if (first ne error) first.addSuppressed(error)
      }
    }
    if (first != null) throw first
  }

  override def close(): Unit = synchronized {
    try server.close()
    finally {
      try closeConnections()
      finally workers.shutdownNow()
    }
  }
}
