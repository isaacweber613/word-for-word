package com.kafkasl.phonewhisper

import android.app.Application
import android.content.Context
import com.posthog.PostHog
import com.posthog.android.PostHogAndroid
import com.posthog.android.PostHogAndroidConfig

/**
 * Anonymous usage counts sent to PostHog, like T3 Code does: the app opening, recordings
 * starting, transcriptions working or failing, and how the text got in. Never audio, never
 * the words, never the API key. A random ID per install, no account. "Share usage data" in
 * Settings (pref "analytics", on by default) turns it off.
 */
object Analytics {
    private const val PREF = "analytics"
    private var ready = false
    /** Tests start PostHog without Android. */
    internal var setup: (Application, PostHogAndroidConfig) -> Unit = { app, config -> PostHogAndroid.setup(app, config) }

    /** With the switch off PostHog isn't started at all, so it can't send anything. */
    fun init(app: Application) {
        if (BuildConfig.POSTHOG_KEY.isEmpty() || ready || !enabled(app)) return
        val config = PostHogAndroidConfig(apiKey = BuildConfig.POSTHOG_KEY, host = BuildConfig.POSTHOG_HOST).apply {
            sessionReplay = false
            // On by default, it sends every opened link's full address as "Deep Link Opened", and an
            // access link carries the person's access code (Access.LINK), which then works for anyone.
            captureDeepLinks = false
        }
        setup(app, config)
        // PostHog keeps its own copy of the switch, which can still say off from before.
        if (PostHog.isOptOut()) PostHog.optIn()
        // Which of the three builds (browser, selfInstall, play) and whether it's a test build.
        PostHog.register("flavor", BuildConfig.FLAVOR)
        PostHog.register("debug_build", BuildConfig.DEBUG)
        ready = true
    }

    fun enabled(context: Context) = prefs(context).getBoolean(PREF, true)

    fun setEnabled(context: Context, on: Boolean) {
        // Record the switch-off itself, so the counts show how many people turn it off.
        if (!on) track("analytics_turned_off")
        prefs(context).edit().putBoolean(PREF, on).apply()
        followSwitch(context)
    }

    /** Makes PostHog do what the saved switch says, also when an import changed it ([SettingsBackup.restore]). */
    fun followSwitch(context: Context) {
        if (!enabled(context)) { if (ready) PostHog.optOut() }
        else if (ready) PostHog.optIn()
        else init(context.applicationContext as Application)
    }

    fun track(event: String, properties: Map<String, Any> = emptyMap()) {
        if (ready) PostHog.capture(event = event, properties = properties)
    }

    private fun prefs(context: Context) = context.getSharedPreferences("phonewhisper", Context.MODE_PRIVATE)
}

/** Starts analytics once per process, for both the settings screen and the dictation service. */
class WordForWordApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Analytics.init(this)
        // A dictation cut off when the app last stopped goes to History.
        val cutOff = Recording.leftover(this)
        if (cutOff.isNotEmpty()) kotlin.concurrent.thread(name = "recover") { Recording.recover(this, cutOff) }
        // Once per install, Google Play vouches for this phone to the free-minutes server.
        FreeMinutes.registerSoon(this)
        // A new process has no shared files in progress; drop a notice left by one Android closed.
        ShareNotice.cancelProgress(this)
    }
}
