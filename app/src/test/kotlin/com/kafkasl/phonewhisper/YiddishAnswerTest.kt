package com.kafkasl.phonewhisper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class YiddishAnswerTest {
    /** The phone loses its signal while the answer to a Yiddish dictation is arriving. */
    @Test fun anAnswerCutInHalfEndsTheTakeSoItCanBeTriedAgain() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            try {
                server.accept().use { s ->
                    val input = s.getInputStream().buffered()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    repeat(AUDIO) { input.read() }
                    s.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 200\r\n\r\n{\"text\":\"half".toByteArray())
                        flush()
                    }
                }
            } catch (_: java.io.IOException) {}
        }
        val oldBase = YiddishServer.base
        YiddishServer.base = "http://127.0.0.1:${server.localPort}"
        val answers = ArrayBlockingQueue<TranscriberClient.Result>(1)
        try {
            YiddishServer.transcribe(FakeContext(), ByteArray(AUDIO), "1", "install") { answers.put(it) }
            val result = answers.poll(10, TimeUnit.SECONDS)
            assertNotNull("the take must end", result)
            assertNull(result!!.text)
            assertNotNull(result.error)
            assertFalse("the model is not off, so Try again goes to it", YiddishServer.isOff(result))
        } finally {
            YiddishServer.base = oldBase
            server.close()
        }
    }

    private companion object { const val AUDIO = 44 }
}
