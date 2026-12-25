package com.kafkasl.phonewhisper

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.TextView
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Isaac (2026-12-24): with Yiddish picked, a second file shared while the first was still going took
 * the first one's answer without asking. Files shared together come back as one text with a paragraph
 * each; separate shares come back separately. A local server stands in for both models.
 */
class ShareLanguageTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val app = test.targetContext
    private val prefs = app.getSharedPreferences("phonewhisper", Context.MODE_PRIVATE)
    private val names = listOf("api_key", "language", "access_code", "cloud_model", "device_token")
    private val old = names.associateWith { prefs.getString(it, null) }
    private val hadConsent = prefs.getBoolean(YiddishServer.CONSENT, false)
    private val oldUrl = TranscriberClient.openRouterUrl
    private val oldServer = TranscriberClient.serverUrl
    private val oldBase = YiddishServer.base
    private val dir = File(app.cacheDir, "share-language-test")
    private val before = HistoryStore.all(app).map { it.time }.toSet()

    private val paths = CopyOnWriteArrayList<String>()
    /** What Word for Word's server got: each recording's name and bytes. The first gets no answer. */
    private val named = CopyOnWriteArrayList<Pair<String?, List<Byte>>>()
    private val cloudArrived = CountDownLatch(1)
    private val cloudRelease = CountDownLatch(1)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    @Before fun setUp() {
        thread(name = "share-language-server") {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                thread { try { socket.use { answer(it) } } catch (_: Exception) {} }
            }
        }
        dir.deleteRecursively()
        dir.mkdirs()
        val url = "http://127.0.0.1:${server.localPort}"
        TranscriberClient.openRouterUrl = "$url/cloud"
        YiddishServer.base = url
        prefs.edit().putString("api_key", "test-key").putString("language", "yi").remove("access_code")
            .putString("device_token", "test").remove("cloud_model").putBoolean(YiddishServer.CONSENT, true).commit()
    }

    @After fun tearDown() {
        cloudRelease.countDown()
        server.close()
        TranscriberClient.openRouterUrl = oldUrl
        TranscriberClient.serverUrl = oldServer
        YiddishServer.base = oldBase
        prefs.edit().apply {
            for ((k, v) in old) if (v == null) remove(k) else putString(k, v)
            putBoolean(YiddishServer.CONSENT, hadConsent)
        }.commit()
        HistoryStore.all(app).filter { it.time !in before }.forEach { HistoryStore.delete(app, it) }
        dir.deleteRecursively()
    }

    private fun answer(s: java.net.Socket) {
        val input = s.getInputStream().buffered()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) return
            head.append(b.toChar())
        }
        var left = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
        val body = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size, left))
            if (n < 0) break
            body.write(buf, 0, n)
            left -= n
        }
        val path = head.split(' ')[1]
        if (path == "/server" && head.startsWith("POST")) {
            named += Regex("(?i)x-recording-id: (\\S+)").find(head)?.groupValues?.get(1) to body.toByteArray().toList()
            if (named.size == 1) return
        }
        paths += path
        val json = when (path) {
            "/api/job" -> "{\"job\":\"1\"}"
            "/api/job/status" -> "{\"done\":true,\"text\":\"From the Yiddish model\"}"
            else -> {
                cloudArrived.countDown()
                cloudRelease.await(30, TimeUnit.SECONDS)
                "{\"text\":\"From the cloud model\"}"
            }
        }.toByteArray()
        s.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(json)
            flush()
        }
    }

    private fun share(name: String, audio: Boolean = true): Intent {
        val file = File(dir, name)
        if (audio) test.context.assets.open("speech15s.pcm").use { file.writeBytes(WavWriter.encode(it.readBytes().copyOf(64000))) }
        else file.writeText("not audio")
        return Intent(app, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("audio/wav")
            .putExtra(Intent.EXTRA_STREAM, Uri.fromFile(file)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun shareTogether(vararg names: String): Intent = share(names[0]).setAction(Intent.ACTION_SEND_MULTIPLE)
        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(names.map { n ->
            IntentCompat.getParcelableExtra(share(n), Intent.EXTRA_STREAM, Uri::class.java)!!
        }))

    private fun ActivityScenario<ShareActivity>.another(intent: Intent) =
        onActivity { test.callActivityOnNewIntent(it, intent) }

    /** What the box on screen says, or null when none is up. */
    private fun ActivityScenario<ShareActivity>.message(): String? {
        var text: String? = null
        onActivity { a -> text = box(a)?.takeIf { it.isShowing }?.findViewById<TextView>(android.R.id.message)?.text?.toString() }
        return text
    }

    private fun box(a: ShareActivity) = ShareActivity::class.java.getDeclaredField("dialog")
        .apply { isAccessible = true }.get(a) as? AlertDialog

    private fun ActivityScenario<ShareActivity>.press(button: Int) {
        onActivity { box(it)!!.getButton(button).performClick() }
        test.waitForIdleSync()
    }

    private fun until(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!check()) {
            assertTrue(what, System.currentTimeMillis() < end)
            Thread.sleep(50)
        }
    }

    private fun added() = HistoryStore.all(app).filter { it.time !in before }.map { it.text }

    @Test fun secondShareAsksAndEachFileGoesToItsOwnModel() {
        ActivityScenario.launch<ShareActivity>(share("one.wav")).use { s ->
            assertEquals(QUESTION, s.message())
            s.press(AlertDialog.BUTTON_NEGATIVE)
            assertTrue(cloudArrived.await(15, TimeUnit.SECONDS))
            s.another(share("two.wav"))
            assertEquals("the second share should ask too", QUESTION, s.message())

            // The first file comes back on its own, and that must not close the open question.
            cloudRelease.countDown()
            until("the first file should be saved without waiting") { added().isNotEmpty() }
            assertEquals(QUESTION, s.message())

            s.press(AlertDialog.BUTTON_POSITIVE)
            until("the second file should be saved") { added().size == 2 }
            assertEquals(listOf("From the Yiddish model", "From the cloud model"), added())
            assertEquals(1, paths.count { it == "/cloud" })
            assertEquals(1, paths.count { it == "/api/job" })
        }
    }

    @Test fun cancelDropsOnlyTheSecondShare() {
        ActivityScenario.launch<ShareActivity>(share("one.wav")).use { s ->
            s.press(AlertDialog.BUTTON_NEGATIVE)
            assertTrue(cloudArrived.await(15, TimeUnit.SECONDS))
            s.another(share("two.wav"))
            s.press(AlertDialog.BUTTON_NEUTRAL)
            assertNotEquals(Lifecycle.State.DESTROYED, s.state)
            cloudRelease.countDown()
            until("the first file should be saved") { added().isNotEmpty() }
            assertEquals(listOf("From the cloud model"), added())
        }
    }

    @Test fun shareBeforeTheFirstAnswerAsksOnceForBoth() {
        ActivityScenario.launch<ShareActivity>(share("one.wav")).use { s ->
            s.another(share("two.wav"))
            assertEquals("Are these recordings in Yiddish?", s.message())
            cloudRelease.countDown()
            s.press(AlertDialog.BUTTON_NEGATIVE)
            until("both files should be saved") { added().size == 2 }
            assertEquals(listOf("From the cloud model", "From the cloud model"), added())
        }
    }

    @Test fun filesSharedTogetherStayOneTextBesideASeparateShare() {
        ActivityScenario.launch<ShareActivity>(shareTogether("one.wav", "two.wav")).use { s ->
            assertEquals("Are these recordings in Yiddish?", s.message())
            s.press(AlertDialog.BUTTON_NEGATIVE)
            assertTrue(cloudArrived.await(15, TimeUnit.SECONDS))
            s.another(share("three.wav"))
            s.press(AlertDialog.BUTTON_POSITIVE)
            // The later share is done first and doesn't wait for the ones before it.
            until("the separate share should be saved") { added().isNotEmpty() }
            assertEquals(listOf("From the Yiddish model"), added())
            cloudRelease.countDown()
            until("the files shared together should be saved") { added().size == 2 }
            assertEquals("From the cloud model\n\nFrom the cloud model", added()[0])
        }
    }

    @Test fun anUnreadableShareDoesNotStopTheOther() {
        ActivityScenario.launch<ShareActivity>(share("one.wav")).use { s ->
            s.press(AlertDialog.BUTTON_NEGATIVE)
            assertTrue(cloudArrived.await(15, TimeUnit.SECONDS))
            s.another(share("bad.wav", audio = false))
            s.press(AlertDialog.BUTTON_NEGATIVE)
            Thread.sleep(1500)
            assertNotEquals(Lifecycle.State.DESTROYED, s.state)
            cloudRelease.countDown()
            until("the good file should be saved") { added().isNotEmpty() }
            assertEquals(listOf("From the cloud model"), added())
        }
    }

    @Test fun shareAfterAnErrorMessageStartsFresh() {
        ActivityScenario.launch<ShareActivity>(share("bad.wav", audio = false)).use { s ->
            s.press(AlertDialog.BUTTON_NEGATIVE)
            until("the unreadable file should say so") { s.message()?.startsWith("Couldn't read") == true }
            s.another(share("good.wav"))
            assertEquals(QUESTION, s.message())
            cloudRelease.countDown()
            s.press(AlertDialog.BUTTON_NEGATIVE)
            until("the good file should be saved") { added().isNotEmpty() }
            assertEquals(listOf("From the cloud model"), added())
        }
    }

    @Test fun tryAgainSendsTheSameRecordingUnderTheSameName() {
        TranscriberClient.serverUrl = TranscriberClient.openRouterUrl.replace("/cloud", "/server")
        prefs.edit().remove("api_key").putString("access_code", "AAAABBBBCCCC").commit()
        cloudRelease.countDown()
        ActivityScenario.launch<ShareActivity>(share("one.wav")).use { s ->
            s.press(AlertDialog.BUTTON_NEGATIVE)
            until("the lost answer should offer Try again") {
                var offered = false
                s.onActivity { a -> offered = box(a)?.takeIf { it.isShowing }?.getButton(AlertDialog.BUTTON_POSITIVE)?.text?.toString() == "Try again" }
                offered
            }
            s.press(AlertDialog.BUTTON_POSITIVE)
            until("the second try should be saved") { added().isNotEmpty() }
            assertEquals(2, named.size)
            assertEquals(named[0], named[1])
        }
    }

    private companion object { const val QUESTION = "Is this recording in Yiddish?" }
}
