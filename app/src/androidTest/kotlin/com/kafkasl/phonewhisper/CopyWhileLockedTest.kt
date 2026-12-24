package com.kafkasl.phonewhisper

import android.app.KeyguardManager
import android.app.UiAutomation
import android.content.ClipboardManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Android can think the phone is locked while an app is open (Isaac's Pixel, 2026-12-24). It then saves copies but
 * returns nothing to any app. Showing History over a real lock screen puts Android in that same state.
 */
class CopyWhileLockedTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val app = test.targetContext
    private val ui = test.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val keyguard = app.getSystemService(KeyguardManager::class.java)

    private fun sh(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).use { it.readBytes().decodeToString().trim() }

    private fun <T : Any> until(what: String, get: () -> T?): T {
        val end = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < end) { get()?.let { return it }; SystemClock.sleep(50) }
        throw AssertionError("Waited for: $what")
    }

    private fun node(text: String): AccessibilityNodeInfo? =
        ui.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)?.firstOrNull()

    private fun tap(text: String) {
        var n: AccessibilityNodeInfo? = until("\"$text\" on screen") { node(text) }
        while (n != null && !n.isClickable) n = n.parent
        assertTrue(n!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    @Test fun saysAndroidBlocksPasteAndFinishesTheCopyAfterUnlocking() {
        // Sets a PIN, so never on a real phone.
        assumeTrue(Build.VERSION.SDK_INT >= 28 && Build.HARDWARE == "ranchu")
        val services = sh("settings get secure enabled_accessibility_services")
        val text = "Copied while locked ${System.currentTimeMillis()}"
        val time = HistoryStore.add(app, text, "test")
        sh("locksettings set-pin 1234")
        try {
            // Off first: starting the test stopped the service, and the same value again changes nothing.
            sh("settings put secure enabled_accessibility_services null")
            SystemClock.sleep(500)
            sh("settings put secure enabled_accessibility_services ${app.packageName}/${WhisperAccessibilityService::class.java.name}")
            sh("settings put secure accessibility_enabled 1")
            until("the service") { WhisperAccessibilityService.instance }
            ActivityScenario.launch(HistoryActivity::class.java).use { screen ->
                lateinit var history: HistoryActivity
                screen.onActivity { history = it; it.setShowWhenLocked(true) }
                val clipboard = history.getSystemService(ClipboardManager::class.java)
                sh("input keyevent SLEEP")
                until("the lock") { true.takeIf { keyguard.isDeviceLocked } }
                sh("input keyevent WAKEUP")
                until("History over the lock screen") { true.takeIf { history.hasWindowFocus() } }

                tap(text)
                until("the reason") { node("Android is blocking paste") }
                tap("Lock phone")
                until("the screen to turn off") { true.takeIf { !history.hasWindowFocus() } }
                test.runOnMainSync { history.setShowWhenLocked(false) }
                assertNull(clipboard.primaryClip)

                sh("input keyevent WAKEUP")
                sh("wm dismiss-keyguard")
                until("the PIN screen") {
                    if (keyguard.isDeviceLocked) { sh("input text 1234"); sh("input keyevent ENTER"); SystemClock.sleep(500) }
                    true.takeIf { !keyguard.isDeviceLocked }
                }
                until("the copy") { true.takeIf { history.hasWindowFocus() && clipboard.primaryClip != null } }
                assertEquals(text, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                assertNull(node("Android is blocking paste"))
            }
        } finally {
            sh("locksettings clear --old 1234")
            sh("settings put secure enabled_accessibility_services ${services.ifEmpty { "null" }}")
            HistoryStore.all(app).firstOrNull { it.time == time }?.let { HistoryStore.delete(app, it) }
        }
    }
}
