package com.kafkasl.phonewhisper

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

class FastFallbackTest {
    @Test fun `streaming uses OkHttp defaults and the final upload shares its pool`() {
        val defaults = OkHttpClient()
        val stream = TranscriberClient.client
        val final = TranscriberClient.fullResponseClient
        assertEquals(defaults.connectTimeoutMillis, stream.connectTimeoutMillis)
        assertEquals(defaults.readTimeoutMillis, stream.readTimeoutMillis)
        assertEquals(defaults.writeTimeoutMillis, stream.writeTimeoutMillis)
        assertEquals(defaults.pingIntervalMillis, stream.pingIntervalMillis)
        assertEquals(defaults.retryOnConnectionFailure, stream.retryOnConnectionFailure)
        assertSame(stream.connectionPool, final.connectionPool)
        assertEquals(70_000, final.readTimeoutMillis)
    }

    @Test fun `an unanswered warm-up on an old HTTP2 connection cannot hold the audio behind it`() {
        val pending = CountDownLatch(1)
        val release = CountDownLatch(1)
        val h2 = listOf(Protocol.H2_PRIOR_KNOWLEDGE)
        val server = MockWebServer()
        server.protocols = h2
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    pending.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                return MockResponse.Builder().code(204).build()
            }
        }
        server.start()
        val base = TranscriberClient.client.newBuilder().protocols(h2).proxy(Proxy.NO_PROXY)
            .callTimeout(5, TimeUnit.SECONDS).build()
        val request = Request.Builder().url(server.url("/audio")).build()
        val warm = UploadTiming("server", "", "head")
        try {
            base.newCall(request).execute().close()
            val previous = server.takeRequest()
            val probe = base.newBuilder().eventListener(warm).build()
            val head = java.util.concurrent.FutureTask {
                probe.newCall(request.newBuilder().head().build()).execute().close()
            }
            Thread(head).start()
            assertTrue(pending.await(5, TimeUnit.SECONDS))
            val check = server.takeRequest()
            assertEquals(previous.connectionIndex, check.connectionIndex)
            assertTrue(warm.waitingOnReusedHttp2)
            val post = request.newBuilder().post("audio".toRequestBody()).build()
            val fresh = TranscriberClient.uploadClient(base, warm)
            assertEquals(base.readTimeoutMillis, fresh.readTimeoutMillis)
            assertEquals(base.writeTimeoutMillis, fresh.writeTimeoutMillis)
            assertEquals(base.connectTimeoutMillis, fresh.connectTimeoutMillis)
            assertSame(base.dispatcher, fresh.dispatcher)
            fresh.newCall(post).execute().close()
            val upload = server.takeRequest()
            assertNotEquals(check.connectionIndex, upload.connectionIndex)
            assertEquals("audio", upload.body?.utf8())
            assertEquals(3, server.requestCount)
            release.countDown()
            head.get(5, TimeUnit.SECONDS)
            assertSame(base, TranscriberClient.uploadClient(base, warm))
            assertSame(base, TranscriberClient.uploadClient(base, null))
            // A successful probe still lets the next upload use the existing socket.
            TranscriberClient.uploadClient(base, warm).newCall(post).execute().close()
            assertEquals(check.connectionIndex, server.takeRequest().connectionIndex)
        } finally {
            release.countDown()
            server.close()
        }
    }

    @Test fun `a stalled first address is cancelled and only the winning route uploads audio`() {
        val stalled = InetAddress.getByName("127.0.0.2")
        val reachable = InetAddress.getByName("127.0.0.1")
        val attempts = ConcurrentLinkedQueue<InetAddress>()
        val cancelled = CountDownLatch(1)
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(204).build())
        server.start(reachable, 0)
        try {
            val client = TranscriberClient.client.newBuilder()
                .proxy(Proxy.NO_PROXY)
                .dns(object : Dns {
                    override fun lookup(hostname: String) = listOf(stalled, reachable)
                })
                .socketFactory(object : SocketFactory() {
                    override fun createSocket() = object : Socket() {
                        @Volatile private var blocked = false

                        override fun connect(endpoint: SocketAddress, timeout: Int) {
                            val address = (endpoint as InetSocketAddress).address
                            attempts.add(address)
                            if (address != stalled) return super.connect(endpoint, timeout)
                            blocked = true
                            // The first route never completes on its own. A sequential client
                            // hits the call deadline without ever reaching the second address.
                            cancelled.await(timeout.toLong(), TimeUnit.MILLISECONDS)
                            throw SocketException("Stalled socket closed")
                        }

                        override fun close() {
                            if (blocked) cancelled.countDown()
                            super.close()
                        }
                    }

                    override fun createSocket(host: String, port: Int) = error("Unexpected direct connection")
                    override fun createSocket(host: InetAddress, port: Int) = error("Unexpected direct connection")
                    override fun createSocket(host: String, port: Int, local: InetAddress, bind: Int) = error("Unexpected bind")
                    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, bind: Int) = error("Unexpected bind")
                })
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder().url("http://upload.test:${server.port}/audio")
                .post("audio".toRequestBody()).build()
            client.newCall(request).execute().use { assertEquals(204, it.code) }
            assertTrue("The losing socket stayed open", cancelled.await(1, TimeUnit.SECONDS))
            assertEquals(listOf(stalled, reachable), attempts.toList())
            assertEquals(1, server.requestCount)
            assertEquals("audio", server.takeRequest().body?.utf8())
        } finally {
            cancelled.countDown()
            server.close()
        }
    }
}
