package com.kafkasl.phonewhisper

import com.posthog.PostHog
import com.posthog.PostHogConfig
import com.posthog.internal.PostHogMemoryPreferences
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** "Share usage data" decides what PostHog does, however the setting was changed. */
class AnalyticsTest {
    private val app = FakeContext()
    private val prefs = app.getSharedPreferences("phonewhisper", 0)
    /** What PostHog itself keeps on the phone between starts. */
    private val kept = PostHogMemoryPreferences()
    private val realSetup = Analytics.setup
    private var started = false

    @Before fun startAsTheAppDoes() {
        // The real PostHog library, without its Android part.
        Analytics.setup = { _, c ->
            started = true
            PostHog.setup(PostHogConfig("test", "http://127.0.0.1:9").apply {
                optOut = c.optOut
                cachePreferences = kept
                preloadFeatureFlags = false
            })
        }
        restart()
    }

    @After fun close() {
        stop()
        Analytics.setup = realSetup
    }

    private fun stop() {
        PostHog.close()
        Analytics::class.java.getDeclaredField("ready").apply { isAccessible = true }.setBoolean(Analytics, false)
        started = false
    }

    /** Android closes the app and it starts again. */
    private fun restart() { stop(); Analytics.init(app) }

    private fun sends() = started && !PostHog.isOptOut()

    @Test fun importingTheSwitchOffStopsUsageData() {
        assertTrue(sends())
        SettingsBackup.restore(app, mapOf("analytics" to false))
        assertFalse(sends())
    }

    @Test fun importingTheSwitchOffLastsAfterOffAndOnAgain() {
        Analytics.setEnabled(app, false)
        Analytics.setEnabled(app, true)
        assertTrue(sends())
        SettingsBackup.restore(app, mapOf("analytics" to false))
        assertFalse(sends())
        restart()
        assertFalse(sends())
    }

    @Test fun aPhoneLeftSendingByAnEarlierImportStops() {
        Analytics.setEnabled(app, false)
        Analytics.setEnabled(app, true)
        prefs.edit().putBoolean("analytics", false).apply() // what an import did before
        restart()
        assertFalse(sends())
    }

    @Test fun importingTheSwitchOnStartsUsageData() {
        Analytics.setEnabled(app, false)
        restart()
        assertFalse(sends())
        SettingsBackup.restore(app, mapOf("analytics" to true))
        assertTrue(sends())
        restart()
        assertTrue(sends())
    }
}
