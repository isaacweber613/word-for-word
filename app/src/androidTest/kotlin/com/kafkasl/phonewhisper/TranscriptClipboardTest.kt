package com.kafkasl.phonewhisper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptClipboardTest {
    @Test fun pasteLongThenShortAndBackgroundCopy() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val long = "Long recording. ".repeat(512) + "!"
        ActivityScenario.launch(HistoryActivity::class.java).use { screen ->
            instrumentation.waitForIdleSync()
            screen.onActivity { activity ->
                assertTrue(activity.hasWindowFocus())
                val box = EditText(activity)
                activity.setContentView(box)
                box.requestFocus()
                fun paste(expected: String) {
                    box.setText("")
                    assertTrue(box.onTextContextMenuItem(android.R.id.paste))
                    assertEquals(expected, box.text.toString())
                }
                // Original path, followed by a short entry. Test the actual Android Paste command.
                for (text in listOf(long, "Short.")) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("Transcription", text))
                    paste(text)
                }
                for (text in listOf(long, "Short.", long.repeat(10))) {
                    assertEquals(TranscriptClipboard.Result.VERIFIED, TranscriptClipboard.copy(activity, text, true))
                    paste(text)
                }
            }
            screen.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            assertEquals(TranscriptClipboard.Result.UNVERIFIED, TranscriptClipboard.copy(app, long, false))
            screen.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            instrumentation.waitForIdleSync()
            screen.onActivity {
                assertEquals(long, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            }
        }
    }
}
