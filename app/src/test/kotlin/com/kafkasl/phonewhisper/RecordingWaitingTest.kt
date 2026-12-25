package com.kafkasl.phonewhisper

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The server keeps what counts a recording once only while the app says Try again can still send it. */
class RecordingWaitingTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val oldUrl = TranscriberClient.serverUrl

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().body("""{"text":"hi"}""").build()
        }
        server.start()
        TranscriberClient.serverUrl = server.url("/v1/transcriptions").toString()
    }

    @After fun tearDown() {
        TranscriberClient.serverUrl = oldUrl
        server.close()
    }

    /** What the server is told with a recording and with a question about the hours left. */
    private fun said(): List<String?> {
        val done = CountDownLatch(1)
        TranscriberClient.transcribe(TranscriberClient.Target("", "m", false, "auto", deviceId = "d"), ByteArray(10), "ogg") { done.countDown() }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        val usage = FreeMinutes.identify(okhttp3.Request.Builder().url("http://localhost/"), FakeContext()).build()
        return listOf(server.takeRequest().headers["X-Recording-Waiting"], usage.header("X-Recording-Waiting"))
    }

    @Test fun everyRequestSaysWhetherARecordingWaits() {
        assertEquals(listOf(null, null), said())
        val rec = Recording(folder.root)
        rec.tries.waiting = true
        assertEquals(listOf("1", "1"), said())
        // Another recording typed or thrown away changes nothing; this one does.
        Recording(folder.root, 1).delete()
        assertEquals(listOf("1", "1"), said())
        rec.delete()
        assertEquals(listOf(null, null), said())
    }

    @Test fun aSharedPieceTriedAgainIsTheSameRecording() {
        val app = FakeContext()
        app.getSharedPreferences("phonewhisper", 0).edit().putString("access_code", "AAAABBBBCCCC").apply()
        val tries = CloudTranscription.Tries().apply { sent = byteArrayOf(1, 2, 3) to 1.0 }
        val got = List(2) {
            val done = CountDownLatch(1)
            CloudTranscription.run(app, ByteArray(44), tries) { done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            server.takeRequest().let { it.headers["X-Recording-Id"] to it.body }
        }
        assertEquals(tries.id, got[0].first)
        assertEquals(got[0], got[1])
    }
}
