package com.kafkasl.phonewhisper

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.abs

class WhisperAccessibilityService : AccessibilityService() {

    companion object {
        var instance: WhisperAccessibilityService? = null
        /** Called on the main thread when the service turns on or off, so the open app can update right away. */
        var onStateChanged: (() -> Unit)? = null
        /** True while the app's "set shortcut" dialog listens for keys, so they reach it. */
        var capturingShortcut = false
        private const val TAG = "PhoneWhisper"
        private const val SAMPLE_RATE = 16000
        private const val BTN_DP = 44
        private const val PAD_DP = 10
        private const val MARGIN_DP = 8
        private const val TAP_THRESHOLD_DP = 10
        private const val RING_DP = 56
        private const val FEEDBACK_OFFSET_DP = 64

        // Isaac (2026-11-16): the idle button more see-through (was 0xDD, 87%; then 0xAA, 67%; now 0x77, 47%).
        private const val COLOR_IDLE = 0x771C1C1E.toInt()
        private const val COLOR_HIDE_TARGET = 0x551C1C1E.toInt()
        private const val COLOR_HIDE_TARGET_ON = 0x991C1C1E.toInt()
        private const val HIDE_TARGET_DP = 72
        private const val HIDE_TARGET_BOTTOM_DP = 80
        /**
         * The X that cancels a recording (Isaac, 2026-12-01): light red, as see-through as the idle
         * mic and the same size, level with the mic on its screen-middle side (Isaac, same day:
         * "the same height as the mic ... to the side"; it was below), with a gap wider than the
         * mic itself so it isn't pressed by mistake.
         */
        private const val COLOR_CANCEL = 0x77F87171.toInt()
        private const val CANCEL_GAP_DP = 64

        /** Setting, off by default: type each piece at a pause while you keep talking (see PauseSplitter). */
        const val PREF_LIVE = "type_while_talking"
        /** The person's own ElevenLabs key: with it, Live transcription streams to Scribe v3 Live (ElevenLabsLive). */
        const val PREF_ELEVENLABS_KEY = "elevenlabs_key"
        /** Setting: show the button when a text box has the cursor, not only with the keyboard open. */
        const val PREF_SHOW_WITH_CURSOR = "show_with_cursor"
        /** Apps where the button shows only with the keyboard open (dropped on the X there). */
        const val PREF_CURSOR_HIDDEN_APPS = "cursor_hidden_apps"
        private const val COLOR_RECORDING = 0xDD4F46E5.toInt()
        private const val COLOR_BUSY = 0xDD6B6B6B.toInt()
        private const val COLOR_RETRY = 0xDDF59E0B.toInt()
        /** Recording a Yiddish take (sent to the Yiddish model on Isaac's PC). */
        private const val COLOR_YIDDISH = 0xDD0EA5E9.toInt()
        private const val COLOR_FEEDBACK_BG = 0xEE1C1C1E.toInt()
        private const val COLOR_RING = 0xFFE8EAED.toInt()
        private const val NO_WORDS = "No words came back. Try speaking a little louder."

        /** WhatsApp's message box doesn't always flag its "Message" placeholder. */
        private val BUILT_IN_PLACEHOLDERS = setOf(
            "com.whatsapp/com.whatsapp:id/entry|Message",
            "com.whatsapp.w4b/com.whatsapp.w4b:id/entry|Message",
        )
    }

    /** RETRY: a recording failed to transcribe and is kept. Tap sends it again, hold discards it. */
    private enum class State { IDLE, RECORDING, TRANSCRIBING, RETRY }

    /** Volatile: the recording thread reads it to know when to stop. */
    @Volatile private var state = State.IDLE
    /** The box this dictation's words go to: the one that had the cursor when it started, or when it was sent again. */
    private val startBox by lazy { StartBox(this) }
    /** Words of this take that were copied since their box was gone (Live transcription can have several pieces). */
    private var copiedWords = ""
    /** The recording that failed to transcribe, kept so a tap can send it again. */
    private var failed: Recording? = null
    /** History writes run here, one at a time and in order, so saving audio never holds up typing. */
    private val historyWriter = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** With the storage full a write throws, which used to close the app and lose the recording it was saving. */
    private fun history(work: () -> Unit) = historyWriter.execute {
        try { work() } catch (e: Exception) { Log.w(TAG, "Couldn't save to history", e) }
    }
    /** The current (or failed) take goes to the Yiddish model; see [YiddishServer]. */
    private var yiddishTake = false
    private var consentDialog: android.app.AlertDialog? = null
    private var overlayView: FrameLayout? = null
    private var button: ImageView? = null
    private var bars: LevelBarsView? = null
    private var spinner: ProgressBar? = null
    private var feedbackView: TextView? = null
    private var hideTargetView: TextView? = null
    private var cancelView: FrameLayout? = null
    private var cancelParams: WindowManager.LayoutParams? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var feedbackLayoutParams: WindowManager.LayoutParams? = null
    @Volatile private var audioRecord: AudioRecord? = null
    private var micReader: Thread? = null
    /** The recording being made, in its own file (Recording). Null with Live transcription, which types as it goes. */
    private var recording: Recording? = null
    /** The same recording, trimmed, compressed and uploaded while it records (cloud takes only, see CloudTranscription.Take). */
    private var dictation: CloudTranscription.Take? = null

    // "Live transcription" (PREF_LIVE): each piece is sent at a pause and typed in order.
    /** Cuts the take at pauses; null when the setting is off and for Yiddish takes. */
    private var splitter: PauseSplitter? = null
    /** With an ElevenLabs key: the take streaming to ElevenLabs Live. Null otherwise. */
    private var eleven: ElevenLabsLive? = null
    /** An ElevenLabs take failed and said so, so its end shows no other message. */
    private var elevenFailed = false
    /**
     * ElevenLabs' words for the stretch being spoken, as typed into the box so far (with the space
     * typed before them). They're replaced as better guesses come, and by the final words. Empty
     * between stretches.
     */
    private var draft = ""
    /** False once the box no longer ends with [draft] (the person moved the cursor or typed): no more guesses this stretch. */
    private var draftOk = true
    /** Changes with every take and on cancel, so a piece still on its way from an earlier take is never typed. */
    private var liveTake = 0
    private var piecesSent = 0
    private var piecesTyped = 0
    /** The last piece typed in this take, so the next one can carry on its sentence. */
    private var lastPiece: String? = null
    /** Answers that came back before an earlier piece's, by piece number. Main thread only. */
    private val pieceAnswers = HashMap<Int, Pair<ByteArray, CloudTranscription.Outcome>>()
    /** The take was stopped and its last piece sent; the button waits for the remaining answers. */
    private var liveStopped = false
    private val handler = Handler(Looper.getMainLooper())
    private val hideFeedback = Runnable {
        feedbackOutlivesTextBox = false
        feedbackView?.animate()?.alpha(0f)?.setDuration(180)?.withEndAction {
            feedbackView?.visibility = View.GONE
        }?.start()
    }
    /**
     * Isaac (2026-11-19): a message goes away when the keyboard (or the text box) goes away,
     * except one that's about the button being hidden, like "Hidden in this app".
     */
    private var feedbackOutlivesTextBox = false
    private var hadTextBox = false

    /** Set when the keyboard shortcut is on; the mic button then shows only while you talk. */
    private var shortcut: ShortcutMatcher? = null
    private val shortcutHeld = Runnable {
        if (shortcut?.holdElapsed(android.os.SystemClock.uptimeMillis()) == true) onTap("shortcut")
    }
    /** The second shortcut, for Yiddish takes; only set while Yiddish is the picked language. */
    private var shortcutYiddish: ShortcutMatcher? = null
    private val shortcutYiddishHeld = Runnable {
        if (shortcutYiddish?.holdElapsed(android.os.SystemClock.uptimeMillis()) == true) onTap("shortcut-yiddish", yiddish = true)
    }
    /** Keeps the button up while a "couldn't type here" message shows. */
    private var showingPasteFailure = false
    private val endPasteFailure = Runnable { showingPasteFailure = false; scheduleVisibilityUpdate() }

    // Local transcription engine (loaded lazily)
    private var localTranscriber: LocalTranscriber? = null

    private val dp get() = resources.displayMetrics.density
    private val screenW get() = resources.displayMetrics.widthPixels
    private val screenH get() = resources.displayMetrics.heightPixels

