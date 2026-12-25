package com.kafkasl.phonewhisper

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class YiddishJobStopTest {
    /** Stop on a shared recording shuts ShareActivity's threads down while one waits to ask for the job again. */
    @Test fun stoppingAShareWhileItsJobIsTypedThrowsNothing() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().body("""{"job":"1","done":false}""").build()
        }
        server.start()
        val oldBase = YiddishServer.base
        YiddishServer.base = server.url("/").toString().trimEnd('/')
        val thrown = AtomicReference<Throwable>()
        lateinit var worker: Thread
        val pool = Executors.newFixedThreadPool(1) { r ->
            Thread(r).apply { setUncaughtExceptionHandler { _, e -> thrown.set(e) } }.also { worker = it }
        }
        try {
            pool.execute { YiddishServer.transcribeJob(FakeContext(), ByteArray(44), "1", "install", "app-share", 1.0) {} }
            // The job has started and the thread waits before it asks how far it is.
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (worker.stackTrace.none { it.className == "java.lang.Thread" && it.methodName == "sleep" }) {
                assertTrue("the job should start", System.nanoTime() < end)
                Thread.yield()
            }
            pool.shutdownNow()
            // The thread itself, not the pool: an exception is reported after the pool counts as finished.
            worker.join(10_000)
            assertFalse(worker.isAlive)
            assertNull(thrown.get())
        } finally {
            pool.shutdownNow()
            YiddishServer.base = oldBase
            server.close()
        }
    }
}
