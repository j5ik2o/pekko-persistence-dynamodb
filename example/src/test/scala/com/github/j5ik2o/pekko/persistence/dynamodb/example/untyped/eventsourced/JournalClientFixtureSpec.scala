package com.github.j5ik2o.pekko.persistence.dynamodb.example.untyped.eventsourced

import java.io.{ BufferedReader, InputStreamReader }
import java.net.{ InetAddress, ServerSocket, Socket }
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.{ CompletableFuture, CountDownLatch, TimeUnit }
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

    for (partialBody <- Seq(false, true)) {
      val stalled = if (partialBody) "stops after a partial body" else "sends no reply"
      s"finish a relay and close its upstream connection when the upstream $stalled" in {
        CounterSpec.withResource(new ServerSocket(0, 1, loopback))(_.close()) { upstream =>
          upstream.setSoTimeout(4000)
          CounterSpec.withResource(
            new LowerDeleteReplyProxy(upstream.getLocalPort, requestTimeout = Duration.ofSeconds(1))
          )(_.close()) { proxy =>
            CounterSpec.withResource(new Socket(loopback, proxy.port))(_.close()) { client =>
              client.setSoTimeout(5000)
              val request =
                "POST / HTTP/1.1\r\nHost: localhost\r\nX-Amz-Target: DynamoDB_20120810.Query\r\nContent-Length: 0\r\n\r\n"
              client.getOutputStream.write(request.getBytes(StandardCharsets.US_ASCII))
              CounterSpec.withResource(upstream.accept())(_.close()) { accepted =>
                accepted.setSoTimeout(5000)
                val reader =
                  new BufferedReader(new InputStreamReader(accepted.getInputStream, StandardCharsets.US_ASCII))
                assert(reader.readLine().startsWith("POST "))
                var header = reader.readLine()
                while (header != null && header.nonEmpty) header = reader.readLine()
                assert(header == "")
                if (partialBody) {
                  accepted.getOutputStream.write(
                    "HTTP/1.1 200 OK\r\nContent-Length: 8\r\n\r\nx".getBytes(StandardCharsets.US_ASCII)
                  )
                  accepted.getOutputStream.flush()
                }
                // Keep the upstream peer open through both EOF checks and the proxy shutdown.
                assert(client.getInputStream.read() == -1)
                assert(reader.read() == -1)
                assert(proxy.trace.isEmpty && !proxy.lost)
                CompletableFuture.runAsync(() => proxy.close()).get(5, TimeUnit.SECONDS)
              }
            }
          }
        }
      }
    }
  }
}
