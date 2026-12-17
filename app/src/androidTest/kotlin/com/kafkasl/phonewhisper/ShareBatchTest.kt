package com.kafkasl.phonewhisper

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Isaac (2026-12-15): sharing 13 files to the regular cloud model should send them all at once,
 * not one after another. The fake server holds every answer until all 13 requests have arrived.
 */
class ShareBatchTest {
    @Test fun thirteenSharedFilesGoTogether() {
        val test = InstrumentationRegistry.getInstrumentation()
        val app = ApplicationProvider.getApplicationContext<Context>()
        val prefs = app.getSharedPreferences("phonewhisper", Context.MODE_PRIVATE)
        val oldKey = prefs.getString("api_key", null)
        val oldLang = prefs.getString("language", null)
        val oldAccess = prefs.getString("access_code", null)
        val oldModel = prefs.getString("cloud_model", null)
        val oldUrl = TranscriberClient.openRouterUrl

        val arrived = CountDownLatch(13)
        val release = CountDownLatch(1)
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(name = "share-batch-server") {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                thread(name = "share-batch-reply") {
                    socket.use { s ->
                        try {
                            val input = s.getInputStream().buffered()
                            val head = StringBuilder()
                            while (!head.endsWith("\r\n\r\n")) {
                                val b = input.read()
                                if (b < 0) return@use
                                head.append(b.toChar())
                            }
                            val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                            var left = length
                            val buf = ByteArray(8192)
                            while (left > 0) {
                                val n = input.read(buf, 0, minOf(buf.size, left))
                                if (n < 0) break
                                left -= n
                            }
                            arrived.countDown()
                            if (!failed.get()) release.await(5, TimeUnit.SECONDS)
                            val json = "{\"text\":\"Note\"}".toByteArray()
                            val out = s.getOutputStream()
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n").toByteArray())
                            out.write(json)
                            out.flush()
                        } catch (_: Exception) {}
                    }
                }
            }
        }

        val dir = File(app.cacheDir, "share-batch-test").apply { deleteRecursively(); mkdirs() }
        val pcm = ByteArray(16000)
        test.context.assets.open("speech15s.pcm").use { input ->
            var at = 0
            while (at < pcm.size) {
                val n = input.read(pcm, at, pcm.size - at)
                if (n < 0) break
                at += n
            }
        }
        val wav = WavWriter.encode(pcm)
        val ogg = OggOpus.encode(wav)
        val audio = ogg ?: wav
        val ext = if (ogg != null) "ogg" else "wav"
        val files = (0 until 13).map { File(dir, "note$it.$ext").apply { writeBytes(audio) } }
        val expected = List(13) { "Note" }.joinToString("\n\n")
        var entry: Long? = null
        var scenario: ActivityScenario<ShareActivity>? = null
        try {
            prefs.edit().putString("api_key", "test-key").putString("language", "auto")
                .remove("access_code").remove("cloud_model").commit()
            TranscriberClient.openRouterUrl = "http://127.0.0.1:${server.localPort}/v1/transcriptions"
            val intent = Intent(app, ShareActivity::class.java).apply {
                action = Intent.ACTION_SEND_MULTIPLE
                type = if (ogg != null) "audio/ogg" else "audio/wav"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files.map { Uri.fromFile(it) }))
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            scenario = ActivityScenario.launch<ShareActivity>(intent)
            val allTogether = arrived.await(5, TimeUnit.SECONDS)
            if (!allTogether) failed.set(true)
            // Restoring the original share while all requests are in flight must not append
            // the 13 files a second time or cancel the batch.
            scenario.onActivity {
                test.callActivityOnNewIntent(it, Intent(intent).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
            }
            release.countDown()
            assertTrue("all 13 files should reach the model together, not one by one", allTogether)
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline) {
                val found = HistoryStore.all(app).firstOrNull { it.text == expected }
                if (found != null) { entry = found.time; break }
                Thread.sleep(50)
            }
            assertTrue("the 13 files should be saved as 13 paragraphs in one History entry", entry != null)
        } finally {
            release.countDown()
            server.close()
            try { scenario?.close() } catch (_: Exception) {}
            entry?.let { t -> HistoryStore.all(app).firstOrNull { it.time == t }?.let { HistoryStore.delete(app, it) } }
            prefs.edit().apply {
                if (oldKey == null) remove("api_key") else putString("api_key", oldKey)
                if (oldLang == null) remove("language") else putString("language", oldLang)
                if (oldAccess == null) remove("access_code") else putString("access_code", oldAccess)
                if (oldModel == null) remove("cloud_model") else putString("cloud_model", oldModel)
            }.commit()
            TranscriberClient.openRouterUrl = oldUrl
            dir.deleteRecursively()
        }
    }
}