    override fun onServiceConnected() {
        instance = this
        // Texts for the website that waited for the internet go once it is back (WebAccount).
        WebAccount.watchNetwork(this)
        WebAccount.flush(this)
        handler.post { onStateChanged?.invoke() }
        showOverlay()
        applyShortcutSettings()
        // Debug builds only: lets tests type text as if it were dictated, since emulators have no voice.
        //   adb shell am broadcast -a com.isaacweber.wordforword.DEBUG_DICTATE --es text "hello"
        // or press the mic button, wherever it is:
        //   adb shell am broadcast -a com.isaacweber.wordforword.DEBUG_DICTATE --ez tap true
        if (BuildConfig.DEBUG) {
            androidx.core.content.ContextCompat.registerReceiver(this, object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context, i: android.content.Intent) {
                    if (i.getBooleanExtra("tap", false)) { onTap("debug"); return }
                    takeStartBox()
                    handleTranscriptionResult(i.getStringExtra("text"), "debug")
                }
            }, android.content.IntentFilter("com.isaacweber.wordforword.DEBUG_DICTATE"),
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        }
        // Try to load local model in background
        thread { initLocalModel() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // When you tap into an empty box, learn its placeholder so it never gets typed later.
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            event.source?.let { src ->
                try { if (src.isEditable) isPlaceholder(src) } catch (_: Exception) {}
            }
        }
        if (state == State.RECORDING || state == State.TRANSCRIBING) startBox.look()
        // Windows (including the keyboard) opened, closed, or focus moved. Re-check
        // after a short pause so a burst of events causes one update.
        scheduleVisibilityUpdate()
    }
    override fun onInterrupt() {}

    @androidx.annotation.RequiresApi(33)
    override fun onCreateInputMethod() = startBox.inputMethod()

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (state == State.RECORDING || state == State.TRANSCRIBING) startBox.screensRemade()
    }

    private fun takeStartBox() {
        copiedWords = ""
        startBox.begin()
    }

    // --- Keyboard shortcut ---

    /** Reads the shortcut settings; called on start and whenever the app changes them. */
    fun applyShortcutSettings() {
        val p = prefs()
        val on = Shortcut.enabled(p)
        shortcut = if (on) ShortcutMatcher(Shortcut.keys(p), Shortcut.holdMs(p), Shortcut.blocksKey(p)) else null
        shortcutYiddish = if (on && YiddishServer.enabled(p) && Shortcut.yiddishKeys(p).isNotEmpty())
            ShortcutMatcher(Shortcut.yiddishKeys(p), Shortcut.holdMs(p)) else null
        handler.removeCallbacks(shortcutHeld)
        handler.removeCallbacks(shortcutYiddishHeld)
        // Ask Android for key presses only while the shortcut is on.
        serviceInfo = serviceInfo?.apply {
            val f = android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            flags = if (on) flags or f else flags and f.inv()
        }
        scheduleVisibilityUpdate()
    }

    /** Returns true only to hide a blocked one-key shortcut from apps; other keys reach the app as usual. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        val m = shortcut ?: return false
        if (capturingShortcut) return false
        val y = shortcutYiddish
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                when (m.onDown(event.keyCode, event.repeatCount, event.eventTime)) {
                    ShortcutMatcher.Result.FIRE -> onTap("shortcut")
                    ShortcutMatcher.Result.WAIT -> {
                        handler.removeCallbacks(shortcutHeld)
                        handler.postDelayed(shortcutHeld, Shortcut.holdMs(prefs()))
                    }
                    ShortcutMatcher.Result.NONE -> Unit
                }
                when (y?.onDown(event.keyCode, event.repeatCount, event.eventTime)) {
                    ShortcutMatcher.Result.FIRE -> onTap("shortcut-yiddish", yiddish = true)
                    ShortcutMatcher.Result.WAIT -> {
                        handler.removeCallbacks(shortcutYiddishHeld)
                        handler.postDelayed(shortcutYiddishHeld, Shortcut.holdMs(prefs()))
                    }
                    else -> Unit
                }
            }
            KeyEvent.ACTION_UP -> { m.onUp(event.keyCode, event.eventTime); y?.onUp(event.keyCode, event.eventTime) }
        }
        return m.blocks(event.keyCode)
    }

    // --- Show the button only while the keyboard is open or a text box has the cursor ---

    private val updateVisibility = Runnable { applyVisibility() }

    private fun scheduleVisibilityUpdate() {
        handler.removeCallbacks(updateVisibility)
        handler.postDelayed(updateVisibility, 120)
    }

    /** True when the on-screen keyboard is showing, which means a text box has focus. */
    private fun keyboardVisible(): Boolean = try {
        windows?.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
    } catch (e: Exception) {
        false
    }

    /**
     * True when a text box has the cursor even though the keyboard is closed (you closed it with Back).
     * Isaac (2026-11-16): off in Settings, or in an app where the button was dropped on the X,
     * the button shows only with the keyboard open, as before 0.8.7.
     */
    private fun textBoxFocused(): Boolean = try {
        val p = prefs()
        val root = rootInActiveWindow
        val hiddenHere = root?.packageName?.toString() in p.getStringSet(PREF_CURSOR_HIDDEN_APPS, emptySet())!!
        val editable = p.getBoolean(PREF_SHOW_WITH_CURSOR, true) && !hiddenHere &&
            root?.hasFocusedEditor() == true
        root?.recycle()
        editable
    } catch (e: Exception) {
        false
    }

    private fun AccessibilityNodeInfo.hasFocusedEditor(): Boolean {
        val input = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return try { input.isEditable } finally { input.recycle() }
    }

    /** The app under the button, so dropping it on the X hides it there. */
    private fun activeAppPackage(requireEditor: Boolean = false): String? = try {
        rootInActiveWindow?.let { root ->
            try {
                val pkg = root.packageName?.toString()
                // During a Recents swipe the launcher can become active before the old
                // keyboard disappears. Only switch spots for another actual editor.
                pkg.takeIf { !requireEditor || it == positionedFor || root.hasFocusedEditor() }
            } finally {
                root.recycle()
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun appLabel(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        "this app"
    }

    /** Stops showing the button for the cursor alone in [pkg]; Settings brings it back. */
    private fun hideInApp(pkg: String) {
        val p = prefs()
        val apps = p.getStringSet(PREF_CURSOR_HIDDEN_APPS, emptySet())!! + pkg
        p.edit().putStringSet(PREF_CURSOR_HIDDEN_APPS, apps).apply()
        Log.i(TAG, "Button hidden with the keyboard closed in $pkg")
        showFeedback("Hidden in ${appLabel(pkg)} until the keyboard opens. Settings brings it back.", 3500, outlivesTextBox = true)
        handler.post { onStateChanged?.invoke() }
        scheduleVisibilityUpdate()
    }

    private fun applyVisibility() {
        val overlay = overlayView ?: return
        val params = layoutParams ?: return
        // Never hide mid-recording or mid-transcription, even if the keyboard closes.
        // With the keyboard shortcut on, the button shows only while you talk, not with the keyboard.
        val busy = state == State.RECORDING || state == State.TRANSCRIBING
        val textBox = keyboardVisible() || textBoxFocused()
        if (hadTextBox && !textBox && !busy && !feedbackOutlivesTextBox) {
            handler.removeCallbacks(hideFeedback)
            hideFeedback.run()
        }
        hadTextBox = textBox
        val show = if (shortcut != null) busy || state == State.RETRY || showingPasteFailure
                   else busy || textBox
        val wasShown = overlay.visibility == View.VISIBLE
        // Move to this app's own spot as it shows, or when you switch apps while it's idle.
        if (show && (!wasShown || !busy)) {
            activeAppPackage(requireEditor = wasShown)
                ?.takeIf { it != positionedFor }?.let { placeFor(it, params) }
        }
        if (show == wasShown) return
        overlay.visibility = if (show) View.VISIBLE else View.GONE
        // A hidden window still catches taps unless it's marked not touchable.
        params.flags = if (show) params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                       else params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(overlay, params)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't update overlay visibility", e)
        }
    }

    // --- Each app remembers where you put the button (Isaac, 2026-11-22) ---

    /** The app whose spot the button is in now. */
    private var positionedFor: String? = null

    private fun positions() = getSharedPreferences("button_positions", MODE_PRIVATE)

    /** Puts the button where you last left it in [pkg], or on the right halfway down if you never moved it there. */
    private fun placeFor(pkg: String, params: WindowManager.LayoutParams) {
        val ringSize = (RING_DP * dp).toInt()
        val margin = (MARGIN_DP * dp).toInt()
        // Saved as "L" or "R" and the button's center as a share of the screen height, so it fits after rotating.
        val saved = positions().getString(pkg, null)?.split(',')
        val centerY = saved?.getOrNull(1)?.toFloatOrNull()
        params.x = if (saved?.getOrNull(0) == "L") margin else screenW - ringSize - margin
        params.y = if (centerY == null) screenH / 2 - ringSize / 2
                   else (centerY * screenH - ringSize / 2).toInt().coerceIn(0, maxOf(0, screenH - ringSize))
        positionedFor = pkg
        moveButton(params)
    }

    private fun savePosition(pkg: String, params: WindowManager.LayoutParams) {
        val ringSize = (RING_DP * dp).toInt()
        val side = if (params.x + ringSize / 2 > screenW / 2) "R" else "L"
        positions().edit().putString(pkg, "$side,${(params.y + ringSize / 2f) / screenH}").apply()
        positionedFor = pkg
    }

    private fun moveButton(params: WindowManager.LayoutParams) {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        try {
            overlayView?.let { wm.updateViewLayout(it, params) }
            placeCancel()
            val fp = feedbackLayoutParams
            val fv = feedbackView
            if (fp != null && fv != null) {
                positionFeedback(fp, params)
                wm.updateViewLayout(fv, fp)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't move the button", e)
        }
    }

    override fun onDestroy() {
        // Turning the service off mid-recording used to leave the microphone recording in the
        // background, since the recording thread runs until the state leaves RECORDING.
        state = State.IDLE
        failed?.tries?.waiting = false
        liveTake++
        eleven?.cancel()
        eleven = null
        handler.removeCallbacksAndMessages(null)
        // Turned off mid-recording: what was said so far goes to History.
        val cut = recording
        recording = null
        stopMic {
            cut?.close()
            if (cut != null) { if (cut.size >= Recording.MIN_BYTES) keepInHistory(cut, Recording.INTERRUPTED, "") else cut.delete() }
        }
        dictation?.cancel()
        consentDialog?.dismiss()
        instance = null
        handler.post { onStateChanged?.invoke() }
        removeOverlay()
        super.onDestroy()
    }

    private fun initLocalModel() {
        val modelName = prefs().getString("model_name", "") ?: ""
        if (modelName.isBlank()) {
            // Auto-detect first available model
            val models = LocalTranscriber.availableModels(this)
            if (models.isNotEmpty()) {
                Log.i(TAG, "Auto-detected model: ${models.first()}")
                localTranscriber = LocalTranscriber.create(this, models.first())
            }
        } else {
            localTranscriber = LocalTranscriber.create(this, modelName)
        }
        if (localTranscriber != null) {
            Log.i(TAG, "Local transcription ready")
        } else {
            Log.i(TAG, "No local model found, will use API")
        }
    }

    /** Reload local model (called from MainActivity when settings change) */
    fun reloadModel() { thread { initLocalModel() } }

    // --- Overlay ---

    private fun showOverlay() {
        // A service's default theme counts as light, so Android's dark theme ("Expanded" on Pixel)
        // flipped the see-through button to light grey with a black mic (Isaac, 2026-11-16).
        // A dark theme and no force dark keep the colors as set.
        val ui = android.view.ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault)
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val buttonSize = (BTN_DP * dp).toInt()
        val ringSize = (RING_DP * dp).toInt()
        val pad = (PAD_DP * dp).toInt()
        val margin = (MARGIN_DP * dp).toInt()

        val ring = ProgressBar(ui).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(COLOR_RING)
            visibility = View.GONE
        }

        val img = ImageView(ui).apply {
            setImageResource(R.drawable.ic_mic)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(pad, pad, pad, pad)
            background = circle(COLOR_IDLE)
        }

        val levelBars = LevelBarsView(ui).apply { visibility = View.GONE }
        val barsSize = (buttonSize * 0.6f).toInt()

        val overlay = FrameLayout(ui).apply {
            addView(ring, FrameLayout.LayoutParams(ringSize, ringSize, Gravity.CENTER))
            addView(img, FrameLayout.LayoutParams(buttonSize, buttonSize, Gravity.CENTER))
            addView(levelBars, FrameLayout.LayoutParams(barsSize, barsSize, Gravity.CENTER))
        }

        val params = WindowManager.LayoutParams(
            ringSize, ringSize,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - ringSize - margin
            y = screenH / 2 - ringSize / 2
        }

        // The X at the bottom center that appears while you drag; dropping the button on it hides it
        // in that app until the keyboard opens (Isaac, 2026-11-16).
        val targetSize = (HIDE_TARGET_DP * dp).toInt()
        val hideTarget = TextView(ui).apply {
            text = "✕"
            textSize = 28f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = circle(COLOR_HIDE_TARGET)
            visibility = View.GONE
        }
        val targetParams = WindowManager.LayoutParams(
            targetSize, targetSize,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (HIDE_TARGET_BOTTOM_DP * dp).toInt()
        }
        var dragging = false
        var overTarget = false
        /** True when the finger is on the X (within one X width of its center). */
        fun onTarget(rawX: Float, rawY: Float): Boolean {
            if (hideTarget.visibility != View.VISIBLE) return false
            val loc = IntArray(2)
            hideTarget.getLocationOnScreen(loc)
            val cx = loc[0] + targetSize / 2f
            val cy = loc[1] + targetSize / 2f
            return kotlin.math.hypot(rawX - cx, rawY - cy) < targetSize
        }
        fun endDrag() {
            dragging = false
            overTarget = false
            hideTarget.visibility = View.GONE
        }

        var startX = 0; var startY = 0
        var touchX = 0f; var touchY = 0f
        var discarded = false
        // Holding the button while a failed recording waits discards it.
        val holdToDiscard = Runnable {
            if (state == State.RETRY) { discarded = true; discardFailed() }
        }
        // With Yiddish picked as the language, holding the idle button records a Yiddish take.
        var heldForYiddish = false
        val holdForYiddish = Runnable {
            if (state == State.IDLE && YiddishServer.enabled(prefs())) { heldForYiddish = true; onTap("button-hold", yiddish = true) }
        }

        overlay.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y
                    touchX = ev.rawX; touchY = ev.rawY
                    discarded = false
                    heldForYiddish = false
                    if (state == State.RETRY) {
                        handler.postDelayed(holdToDiscard, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                    } else if (state == State.IDLE && YiddishServer.enabled(prefs())) {
                        handler.postDelayed(holdForYiddish, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(ev.rawX - touchX) + abs(ev.rawY - touchY) >= TAP_THRESHOLD_DP * dp) {
                        handler.removeCallbacks(holdToDiscard)
                        handler.removeCallbacks(holdForYiddish)
                        // The X shows only while idle with the cursor setting on; mid-recording the button stays.
                        if (!dragging && state == State.IDLE && prefs().getBoolean(PREF_SHOW_WITH_CURSOR, true)) {
                            dragging = true
                            hideTarget.visibility = View.VISIBLE
                        }
                    }
                    val nowOver = onTarget(ev.rawX, ev.rawY)
                    if (nowOver != overTarget) {
                        overTarget = nowOver
                        hideTarget.background = circle(if (nowOver) COLOR_HIDE_TARGET_ON else COLOR_HIDE_TARGET)
                        hideTarget.animate().scaleX(if (nowOver) 1.2f else 1f).scaleY(if (nowOver) 1.2f else 1f)
                            .setDuration(100).start()
                        if (nowOver) buzz()
                    }
                    params.x = startX + (ev.rawX - touchX).toInt()
                    params.y = startY + (ev.rawY - touchY).toInt()
                    wm.updateViewLayout(v, params)
                    placeCancel()
                    feedbackLayoutParams?.let {
                        positionFeedback(it, params)
                        wm.updateViewLayout(feedbackView, it)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(holdToDiscard)
                    handler.removeCallbacks(holdForYiddish)
                    val moved = abs(ev.rawX - touchX) + abs(ev.rawY - touchY)
                    val dropped = dragging && state == State.IDLE && onTarget(ev.rawX, ev.rawY)
                    endDrag()
                    if (discarded || heldForYiddish) {
                        // The hold already discarded the recording or started a Yiddish take; this isn't a tap.
                    } else if (moved < TAP_THRESHOLD_DP * dp) {
                        onTap("button")
                    } else if (dropped) {
                        // Back where it was, so it's in its usual spot when the keyboard brings it back.
                        params.x = startX; params.y = startY
                        wm.updateViewLayout(v, params)
                        feedbackLayoutParams?.let {
                            positionFeedback(it, params)
                            wm.updateViewLayout(feedbackView, it)
                        }
                        activeAppPackage()?.let { hideInApp(it) }
                    } else {
                        params.x = if (params.x + ringSize / 2 > screenW / 2)
                            screenW - ringSize - margin else margin
                        wm.updateViewLayout(v, params)
                        feedbackLayoutParams?.let {
                            positionFeedback(it, params)
                            wm.updateViewLayout(feedbackView, it)
                        }
                        activeAppPackage()?.let { savePosition(it, params) }
                    }
                    // The mic may have snapped to the edge or gone back; the cancel X follows it.
                    placeCancel()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(holdToDiscard)
                    handler.removeCallbacks(holdForYiddish)
                    endDrag()
                    true
                }
                else -> false
            }
        }

        val cancelIcon = TextView(ui).apply {
            text = "✕"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = circle(COLOR_CANCEL)
        }
        val cancel = FrameLayout(ui).apply {
            addView(cancelIcon, FrameLayout.LayoutParams(buttonSize, buttonSize, Gravity.CENTER))
            contentDescription = "Cancel recording"
            visibility = View.GONE
            setOnClickListener { cancelRecording() }
        }
        val cancelLayout = WindowManager.LayoutParams(
            ringSize, ringSize,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        val feedback = TextView(ui).apply {
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            background = pill(COLOR_FEEDBACK_BG)
            maxWidth = screenW - (32 * dp).toInt()
            alpha = 0f
            visibility = View.GONE
        }

        val feedbackParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        positionFeedback(feedbackParams, params)

        if (android.os.Build.VERSION.SDK_INT >= 29) {
            for (view in listOf(hideTarget, overlay, feedback, cancel)) view.isForceDarkAllowed = false
        }
        // Added first so the button is drawn above the X while you drag it there.
        wm.addView(hideTarget, targetParams)
        wm.addView(cancel, cancelLayout)
        wm.addView(overlay, params)
        wm.addView(feedback, feedbackParams)
        hideTargetView = hideTarget
        cancelView = cancel
        cancelParams = cancelLayout
        overlayView = overlay
        button = img
        bars = levelBars
        spinner = ring
        feedbackView = feedback
        layoutParams = params
        feedbackLayoutParams = feedbackParams

        // Start hidden; applyVisibility shows it once the keyboard is up.
        overlay.visibility = View.GONE
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        wm.updateViewLayout(overlay, params)
        scheduleVisibilityUpdate()
    }

    private fun removeOverlay() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        overlayView?.let {
            wm.removeView(it)
            overlayView = null
        }
        feedbackView?.let {
            wm.removeView(it)
            feedbackView = null
        }
        hideTargetView?.let {
            wm.removeView(it)
            hideTargetView = null
        }
        cancelView?.let {
            wm.removeView(it)
            cancelView = null
        }
        cancelParams = null
        button = null
        bars = null
        spinner = null
        layoutParams = null
        feedbackLayoutParams = null
    }

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL; setColor(color)
    }

    private fun pill(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 16 * dp
        setColor(color)
    }

    private fun setAppearance(color: Int) {
        handler.post {
            button?.background = circle(color)
            button?.setImageResource(if (state == State.RETRY) R.drawable.ic_retry else R.drawable.ic_mic)
            applyKeepScreenOn()
            // Not with "Live transcription": pieces already typed can't be taken back (Isaac, 2026-12-01).
            showCancel(state == State.RECORDING && splitter == null && eleven == null)
        }
        // Every state change goes through here; once back to idle, hide again if the keyboard closed.
        scheduleVisibilityUpdate()
    }

    /** The screen doesn't time out while you dictate or while your words are on their way. */
    private fun applyKeepScreenOn() {
        val overlay = overlayView ?: return
        val params = layoutParams ?: return
        val on = state == State.RECORDING || state == State.TRANSCRIBING
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val flags = if (on) params.flags or flag else params.flags and flag.inv()
        if (flags == params.flags) return
        params.flags = flags
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(overlay, params)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't update keep-screen-on", e)
        }
    }

    /** Shows the cancel X only while recording. Main thread. */
    private fun showCancel(show: Boolean) {
        val view = cancelView ?: return
        val p = cancelParams ?: return
        view.visibility = if (show) View.VISIBLE else View.GONE
        p.flags = if (show) p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                  else p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        placeCancel()
    }

    /** Puts the cancel X under the mic, or over it when there's no room below. Main thread. */
    private fun placeCancel() {
        val view = cancelView ?: return
        val p = cancelParams ?: return
        val mic = layoutParams ?: return
        val ringSize = (RING_DP * dp).toInt()
        val step = ringSize + (CANCEL_GAP_DP * dp).toInt()
        p.y = mic.y
        // Toward the middle of the screen: left of a mic on the right half, right of one on the left.
        p.x = if (mic.x + ringSize / 2 > screenW / 2) maxOf(0, mic.x - step)
              else minOf(screenW - ringSize, mic.x + step)
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(view, p)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't move the cancel button", e)
        }
    }

    private fun setBusy(visible: Boolean) {
        handler.post {
            spinner?.visibility = if (visible) View.VISIBLE else View.GONE
        }
    }

    private fun positionFeedback(
        feedbackParams: WindowManager.LayoutParams,
        bubbleParams: WindowManager.LayoutParams
    ) {
        // Centered across the screen, just above the button, so longer messages never run off the edge.
        val margin = (MARGIN_DP * dp).toInt()
        feedbackParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        feedbackParams.x = 0
        feedbackParams.y = maxOf(margin, bubbleParams.y - (FEEDBACK_OFFSET_DP * dp).toInt())
    }

    private fun showFeedback(text: String, durationMs: Long = 2000, outlivesTextBox: Boolean = false) {
        handler.post {
            val view = feedbackView ?: return@post
            val bubbleParams = layoutParams ?: return@post
            val feedbackParams = feedbackLayoutParams ?: return@post
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            feedbackOutlivesTextBox = outlivesTextBox

            view.text = text
            positionFeedback(feedbackParams, bubbleParams)
            wm.updateViewLayout(view, feedbackParams)

            handler.removeCallbacks(hideFeedback)
            view.animate().cancel()
            view.visibility = View.VISIBLE
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(120).start()
            handler.postDelayed(hideFeedback, durationMs)
        }
    }

    /** Swaps the mic icon for bars that move with your voice. */
    // 25 ms: Isaac (2026-11-06) found the first 60 ms too long and asked for less than half.
    private val BUZZ_MS = 25L

    /** A short buzz when recording starts or stops, from the button or the shortcut (setting "vibrate", on by default). */
    private fun buzz() {
        if (!prefs().getBoolean("vibrate", true)) return
        try {
            val vibrator = getSystemService(VIBRATOR_SERVICE) as? android.os.Vibrator ?: return
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(android.os.VibrationEffect.createOneShot(BUZZ_MS, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION") vibrator.vibrate(BUZZ_MS)
            }
        } catch (_: Exception) {
        }
    }

    private fun startPulse() {
        handler.post {
            button?.setImageDrawable(null)
            bars?.start()
        }
    }

    private fun stopPulse() {
        handler.post {
            bars?.stop()
            button?.setImageResource(R.drawable.ic_mic)
        }
    }

    /** Loudness of a chunk of 16-bit audio, scaled so normal speech fills most of the bars. */
    private fun levelOf(buf: ByteArray, n: Int): Float {
        var sum = 0.0
        val samples = n / 2
        if (samples == 0) return 0f
        for (i in 0 until samples) {
            val s = ((buf[i * 2 + 1].toInt() shl 8) or (buf[i * 2].toInt() and 0xFF)).toShort().toInt()
            sum += s.toDouble() * s
        }
        val rms = kotlin.math.sqrt(sum / samples)
        // Map roughly -50 dB (room noise) .. -10 dB (loud speech) onto 0..1.
        val db = 20 * kotlin.math.log10(rms / 32768.0 + 1e-9)
        return ((db + 50) / 40).toFloat().coerceIn(0f, 1f)
    }

    // --- State machine ---

    /** [via] is "button" or "shortcut", for the anonymous usage counts. [yiddish] starts a Yiddish take. */
    private fun onTap(via: String, yiddish: Boolean = false) {
        when (state) {
            State.IDLE -> startRecording(via, yiddish)
            State.RECORDING -> stopAndTranscribe()
            State.TRANSCRIBING -> toast("Still transcribing. One moment.")
            State.RETRY -> retry()
        }
    }

    /** Keeps the recording, also in History with its audio, and turns the button into a retry button. */
    private fun failWithRetry(rec: Recording, msg: String, model: String = "") {
        handler.post {
            keepInHistory(rec, msg, model)
            failed = rec
            rec.tries.waiting = true
            state = State.RETRY
            setBusy(false)
            setAppearance(COLOR_RETRY)
            // Out of minutes or hours: a sheet to buy more opens instead (Isaac, 2026-11-25), and the next press sends this recording again.
            val say = { showFeedback(if (shortcut != null) "$msg\nPress the shortcut to try again." else "$msg\nTap to try again. Hold to discard.", 4000) }
            if (!SubscribeSheet.offer(this, msg) { if (state == State.RETRY) say() }) say()
        }
    }

    private fun retry() {
        val rec = failed ?: run { reset("Nothing to retry."); return }
        failed = null
        // The person chose where to send it again, so it goes where the cursor is now.
        takeStartBox()
        state = State.TRANSCRIBING
        setAppearance(COLOR_BUSY)
        setBusy(true)
        showFeedback("Trying again...", 1200)
        if (yiddishTake) transcribeYiddish(rec) else transcribeApi(rec)
    }

    /**
     * A recording that couldn't be typed goes to History with its audio, so it can be played,
     * saved or shared even if no try ever types it (Isaac, 2026-11-24). Runs on the main thread.
     */
    private fun keepInHistory(rec: Recording, msg: String, model: String) = history {
        if (rec.inHistory) HistoryStore.update(this, rec.time) { it.copy(error = msg) }
        else {
            // Without its sound in History, the recording's own file stays, for the next start (Recording.recover).
            if (HistoryStore.addWithAudio(this, rec, "", model, msg)) rec.saved()
            rec.inHistory = true
        }
    }

    private fun discardFailed() {
        if (state != State.RETRY) return
        failed?.let { rec -> history { rec.delete() } }
        failed = null
        reset(null)
        // Isaac (2026-12-03): the 2.5 s "Recording discarded" was annoying; show it for half a second.
        showFeedback("Recording discarded", 500)
    }

    /** Play build only (see [YiddishServer.needsConsent]): shown before the microphone opens for the first Yiddish take. */
    private fun askYiddishConsent(via: String) {
        if (consentDialog?.isShowing == true) return
        val dialog = android.app.AlertDialog.Builder(
            android.view.ContextThemeWrapper(this, android.R.style.Theme_Material_Light_Dialog_Alert))
            .setTitle("Yiddish training")
            .setMessage(YiddishServer.DISCLOSURE)
            .setPositiveButton("Agree") { _, _ ->
                prefs().edit().putBoolean(YiddishServer.CONSENT, true).apply()
                if (state == State.IDLE) startRecording(via, yiddish = true)
            }
            .setNegativeButton("No thanks", null)
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        dialog.setOnDismissListener { consentDialog = null }
        consentDialog = dialog
        dialog.show()
    }

    /** While a Yiddish take records: start (or keep up) the cloud copy in case the PC is not free ([YiddishServer.warm]). */
    private val warmYiddish = object : Runnable {
        override fun run() {
            if (state != State.RECORDING || !yiddishTake) return
            YiddishServer.warm(this@WhisperAccessibilityService)
            handler.postDelayed(this, YiddishServer.WARM_EVERY_MS)
        }
    }

    private fun startRecording(via: String, yiddish: Boolean = false, rechecked: Boolean = false) {
        if (yiddish && YiddishServer.needsConsent(prefs())) { askYiddishConsent(via); return }
        // Uses the same minutes and hours as other recordings, whatever key is typed (AGENTS.local.md).
        // The phone's last answer said nothing was left: ask the server again first, since a renewal, a
        // purchase on another phone or hours given since then reach the phone only that way.
        if (yiddish && FreeMinutes.out(this) && !rechecked) {
            Billing.sync(this) { left ->
                handler.post {
                    if (state != State.IDLE) return@post
                    if (left) startRecording(via, yiddish = true, rechecked = true)
                    else FreeMinutes.outMessage(this).let { msg -> if (!SubscribeSheet.offer(this, msg) { toast(msg) }) toast(msg) }
                }
            }
            return
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            toast("Microphone permission is off. Open Word for Word to turn it on."); return
        }

        val bufSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        audioRecord = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize
            )
        } catch (_: SecurityException) { toast("Microphone permission is off. Open Word for Word to turn it on."); return }

        // Fails when another app (a call, a voice recorder) is holding the microphone.
        val started = try {
            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) false
            else { audioRecord!!.startRecording(); true }
        } catch (e: Exception) { false }
        if (!started) {
            audioRecord?.release(); audioRecord = null
            toast("Couldn't start the microphone. Another app may be using it.")
            return
        }
        val rec = audioRecord!!
        // "Live transcription": pieces are cut at pauses and compressed as they're sent. Without the
        // speech detector's download, the take records the usual way.
        val live = !yiddish && prefs().getBoolean(PREF_LIVE, false)
        // With the person's own ElevenLabs key, the take streams to Scribe v3 Live with ElevenLabs'
        // defaults (Isaac, 2026-12-01); otherwise pieces go through OpenRouter at each pause.
        val elevenKey = prefs().getString(PREF_ELEVENLABS_KEY, "")?.trim().orEmpty()
        val take = ++liveTake
        val el = if (live && elevenKey.isNotEmpty()) {
            ElevenLabsLive(elevenKey, ElevenLabsLive.languageCode(prefs().getString("language", "auto") ?: "auto"),
                prefs().getBoolean("verbatim", false), elevenListener(take)).also { it.start() }
        } else null
        val vad = if (live && el == null) SileroVad.weights(this)?.let { SileroVad(it) } else null
        val split = vad?.let { v -> PauseSplitter { v.probability(it) } }
        splitter = split
        elevenFailed = false
        eleven = el
        draft = ""; draftOk = true
        piecesSent = 0; piecesTyped = 0; pieceAnswers.clear(); liveStopped = false; lastPiece = null
        // Cloud takes open the upload connection now, then trim, compress and upload while
        // recording, so the text comes back sooner after the stop. Yiddish takes go to the PC as WAV.
        val warm = if (!yiddish && el == null) CloudTranscription.warm(this) else null
        val out = if (split != null || el != null) null else Recording.start(this)
        recording = out
        val cloud = if (yiddish || out == null) null else CloudTranscription.begin(this, warm, out.id)
        dictation = cloud
        Analytics.track("recording_started", mapOf("via" to via, "live" to (split != null || el != null),
            "engine" to if (el != null) "elevenlabs" else "openrouter"))
        yiddishTake = yiddish
        state = State.RECORDING
        setBusy(false)
        setAppearance(if (yiddish) COLOR_YIDDISH else COLOR_RECORDING)
        if (yiddish) { showFeedback("Yiddish", 1500); warmYiddish.run(); FreeMinutes.registerSoon(this) }
        startPulse()
        buzz()

        // Only this recording's microphone and buffers, so a quick stop and start never mixes two recordings.
        micReader = thread {
            // Bound the last blocking read to one 20 ms Opus frame. Keep the full hardware buffer.
            val buf = ByteArray(if (cloud == null) bufSize else minOf(bufSize, SAMPLE_RATE * 2 / 50))
            // Debug builds only: a 16 kHz PCM file at files/fake-mic.pcm stands in for what the
            // microphone hears, at the microphone's pace, so emulator tests can dictate real speech.
            val fakeMic = if (BuildConfig.DEBUG) File(filesDir, "fake-mic.pcm").takeIf { it.exists() }?.inputStream() else null
            while (state == State.RECORDING && audioRecord === rec) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0 && fakeMic != null) {
                    val got = fakeMic.read(buf, 0, n).coerceAtLeast(0)
                    java.util.Arrays.fill(buf, got, n, 0.toByte())
                }
                if (n > 0) {
                    if (el != null) {
                        el.audio(buf, n)
                    } else if (split != null) {
                        for (piece in split.feed(buf, n)) handler.post { sendPiece(take, piece) }
                    } else {
                        out?.write(buf, n)
                    }
                    cloud?.write(buf, n)
                    bars?.setLevel(levelOf(buf, n))
                } else if (n < 0) {
                    // The microphone went away (a headset or Bluetooth mic disconnected, the audio system
                    // restarted). Reading again fails the same way, which used to spin forever with the
                    // button still recording; stop and send what was said so far.
                    Log.w(TAG, "Microphone read failed ($n); stopping the recording")
                    handler.post { if (state == State.RECORDING && audioRecord === rec) stopAndTranscribe() }
                    break
                }
            }
        }
        // After the microphone started, so it never holds up the first words.
        takeStartBox()
    }

    private fun stopMic(drained: (() -> Unit)? = null) {
        val rec = audioRecord ?: return
        val reader = micReader
        audioRecord = null
        micReader = null
        // Stop unblocks read. Release only once the reader is gone, off the UI thread.
        try { rec.stop() } catch (_: Exception) {}
        thread {
            try { reader?.join(); drained?.invoke() } finally { rec.release() }
        }
    }

    private fun stopAndTranscribe() {
        val stopped = System.nanoTime()
        state = State.TRANSCRIBING
        val cloud = dictation
        dictation = null
        val rec = recording
        recording = null
        cloud?.stoppedNs = stopped
        if (rec == null) stopMic() else stopMic {
            cloud?.drainMs = (System.nanoTime() - stopped) / 1_000_000
            rec.close()
            if (rec.size < Recording.MIN_BYTES) {
                cloud?.cancel()
                val empty = rec.size == 0L
                rec.delete()
                handler.post { tooShort(empty) }
            } else if (cloud == null) transcribeYiddish(rec) else {
                if (CloudTranscription.ready(this)) cloud.finishUpload()
                transcribeApi(rec, cloud)
            }
        }
        stopPulse()
        buzz()
        setAppearance(COLOR_BUSY)
        setBusy(true)
        if (rec != null) return

        val el = eleven
        if (el != null) {
            // The button stays busy until the last words come back (elevenListener's onDone).
            el.finish()
            return
        }

        val split = splitter
        if (split != null) {
            splitter = null
            liveStopped = true
            split.finish()?.let { sendPiece(liveTake, it) }
            if (piecesTyped == piecesSent) finishLive()
        }
    }

    private fun tooShort(empty: Boolean) = reset(if (empty)
        "No audio was recorded. Check that the microphone isn't in use by another app."
        else "Recording too short. Tap, speak, then tap again.")

    /** The X while recording: stops the microphone and throws the recording away (Isaac, 2026-12-01). */
    private fun cancelRecording() {
        if (state != State.RECORDING) return
        state = State.IDLE
        // Pieces already typed stay; pieces still on their way are not typed.
        liveTake++
        splitter = null
        eleven?.cancel()
        eleven = null
        liveStopped = false
        val thrown = recording
        recording = null
        stopMic { thrown?.delete() }
        dictation?.cancel()
        dictation = null
        stopPulse()
        buzz()
        Analytics.track("recording_canceled")
        reset(null)
        // Isaac (2026-12-03): the 2.5 s "Recording discarded" was annoying; show it for half a second.
        showFeedback("Recording discarded", 500)
    }

    /** Sends one piece of a "Live transcription" take. Main thread. */
    private fun sendPiece(take: Int, pcm: ByteArray) {
        if (take != liveTake) return
        val n = piecesSent++
        if (!CloudTranscription.ready(this)) {
            pieceAnswered(take, n, pcm, CloudTranscription.Outcome(null, "", null,
                TranscriberClient.Result(null, CloudTranscription.NO_KEY)))
            return
        }
        CloudTranscription.run(this, WavWriter.encode(pcm)) { o -> handler.post { pieceAnswered(take, n, pcm, o) } }
    }

    /** Types each answer once every piece before it is typed, so the words stay in the order spoken. */
    private fun pieceAnswered(take: Int, n: Int, pcm: ByteArray, o: CloudTranscription.Outcome) {
        if (take != liveTake) return
        pieceAnswers[n] = pcm to o
        while (true) {
            val (audio, answer) = pieceAnswers.remove(piecesTyped) ?: break
            piecesTyped++
            typePiece(audio, answer)
        }
        if (liveStopped && piecesTyped == piecesSent) finishLive()
    }

    private fun typePiece(pcm: ByteArray, o: CloudTranscription.Outcome) {
        val text = o.text?.let { PauseSplitter.carryOn(lastPiece, it) }
        if (text != null) {
            lastPiece = text
            o.notice?.let { showFeedback(it, 4000) }
            history {
                if (HistoryStore.alwaysSaveAudio(this)) HistoryStore.addWithAudio(this, System.currentTimeMillis(), pcm, text, o.model)
                else HistoryStore.add(this, text, o.model)
            }
            injectText(text)
            return
        }
        val result = o.failure ?: return
        // A piece the model heard no words in is left out quietly.
        if (CloudTranscription.trackFailure(o.model, result)) return
        // Kept in History with its audio, where it can be sent again.
        val msg = result.error ?: NO_WORDS
        val time = System.currentTimeMillis()
        history { HistoryStore.addWithAudio(this, time, pcm, "", o.model, msg) }
        // Out of time: later pieces would be refused too, so the recording stops.
        if (result.errorCode in FreeMinutes.OUT_CODES && state == State.RECORDING) stopAndTranscribe()
        val say = { showFeedback("$msg\nSaved in History.", 4000) }
        if (!SubscribeSheet.offer(this, msg) { say() }) say()
    }

    /** ElevenLabs' answers for take [take], on the main thread; ignored once the take is canceled or replaced. */
    private fun elevenListener(take: Int) = object : ElevenLabsLive.Listener {
        override fun onText(text: String, pcm: ByteArray) {
            handler.post {
                if (take != liveTake) return@post
                val ctx = this@WhisperAccessibilityService
                history {
                    if (HistoryStore.alwaysSaveAudio(ctx) && pcm.isNotEmpty())
                        HistoryStore.addWithAudio(ctx, System.currentTimeMillis(), pcm, text, ElevenLabsLive.HISTORY_MODEL)
                    else HistoryStore.add(ctx, text, ElevenLabsLive.HISTORY_MODEL)
                }
                val typedOver = typeDraft(text, final = true)
                // Its guesses are already in the box the person left; typing the final words there would repeat them.
                if (!typedOver && draft.isNotEmpty() && startBox.place() == StartBox.Place.ELSEWHERE) copyInstead(text)
                else if (!typedOver) injectText(text)
                draft = ""
                draftOk = true
            }
        }

        override fun onPartial(text: String) {
            handler.post { if (take == liveTake) typeDraft(text, final = false) }
        }

        override fun onFailure(message: String, pcm: ByteArray, fatal: Boolean) {
            handler.post {
                if (take != liveTake) return@post
                elevenFailed = true
                Analytics.track("live_failed", mapOf("engine" to "elevenlabs", "fatal" to fatal))
                // Kept in History with its audio, where it can be sent again.
                if (pcm.isNotEmpty()) {
                    val ctx = this@WhisperAccessibilityService
                    val time = System.currentTimeMillis()
                    history { HistoryStore.addWithAudio(ctx, time, pcm, "", ElevenLabsLive.HISTORY_MODEL, message) }
                }
                showFeedback(if (pcm.isNotEmpty()) "$message\nSaved in History." else message, 4000)
            }
        }

        override fun onDone(anyWords: Boolean) {
            handler.post {
                if (take != liveTake) return@post
                eleven = null
                // A bad key or no credits while still talking: the recording stops.
                if (state == State.RECORDING) {
                    stopMic()
                    stopPulse()
                    buzz()
                }
                if (!anyWords && !elevenFailed) { reset("No speech heard."); return@post }
                state = State.IDLE
                setBusy(false)
                setAppearance(COLOR_IDLE)
            }
        }
    }

    /**
     * Isaac (2026-12-01): "It's not instantly live." Words are typed as ElevenLabs hears them and
     * fixed in place as it changes its mind: only the part that changed is deleted and retyped.
     * Works where the app types like a keyboard (Android 13 and later); elsewhere the words come at
     * each pause. Returns false when it couldn't type, so the caller types the final words the usual way.
     */
    private fun typeDraft(text: String, final: Boolean): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 33 || !draftOk) return false
        if (startBox.place().let { it == StartBox.Place.ELSEWHERE || it == StartBox.Place.GONE }) return false
        val c = inputMethod?.currentInputConnection ?: return false
        val before = c.getSurroundingText(maxOf(draft.length, 1), 0, 0)?.let { s ->
            s.text.subSequence(0, s.selectionStart.coerceIn(0, s.text.length)).toString()
        } ?: return false
        if (draft.isNotEmpty() && !before.endsWith(draft)) { draftOk = false; return false }
        val space = if (draft.isNotEmpty()) draft.startsWith(" ")
                    else before.isNotEmpty() && !before.last().isWhitespace()
        val target = (if (space) " " else "") + text
        var same = 0
        while (same < draft.length && same < target.length && draft[same] == target[same]) same++
        if (draft.length > same) c.deleteSurroundingText(draft.length - same, 0)
        if (target.length > same) c.commitText(target.substring(same), 1, null)
        draft = if (final) "" else target
        if (final) Analytics.track("text_inserted", mapOf("method" to "keyboard_live"))
        return true
    }

    private fun finishLive() {
        liveStopped = false
        if (piecesSent == 0) { reset("No speech heard. Nothing was sent."); return }
        state = State.IDLE
        setBusy(false)
        setAppearance(COLOR_IDLE)
    }

    /** A Yiddish take: the Yiddish model on Isaac's PC (see [YiddishServer]). */
    private fun transcribeYiddish(rec: Recording) {
        val seconds = Math.round(rec.size / 3200.0) / 10.0
        val appVersion = BuildConfig.VERSION_NAME
        val install = YiddishServer.installId(this)
        YiddishServer.transcribe(this, WavWriter.encode(rec.pcm()), appVersion, install) { result ->
            if (!result.text.isNullOrBlank()) {
                Analytics.track("transcribed", mapOf("model" to "yiddish-pc", "seconds" to seconds, "backup_model" to false, "free_minutes" to false))
                // Signed in to the website (WebAccount): the text goes to its history too.
                WebAccount.save(this, result.text, seconds)
                handleTranscriptionResult(result.text, "yiddish-pc", rec)
            } else if (YiddishServer.isOff(result)) {
                yiddishTake = false
                handler.post { showFeedback(YiddishServer.OFF_NOTICE, 3000) }
                transcribeApi(rec)
            } else {
                failTranscription(rec, "yiddish-pc", result)
            }
        }
    }

    private fun transcribeLocal(pcm: ByteArray, transcriber: LocalTranscriber) {
        thread {
            try {
                // Convert 16-bit PCM bytes to float samples
                val samples = FloatArray(pcm.size / 2)
                for (i in samples.indices) {
                    val lo = pcm[i * 2].toInt() and 0xFF
                    val hi = pcm[i * 2 + 1].toInt()
                    samples[i] = ((hi shl 8) or lo).toShort().toFloat() / 32768f
                }

                val t0 = System.currentTimeMillis()
                val text = transcriber.transcribe(samples, SAMPLE_RATE)
                val ms = System.currentTimeMillis() - t0
                Log.i(TAG, "Local transcription: ${ms}ms, ${samples.size / SAMPLE_RATE}s audio")

                handleTranscriptionResult(text)
            } catch (e: Exception) {
                Log.e(TAG, "Local transcription failed", e)
                handler.post {
                    toast("Local error: ${e.message}")
                    state = State.IDLE
                    setBusy(false)
                    setAppearance(COLOR_IDLE)
                }
            }
        }
    }

    /** [cloud] is the same recording already trimmed, compressed and partly uploaded, when there is one. */
    private fun transcribeApi(rec: Recording, cloud: CloudTranscription.Take? = null) {
        if (!CloudTranscription.ready(this)) { cloud?.cancel(); failWithRetry(rec, CloudTranscription.NO_KEY); return }
        CloudTranscription.send(this, rec, cloud) { o ->
            if (o.text != null) {
                o.notice?.let { showFeedback(it, 4000) }
                handleTranscriptionResult(o.text, o.model, rec, cloud?.stoppedNs)
            } else {
                failTranscription(rec, o.model, o.failure!!)
            }
        }
    }

    /**
     * When the model answered but heard no words, sending the same audio again gives the same
     * empty answer, so the button goes back to the mic and a tap starts a new recording.
     * Other failures (network, server) keep the recording for a retry.
     */
    private fun failTranscription(rec: Recording, model: String, result: TranscriberClient.Result) {
        if (CloudTranscription.trackFailure(model, result)) {
            history { rec.delete() }
            handler.post { reset(NO_WORDS) }
        } else {
            failWithRetry(rec, result.error ?: NO_WORDS, model)
        }
    }

    /** [usedModel] is the model that wrote [text], saved with it in history; [rec] is the recording. */
    private fun handleTranscriptionResult(text: String?, usedModel: String? = null, rec: Recording? = null, stoppedNs: Long? = null) {
        if (text.isNullOrBlank()) {
            history { rec?.delete() }
            handler.post {
                toast("No speech detected")
                state = State.IDLE
                setBusy(false)
                setAppearance(COLOR_IDLE)
            }
            return
        }

        // Save your exact words to history (kept 24 hours, or forever if that's turned on).
        val model = usedModel ?: if (prefs().getBoolean("use_local", false)) "local"
                    else prefs().getString("cloud_model", TranscriberClient.DEFAULT_MODEL) ?: ""
        history {
            // An earlier try that failed saved this recording; it now gets its text.
            val updated = rec?.inHistory == true &&
                HistoryStore.update(this, rec.time) { it.copy(text = text, model = model, error = null) }
            if (!updated) {
                if (rec != null && HistoryStore.alwaysSaveAudio(this)) HistoryStore.addWithAudio(this, rec, text, model)
                else HistoryStore.add(this, text, model)
            }
            rec?.delete()
        }

        val usePostProcessing = prefs().getBoolean("use_post_processing", false)
        val apiKey = prefs().getString("api_key", "") ?: ""

        if (usePostProcessing) {
            if (apiKey.isBlank()) {
                handler.post {
                    toast("Post-processing needs API key. Using raw text.")
                    injectText(text, stoppedNs)
                    state = State.IDLE
                    setBusy(false)
                    setAppearance(COLOR_IDLE)
                }
                return
            }

            val prompt = prefs().getString("post_processing_prompt", PostProcessor.DEFAULT_PROMPT) ?: PostProcessor.DEFAULT_PROMPT
            
            PostProcessor.process(text, prompt, apiKey) { result ->
                handler.post {
                    if (result.text != null && result.text.isNotBlank()) {
                        injectText(result.text, stoppedNs)
                    } else {
                        injectText(text, stoppedNs)
                        showFeedback("Cleanup failed. Inserted your exact words.", 3000)
                    }
                    state = State.IDLE
                    setBusy(false)
                    setAppearance(COLOR_IDLE)
                }
            }
        } else {
            handler.post {
                injectText(text, stoppedNs)
                state = State.IDLE
                setBusy(false)
                setAppearance(COLOR_IDLE)
            }
        }
    }

    private fun reset(msg: String?) {
        if (msg != null) toast(msg)
        state = State.IDLE
        setBusy(false)
        setAppearance(COLOR_IDLE)
    }

    // --- Text injection ---

    /**
     * Types the text into the focused box the way a keyboard does (Android 13 and later), so
     * every box takes it as typing. Isaac (2026-11-29): Grok's box in X dropped text set any
     * other way, while pasting from Gboard worked. Without a keyboard connection (older Android,
     * or no box has the cursor) it sets the box's text directly, and only when no box accepts
     * that (for example, Termux's terminal) does it copy to the clipboard and paste, saying so.
     *
     * The words go only to the box the dictation started in ([StartBox]; Isaac, 2026-12-29), even
     * if the cursor is in another one by now. If that box is gone, they are copied instead.
     */
    private fun injectText(text: String, stoppedNs: Long? = null) {
        fun inserted(method: String) = Analytics.track("text_inserted", mapOf("method" to method,
            "stop_to_text_ms" to (stoppedNs?.let { (System.nanoTime() - it) / 1_000_000 } ?: -1)))
        val place = startBox.place()
        if (place == StartBox.Place.GONE) {
            Log.i(TAG, "The box the dictation started in is gone; copied")
            inserted("box_gone")
            copiedWords = if (copiedWords.isEmpty()) text else "$copiedWords $text"
            copyInstead(copiedWords, "That text box is gone.")
            return
        }
        if (place != StartBox.Place.ELSEWHERE && typeLikeKeyboard(text)) {
            Log.i(TAG, "Text typed like a keyboard")
            inserted("keyboard")
            return
        }

        val candidates = startBox.node?.let { listOf(AccessibilityNodeInfo.obtain(it)) } ?: findInjectionCandidates()
        Log.i(TAG, "Injecting text into ${candidates.size} candidate node(s)")

        var typed = false
        try {
            // First pass: set the text directly. No clipboard involved.
            for (candidate in candidates) {
                if (trySetText(candidate, text)) {
                    typed = true
                    checkTextLanded(candidate, text, ::inserted)
                    break
                }
            }
            // Second pass, only for boxes that refuse direct typing: clipboard + paste.
            if (!typed) {
                val clip = ClipData.newPlainText("Word for Word", text)
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
                var pasted = false
                for (candidate in candidates) {
                    if (tryPaste(candidate)) { pasted = true; break }
                }
                inserted(if (pasted) "pasted" else "clipboard_only")
                if (pasted) showFeedback("Pasted (this box doesn't accept typed text)", 3000)
                else showCopiedInstead()
            }
        } finally {
            candidates.forEach { it.recycle() }
        }

        Log.i(TAG, if (typed) "Text typed with ACTION_SET_TEXT" else "Fell back to clipboard")
    }

    /**
     * Puts the words in at the cursor, over any selected text, as a keyboard would. Needs
     * Android 13 or later and a box with the cursor; false when it can't. Nothing reads the box
     * back afterwards: Isaac (2026-11-29) saw 0.9.24 copy words Telegram had typed fine to the
     * clipboard with the "Couldn't type here" message, so the read-back can't be trusted, and a
     * box that drops keyboard typing would drop every keyboard's words too.
     */
    private fun typeLikeKeyboard(text: String): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 33) return false
        val connection = inputMethod?.currentInputConnection ?: return false
        // Add a space when dictating right after a word, so two dictations don't run together.
        val before = connection.getSurroundingText(1, 0, 0)?.let { s ->
            s.text.subSequence(0, s.selectionStart.coerceIn(0, s.text.length)).toString()
        }.orEmpty()
        val needsSpace = before.isNotEmpty() && !before.last().isWhitespace() && !text.first().isWhitespace()
        connection.commitText(if (needsSpace) " $text" else text, 1, null)
        return true
    }

    private fun copyInstead(text: String, why: String = "Couldn't type here.") {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("Word for Word", text))
        showCopiedInstead(why)
    }

    private fun showCopiedInstead(why: String = "Couldn't type here.") {
        showFeedback("$why Copied to clipboard and saved to history", 3000)
        showingPasteFailure = true
        handler.removeCallbacks(endPasteFailure)
        handler.postDelayed(endPasteFailure, 3000)
    }

    /**
     * Some boxes answer "done" to ACTION_SET_TEXT and keep nothing (Grok in X, 2026-11-29). The
     * action runs in the app before it answers, so the box is read again right away; if the words
     * aren't there, they go to the clipboard with the usual message, never lost without a word.
     * It never types them a second time.
     */
    private fun checkTextLanded(node: AccessibilityNodeInfo, text: String, inserted: (String) -> Unit) {
        try {
            // The box is gone (the screen changed) or hides what's in it: nothing to check.
            if (!node.refresh() || node.isPassword) {
                inserted("typed")
                return
            }
            val now = if (isPlaceholder(node)) "" else node.text?.toString().orEmpty()
            val landed = now.contains(text.trim())
            Log.i(TAG, "Typed text in the box => $landed (textLength=${now.length})")
            inserted(if (landed) "typed" else "typed_dropped")
            if (!landed) copyInstead(text)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't check the typed text", e)
        }
    }

    private fun findInjectionCandidates(): List<AccessibilityNodeInfo> {
        val candidates = mutableListOf<AccessibilityNodeInfo>()

        rootInActiveWindow?.let { root ->
            Log.i(TAG, "Active root: package=${root.packageName} class=${root.className}")
            collectInjectionCandidates(root, candidates)
            root.recycle()
        }

        windows
            ?.filter { it.isActive || it.isFocused }
            ?.forEach { window ->
                val root = window.root ?: return@forEach
                Log.i(
                    TAG,
                    "Window root: type=${window.type} active=${window.isActive} focused=${window.isFocused} package=${root.packageName} class=${root.className}"
                )
                collectInjectionCandidates(root, candidates)
                root.recycle()
            }

        return candidates.sortedByDescending(::candidateScore)
    }

    private fun collectInjectionCandidates(
        root: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { out += it }
        root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)?.let { out += it }
        collectPotentialTargets(root, out)
    }

    private fun collectPotentialTargets(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (isPotentialInjectionTarget(node)) {
            out += AccessibilityNodeInfo.obtain(node)
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectPotentialTargets(child, out)
            } finally {
                child.recycle()
            }
        }
    }

    private fun isPotentialInjectionTarget(node: AccessibilityNodeInfo): Boolean {
        val className = node.className?.toString().orEmpty()
        return node.isFocused ||
            node.isEditable ||
            className.contains("EditText") ||
            className.contains("TerminalView") ||
            findCustomPasteAction(node) != null
    }

    private fun candidateScore(node: AccessibilityNodeInfo): Int {
        val className = node.className?.toString().orEmpty()
        var score = 0
        if (findCustomPasteAction(node) != null) score += 100
        if (className.contains("TerminalView")) score += 80
        if (node.isEditable) score += 60
        if (node.isFocused) score += 40
        if (className.contains("EditText")) score += 20
        return score
    }

    /**
     * Inserts the text at the cursor (or over the selected text) by setting the box's
     * whole contents, then puts the cursor right after the new words.
     */
    private fun trySetText(node: AccessibilityNodeInfo, text: String): Boolean {
        logNode("Trying node", node)
        if (!node.isEditable && node.className?.toString()?.contains("EditText") != true) return false

        // Read the box fresh, not from Android's cache, so the placeholder flag is current.
        node.refresh()
        val current = if (isPlaceholder(node)) "" else node.text?.toString().orEmpty()
        val selStart = node.textSelectionStart
        val selEnd = node.textSelectionEnd
        // On Android 7 and older (and in some apps), an empty box reports its grey placeholder,
        // like "Type a message...", as its text, with no cursor or the cursor at the start.
        // So text with the cursor missing or at the start gets pasted at the box's real cursor
        // instead: the placeholder never gets typed, and real text, if that's what it was, stays
        // untouched with the words added where the cursor is. (A friend's build also treats a
        // cursor at the start as a placeholder sign.)
        if (current.isNotEmpty() && selStart <= 0 && selEnd <= 0) {
            val clip = ClipData.newPlainText("Word for Word", text)
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
            val ok = tryPaste(node)
            Log.i(TAG, "No cursor in a box with text; pasted => $ok")
            if (ok) return true
        }
        val start = if (selStart in 0..current.length) selStart else current.length
        val end = if (selEnd in 0..current.length) selEnd else start
        val from = minOf(start, end)
        val to = maxOf(start, end)

        // Add a space when dictating right after a word, so two dictations don't run together.
        val needsSpace = from > 0 && !current[from - 1].isWhitespace() && !text.first().isWhitespace()
        val insert = if (needsSpace) " $text" else text
        val updated = current.replaceRange(from, to, insert)

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        Log.i(TAG, "ACTION_SET_TEXT => $ok")
        if (!ok) return false

        val cursor = from + insert.length
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
        })
        return true
    }

    /**
     * An empty box reports its grey placeholder ("Message" in WhatsApp) as its text.
     * Some apps flag this correctly and some only sometimes, so this checks three ways:
     * the flag, the box's declared placeholder, and placeholders this box showed before.
     */
    private fun isPlaceholder(node: AccessibilityNodeInfo): Boolean {
        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return true
        val key = placeholderKey(node)
        // Android 7 and older don't report placeholders, so only remembered ones are caught there.
        if (android.os.Build.VERSION.SDK_INT < 26) return key != null && knownPlaceholders().contains("$key|$text")
        if (node.isShowingHintText) {
            rememberPlaceholder(key, text)
            return true
        }
        val hint = node.hintText?.toString()?.trim()
        if (!hint.isNullOrEmpty() && text == hint) {
            rememberPlaceholder(key, text)
            return true
        }
        return key != null && knownPlaceholders().contains("$key|$text")
    }

    /** Identifies a text box by app and view ID, for example WhatsApp's message box. */
    private fun placeholderKey(node: AccessibilityNodeInfo): String? {
        val id = node.viewIdResourceName ?: return null
        return "${node.packageName}/$id"
    }

    private fun knownPlaceholders(): Set<String> =
        BUILT_IN_PLACEHOLDERS + (prefs().getStringSet("known_placeholders", emptySet()) ?: emptySet())

    private fun rememberPlaceholder(key: String?, text: String) {
        if (key == null) return
        val entry = "$key|$text"
        val known = knownPlaceholders()
        if (entry in known) return
        prefs().edit().putStringSet("known_placeholders", known + entry).apply()
    }

    /** Fallback for boxes that won't take typed text: paste whatever is on the clipboard. */
    private fun tryPaste(node: AccessibilityNodeInfo): Boolean {
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        findCustomPasteAction(node)?.let { action ->
            val ok = node.performAction(action.id)
            Log.i(TAG, "Custom action '${action.label}' (${action.id}) => $ok")
            if (ok) return true
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        Log.i(TAG, "ACTION_PASTE => $ok")
        return ok
    }

    private fun findCustomPasteAction(node: AccessibilityNodeInfo): AccessibilityNodeInfo.AccessibilityAction? =
        node.actionList.firstOrNull { action ->
            action.label?.toString()?.contains("paste", ignoreCase = true) == true
        }

    private fun logNode(prefix: String, node: AccessibilityNodeInfo) {
        val actions = node.actionList.joinToString { action ->
            action.label?.toString() ?: action.id.toString()
        }
        Log.i(
            TAG,
            // Never the box's text or description: that is what the person wrote, and the log is kept in release builds.
            "$prefix package=${node.packageName} class=${node.className} focused=${node.isFocused} editable=${node.isEditable} " +
                "textLength=${node.text?.length ?: 0} actions=[$actions]"
        )
    }

    private fun prefs() = getSharedPreferences("phonewhisper", MODE_PRIVATE)
    /**
     * Shows a message next to the floating button. (Android hides Toast messages from
     * background services on recent versions, which made errors silent, so messages use
     * the app's own on-screen bubble instead.)
     */
    private fun toast(msg: String) {
        Log.w(TAG, "Message to user: $msg")
        // Isaac (2026-11-19) wanted errors to go away faster: 4.5 s became 2.5 s.
        showFeedback(msg, 2500)
    }
}
