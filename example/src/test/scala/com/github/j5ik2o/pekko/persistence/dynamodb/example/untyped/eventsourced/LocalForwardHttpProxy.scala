package com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced

import java.io.{ ByteArrayOutputStream, IOException, InputStream }
import java.net.{ InetAddress, InetSocketAddress, ServerSocket, Socket }
import java.nio.charset.StandardCharsets
import java.util.concurrent.{ ConcurrentLinkedQueue, Executors }
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters._

/** Loopback-only HTTP/1.1 forward proxy for tests. Supports both HTTP CONNECT tunnels (used by Netty async HTTP client)
  * and plain HTTP proxy requests (used by Apache HTTP client for http:// targets), forwarding every connection to the
  * suite's private loopback reply proxy.
  */
private[eventsourced] final class LocalForwardHttpProxy(upstreamPort: Int) extends AutoCloseable {
  private val loopback    = InetAddress.getByName("127.0.0.1")
  private val server      = new ServerSocket(0, 32, loopback)
  private val workers     = Executors.newCachedThreadPool()
  private val connections = new ConcurrentLinkedQueue[Socket]()
  private val connects    = new AtomicInteger(0)
  private val plains      = new AtomicInteger(0)

  def port: Int            = server.getLocalPort
  def connectCount: Int    = connects.get()
  def plainProxyCount: Int = plains.get()
  def totalRouted: Int     = connectCount + plainProxyCount

  private def readLine(in: InputStream): Option[String] = {
    val buf  = new ByteArrayOutputStream()
    var prev = -1
    var b    = in.read()
    while (b != -1) {
      if (b == '\n') {
        val raw = buf.toByteArray
        val len = if (prev == '\r' && raw.length > 0) raw.length - 1 else raw.length
        return Some(new String(raw, 0, len, StandardCharsets.US_ASCII))
      }
      buf.write(b)
      prev = b
      b = in.read()
    }
    if (buf.size() == 0) None else Some(new String(buf.toByteArray, StandardCharsets.US_ASCII))
  }

  private def pipe(from: Socket, to: Socket): Unit =
    try {
      from.getInputStream.transferTo(to.getOutputStream)
      try to.shutdownOutput()
      catch { case _: IOException => () }
    } catch {
      case _: IOException => ()
    }

  private def handle(client: Socket): Unit = {
    connections.add(client)
    var upstream: Socket = null
    try {
      client.setSoTimeout(15000)
      val in = client.getInputStream
      readLine(in).foreach { firstLine =>
        upstream = new Socket()
        connections.add(upstream)
        upstream.connect(new InetSocketAddress(loopback, upstreamPort), 5000)
        if (firstLine.startsWith("CONNECT ")) {
          var header = readLine(in)
          while (header.exists(_.nonEmpty)) header = readLine(in)
          connects.incrementAndGet()
          client.getOutputStream.write(
            "HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
          )
          client.getOutputStream.flush()
        } else {
          plains.incrementAndGet()
          upstream.getOutputStream.write((firstLine + "\r\n").getBytes(StandardCharsets.US_ASCII))
          upstream.getOutputStream.flush()
        }
        val downstream = upstream
        workers.execute(() => pipe(downstream, client))
        pipe(client, downstream)
      }
    } catch {
      case _: IOException => ()
    } finally {
      try client.close()
      catch { case _: IOException => () }
      if (upstream != null)
        try upstream.close()
        catch { case _: IOException => () }
    }
  }

  workers.execute(() => {
    try
      while (!server.isClosed) {
        val s = server.accept()
        workers.execute(() => handle(s))
      }
    catch {
      case _: IOException if server.isClosed => ()
    }
  })

  override def close(): Unit = {
    try server.close()
    catch { case _: IOException => () }
    connections.asScala.foreach { s =>
      try s.close()
      catch { case _: IOException => () }
    }
    workers.shutdownNow()
  }
}
