package com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced

import java.net.{ InetAddress, ServerSocket, Socket }
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.{ CountDownLatch, TimeUnit }
import org.scalatest.wordspec.AnyWordSpec

class JournalClientFixtureSpec extends AnyWordSpec {
  private val loopback = InetAddress.getByName("127.0.0.1")

  "the journal HTTP fixtures" should {
    "release outer acquisitions after construction or inner cleanup fails" in {
      for (construction <- Seq(true, false)) {
        val closed = scala.collection.mutable.ArrayBuffer.empty[String]
        val failed = new IllegalStateException("fixture failure")
        val caught = intercept[IllegalStateException] {
          CounterSpec.withResource("proxy")(closed += _) { _ =>
            CounterSpec.withResource("driver")(closed += _) { _ =>
              CounterSpec.withResource(if (construction) throw failed else "dao") { name =>
                closed += name
                throw failed
              }(_ => ())
            }
          }
        }
        assert(caught eq failed)
        assert(closed.toVector == (if (construction) Vector("driver", "proxy") else Vector("dao", "driver", "proxy")))
      }
    }

    "close a socket accepted before shutdown but registered afterwards" in {
      CounterSpec.withResource(new ServerSocket(0, 1, loopback))(_.close()) { upstream =>
        val accepted = new CountDownLatch(1)
        val resume   = new CountDownLatch(1)
        val observer = new JournalClientConnections(
          upstream.getLocalPort,
          () => {
            accepted.countDown()
            // shutdownNow interrupts the accept thread; continue past the barrier just as a completed accept can.
            try resume.await(3, TimeUnit.SECONDS)
            catch { case _: InterruptedException => () }
          }
        )
        try {
          val client = new Socket(loopback, observer.port)
          try {
            client.setSoTimeout(3000)
            assert(accepted.await(3, TimeUnit.SECONDS))
            observer.close()
            resume.countDown()
            assert(client.getInputStream.read() == -1)
            assert(observer.openConnections == 0)
            upstream.setSoTimeout(200)
            intercept[java.net.SocketTimeoutException](upstream.accept().close())
          } finally client.close()
        } finally { resume.countDown(); observer.close() }
      }
    }

    "close an accepted client after an upstream connection failure" in {
      // Port zero is never a listening server. The observer bounds even a dropped local connection attempt.
      val observer = new JournalClientConnections(0)
      try {
        val client = new Socket(loopback, observer.port)
        try {
          client.setSoTimeout(8000)
          assert(client.getInputStream.read() == -1)
          assert(observer.openConnections == 0)
        } finally client.close()
      } finally observer.close()
    }

    "finish a relay whose upstream accepts the request but sends no reply" in {
      val upstream = new ServerSocket(0, 1, loopback)
      try {
        upstream.setSoTimeout(3000)
        val proxy = new LowerDeleteReplyProxy(upstream.getLocalPort, requestTimeout = Duration.ofMillis(500))
        try {
          val client = new Socket(loopback, proxy.port)
          try {
            client.setSoTimeout(4000)
            val request =
              "POST / HTTP/1.1\r\nHost: localhost\r\nX-Amz-Target: DynamoDB_20120810.Query\r\nContent-Length: 0\r\n\r\n"
            client.getOutputStream.write(request.getBytes(StandardCharsets.US_ASCII))
            val accepted = upstream.accept()
            try {
              assert(client.getInputStream.read() == -1)
              assert(proxy.trace.isEmpty && !proxy.lost)
            } finally accepted.close()
          } finally client.close()
        } finally proxy.close()
      } finally upstream.close()
    }
  }
}
