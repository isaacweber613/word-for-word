package com.kafkasl.phonewhisper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** What was said must survive the app stopping, a full storage and a lost answer (review 2026-12-23). */
class RecordingTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(app.filesDir, "recording")
    private val before = HistoryStore.all(app).map { it.time }.toSet()
    private val speech = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        .open("speech15s.pcm").use { it.readBytes() }

    @Before fun empty() { dir.deleteRecursively() }

    @After fun clean() {
        dir.deleteRecursively()
        HistoryStore.all(app).filter { it.time !in before }.forEach { HistoryStore.delete(app, it) }
    }

    private fun Recording.speak() = apply { for (at in speech.indices step 640) write(speech.copyOfRange(at, at + 640), 640) }
    private fun added() = HistoryStore.all(app).filter { it.time !in before }

    @Test fun aRecordingCutOffIsInHistoryWithItsSoundAtTheNextStart() {
        Recording.start(app).speak() // never closed or deleted, as when Android stops the app
        Recording.recover(app, Recording.leftover(app))
        val entry = added().single()
        assertEquals(Recording.INTERRUPTED, entry.error)
        assertTrue(HistoryStore.audioFile(app, entry)!!.length() > 10_000)
        assertEquals("nothing left to recover twice", 0, Recording.leftover(app).size)
    }

    @Test fun aRecordingHistoryAlreadyHasDoesNotComeBack() {
        val rec = Recording.start(app).speak()
        rec.close()
        assertTrue(HistoryStore.addWithAudio(app, rec, "", "", "no connection"))
        rec.saved()
        HistoryStore.delete(app, added().single()) // the person deleted it while Try again was still offered
        assertArrayEquals("another try still has the sound", speech, rec.pcm())
        Recording.recover(app, Recording.leftover(app))
        assertEquals(0, added().size)
        assertEquals(0, Recording.leftover(app).size)
    }

    @Test fun soundTheStorageRefusesStaysInMemory() {
        val notAFolder = File(app.cacheDir, "not-a-folder").apply { writeText("x") }
        try {
            val rec = Recording(notAFolder).speak()
            rec.close()
            assertNull(rec.wholeFile())
            assertArrayEquals(speech, rec.pcm())
        } finally { notAFolder.delete() }
    }

    @Test fun deletedAndTooShortRecordingsLeaveNothing() {
        Recording.start(app).speak().delete()
        Recording(dir, 1).write(speech, 640)
        Recording.recover(app, Recording.leftover(app))
        assertEquals(0, added().size)
        assertFalse(dir.listFiles().orEmpty().isNotEmpty())
    }

    @Test fun tryingAgainSendsTheSameFileUnderTheSameName() {
        val prefs = app.getSharedPreferences("phonewhisper", Context.MODE_PRIVATE)
        val oldKey = prefs.getString("api_key", null)
        val oldCode = prefs.getString("access_code", null)
        val oldUrl = TranscriberClient.serverUrl
        val got = java.util.Collections.synchronizedList(ArrayList<Pair<String?, ByteArray>>())
        // Takes the recording and drops the line without an answer, like a phone that lost its signal.
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                thread {
                    try { s.use {
                        val input = it.getInputStream().buffered()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) { val b = input.read(); if (b < 0) return@thread; head.append(b.toChar()) }
                        val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: return@thread
                        val body = ByteArray(length)
                        java.io.DataInputStream(input).readFully(body)
                        got += Regex("(?i)x-recording-id: (\\S+)").find(head)?.groupValues?.get(1) to body
                    } } catch (_: Exception) {}
                }
            }
        }
        try {
            prefs.edit().remove("api_key").putString("access_code", "ABCDEFGHJKLM").commit()
            TranscriberClient.serverUrl = "http://127.0.0.1:${server.localPort}/v1/transcriptions"
            val rec = Recording.start(app)
            val take = CloudTranscription.begin(app, null, rec.id)
            for (at in speech.indices step 640) speech.copyOfRange(at, at + 640).let { rec.write(it, 640); take.write(it, 640) }
            rec.close()
            for (t in listOf(take, null)) {
                val done = CountDownLatch(1)
                CloudTranscription.send(app, rec, t) { assertNotNull(it.failure); done.countDown() }
                assertTrue(done.await(20, TimeUnit.SECONDS))
            }
            assertTrue("both tries arrived: ${got.size}", got.size >= 2)
            assertEquals(setOf(rec.id), got.map { it.first }.toSet())
            assertArrayEquals(got.first().second, got.last().second)
        } finally {
            server.close()
            TranscriberClient.serverUrl = oldUrl
            prefs.edit().apply {
                if (oldKey == null) remove("api_key") else putString("api_key", oldKey)
                if (oldCode == null) remove("access_code") else putString("access_code", oldCode)
            }.commit()
        }
    }
}
