package com.kafkasl.phonewhisper

import mockwebserver3.MockWebServer
import mockwebserver3.MockResponse
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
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
