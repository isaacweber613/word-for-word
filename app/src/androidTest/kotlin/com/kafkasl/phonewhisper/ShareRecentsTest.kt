package com.kafkasl.phonewhisper

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareRecentsTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    private fun share(multiple: Boolean) = Intent(app, ShareActivity::class.java).apply {
        val first = Uri.parse("content://example.invalid/first")
        type = "audio/*"
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (multiple) {
            action = Intent.ACTION_SEND_MULTIPLE
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, Uri.parse("content://example.invalid/second")))
        } else {
            action = Intent.ACTION_SEND
            putExtra(Intent.EXTRA_STREAM, first)
        }
    }

    // Stop at the language question for genuine shares. No audio or network access is needed.
    private fun withQuestion(test: () -> Unit) {
        val prefs = app.getSharedPreferences("phonewhisper", Context.MODE_PRIVATE)
        val language = prefs.getString("language", null)
        try {
            prefs.edit().putString("language", "yi").commit()
            test()
        } finally {
            prefs.edit().putString("language", language).commit()
        }
    }

    @Test fun restoredShareClosesEvenWithoutSavedState() = withQuestion {
        for (multiple in listOf(false, true)) {
            val replay = share(multiple).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
            ActivityScenario.launch<ShareActivity>(replay).use {
                assertEquals(Lifecycle.State.DESTROYED, it.state)
            }
        }
    }

    @Test fun finishedShareLeavesRecentsAndSameFileCanBeSharedAgain() = withQuestion {
        val manager = app.getSystemService(ActivityManager::class.java)
        repeat(2) {
            var id = -1
            ActivityScenario.launch<ShareActivity>(share(false)).use { scenario ->
                assertEquals(Lifecycle.State.RESUMED, scenario.state)
                scenario.onActivity { id = it.taskId; it.finish() }
                scenario.moveToState(Lifecycle.State.DESTROYED)
            }
            // Android can finish removing a task between listing it and asking for its info.
            // It removes the task on its own time, after the screen is destroyed.
            val end = SystemClock.uptimeMillis() + 5_000
            while (manager.appTasks.any { it.taskInfo?.persistentId == id }) {
                assertTrue("the finished share should leave Recents", SystemClock.uptimeMillis() < end)
                Thread.sleep(20)
            }
        }
    }
}
