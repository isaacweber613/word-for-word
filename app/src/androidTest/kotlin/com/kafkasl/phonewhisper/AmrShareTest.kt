package com.kafkasl.phonewhisper

import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AmrShareTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext

    @Test fun shareTargets() {
        for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
            for (mime in listOf("audio/amr", "audio/amr-wb", "application/octet-stream",
                "application/amr", "application/x-amr", "audio/mpeg", "audio/flac",
                "audio/ogg", "video/mp4", "video/webm", "video/x-matroska",
                "application/ogg", "application/mp4", "application/x-matroska", "application/x-flac")) {
                val intent = Intent(action).setType(mime).setPackage(app.packageName)
                    .addCategory(Intent.CATEGORY_DEFAULT)
                assertEquals("$action $mime", ShareActivity::class.java.name,
                    intent.resolveActivity(app.packageManager)?.className)
            }
        }
    }

    // One second of speech15s.pcm encoded as AMR-NB and AMR-WB.
    @Test fun decodeAmr() {
        for (name in listOf("narrow.amr", "wide.amr")) {
            val input = File.createTempFile("shared", ".bin", app.cacheDir)
            val pcm = File.createTempFile("decoded", ".pcm", app.cacheDir)
            try {
                instrumentation.context.assets.open(name).use { src ->
                    input.outputStream().use { src.copyTo(it) }
                }
                AudioDecoder.decode(app, Uri.fromFile(input), pcm)
                assertTrue("$name decoded to ${pcm.length()} bytes", pcm.length() in 31000L..34000L)
                assertTrue(pcm.readBytes().any { it != 0.toByte() })
            } finally {
                input.delete()
                pcm.delete()
            }
        }
    }
}
