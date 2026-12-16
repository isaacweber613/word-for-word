package com.kafkasl.phonewhisper

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.radiobutton.MaterialRadioButton
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MainActivity : AppCompatActivity() {

    private lateinit var statusSubtitle: TextView
    private lateinit var audioRowSub: TextView
    private lateinit var accRowSub: TextView
    private lateinit var keepRunningRowSub: TextView
    private lateinit var updateRow: LinearLayout
    private lateinit var updateRowSub: TextView
    private var update: Updater.Release? = null
    private lateinit var updateAction: UpdateAction
    private var updateChecking = false
    private lateinit var statusRow: LinearLayout
    private lateinit var permissionsRow: LinearLayout
    private lateinit var permissionsRowSub: TextView
    private lateinit var scroll: ScrollView
    private lateinit var mainPage: LinearLayout
    /** Back on a settings page returns to the main page; on the main page it leaves as usual. */
    private val backToMain = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = openPage(mainPage)
    }
    private lateinit var audioRow: LinearLayout
    private lateinit var accRow: LinearLayout
    private lateinit var keepRunningRow: LinearLayout
    private lateinit var vibrateSwitch: MaterialSwitch
    private lateinit var analyticsSwitch: MaterialSwitch
    private lateinit var cursorSwitch: MaterialSwitch
    private lateinit var hiddenAppsRow: LinearLayout
    private lateinit var hiddenAppsRowSub: TextView

    // Export and import of all settings, including the API key (SettingsBackup.kt).
    private val exportLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) exportSettings(uri)
    }
    private val importLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importSettings(uri)
    }

    // Export of History (transcriptions and saved recordings) into one ZIP file (HistoryExport.kt).
    private val exportHistoryLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) runHistoryExport(uri)
    }
    /** The progress box of a running history export, while this screen shows it. */
    private var historyExportDialog: android.app.AlertDialog? = null
    private val historyExportTicker = Handler(Looper.getMainLooper())

    /** One history export in progress. It runs on its own thread and outlives a rotated screen. */
    private class HistoryExportJob(val uri: android.net.Uri, val total: Int) {
        val done = AtomicInteger()
        val bytes = AtomicLong()
        val cancel = AtomicBoolean()
    }
    private lateinit var keyRowSub: TextView
    private lateinit var elevenRowSub: TextView
    private lateinit var planRow: LinearLayout
    private lateinit var planRowTitle: TextView
    private lateinit var planRowSub: TextView
    private lateinit var cloudModelRow: LinearLayout
    private lateinit var cloudModelRowSub: TextView
    private lateinit var verbatimRow: LinearLayout
    private lateinit var languageRow: LinearLayout
    private lateinit var speakersRow: LinearLayout
    private lateinit var webAccountRow: LinearLayout
    private lateinit var languageRowSub: TextView
    private lateinit var promptRowSub: TextView
    private lateinit var promptRow: LinearLayout
    private lateinit var modelContainer: LinearLayout
    private lateinit var promptContainer: LinearLayout
    private lateinit var shortcutSwitch: MaterialSwitch
    private lateinit var shortcutRowSub: TextView
    private lateinit var shortcutKeysRow: LinearLayout
    private lateinit var shortcutKeysRowSub: TextView
    private lateinit var shortcutYiddishRow: LinearLayout
    private lateinit var shortcutYiddishRowSub: TextView
    private lateinit var shortcutHoldRow: LinearLayout
    private lateinit var shortcutHoldRowSub: TextView
    private lateinit var shortcutBlockRow: LinearLayout
    private lateinit var shortcutBlockSwitch: MaterialSwitch
    private lateinit var shortcutBlockRowSub: TextView

    // Setup walkthrough state
    private var setupDialog: android.app.AlertDialog? = null
    private var setupSnoozed = false
    private var audioAsked = false
    private var setupWasIncomplete = false
    private var setupDialogStep: SetupStep? = null

    private val modelRows = mutableMapOf<String, ModelRowViews>()
    private val promptRows = mutableMapOf<String, PromptRowViews>()

    private data class ModelRowViews(
        val radio: MaterialRadioButton,
        val progress: LinearProgressIndicator,
        val subtitle: TextView,
        val dlBtn: MaterialButton
    )

    private data class PromptRowViews(
        val radio: MaterialRadioButton,
        val subtitle: TextView
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Isaac (2026-12-01): the main page lists the settings pages, with no blue section headings;
        // each page opens in place with a back arrow on top.
        val root = vertical(0, 0)

        val header = TextView(this).apply {
            text = "Word for Word"
            textSize = 32f
            setPadding(dp(24), dp(32), dp(24), dp(24))
        }
        root.addView(header)

        // Shown only when something is missing (Isaac, 2026-12-01); tapping it restarts the setup walkthrough.
        statusRow = settingsRow("Status", "Checking...") {
            setupSnoozed = false
            maybeRunSetup()
        }
        statusSubtitle = statusRow.findViewWithTag("subtitle")
        root.addView(statusRow)

        // Shown only when GitHub has a newer release: tap to download, then tap to install.
        updateRow = settingsRow("Update", "") { onUpdateTapped() }
        updateRowSub = updateRow.findViewWithTag("subtitle")
        updateAction = UpdateAction(this, updateRowSub)
        updateRow.visibility = View.GONE
        root.addView(updateRow)

        // --- Permissions page ---
        val permissionsPage = page("Permissions")

        audioRow = settingsRow("Audio permission", "Checking...") {
            if (!hasPerm(Manifest.permission.RECORD_AUDIO)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            }
        }
        audioRowSub = audioRow.findViewWithTag("subtitle")
        permissionsPage.addView(audioRow)

        accRow = settingsRow("Accessibility service", "Checking...") {
            setupSnoozed = false
            if (WhisperAccessibilityService.instance == null) showAccessibilityStep()
            else openAccessibilitySettings()
        }
        accRowSub = accRow.findViewWithTag("subtitle")
        permissionsPage.addView(accRow)

        keepRunningRow = settingsRow("Keep running", "") { showKeepRunning() }
        keepRunningRowSub = keepRunningRow.findViewWithTag("subtitle")
        permissionsPage.addView(keepRunningRow)

        // --- Transcription settings page ---
        val transcriptionPage = page("Transcription settings")

        // Cloud-only fork: there is no local engine, and any old "local" choice from an earlier version is reset.
        prefs().edit().putBoolean("use_local", false).apply()

        cloudModelRow = settingsRow("Cloud model", "") { pickCloudModel() }
        cloudModelRowSub = cloudModelRow.findViewWithTag("subtitle")
        transcriptionPage.addView(cloudModelRow)

        val verbatimSwitch = MaterialSwitch(this).apply {
            isChecked = prefs().getBoolean("verbatim", false)
            isClickable = false
        }
        verbatimRow = settingsRow("Verbatim mode",
            "On: asks the model to keep \"um,\" \"uh,\" repeats, and false starts. Off: asks it to remove them when the model has a cleanup switch",
            verbatimSwitch) {
            val newVal = !verbatimSwitch.isChecked
            prefs().edit().putBoolean("verbatim", newVal).apply()
            verbatimSwitch.isChecked = newVal
        }
        transcriptionPage.addView(verbatimRow)

        languageRow = settingsRow("Language", "") { pickLanguage() }
        languageRowSub = languageRow.findViewWithTag("subtitle")
        transcriptionPage.addView(languageRow)

        // Isaac (2026-12-16): who said what in files shared to the app, only with Yiddish picked (Speakers).
        val speakersSwitch = MaterialSwitch(this).apply {
            isChecked = prefs().getBoolean(Speakers.PREF, false)
            isClickable = false
        }
        speakersRow = settingsRow("Speaker labels",
            "Files you share show who said what. Name a speaker in History and their voice keeps that name next time",
            speakersSwitch) {
            val on = !speakersSwitch.isChecked
            prefs().edit().putBoolean(Speakers.PREF, on).apply()
            speakersSwitch.isChecked = on
        }
        transcriptionPage.addView(speakersRow)

        // Isaac (2026-12-16): with Yiddish picked, sign in with one of the phone's Google accounts and the Yiddish
        // texts also go to that account's history on the website (WebAccount). Android's account sheet, no browser.
        webAccountRow = settingsRow("Save to yiddishvoicetotext.com", "") { webAccountTapped() }
        transcriptionPage.addView(webAccountRow)

        // Isaac (2026-12-01), off by default: words are typed at each pause while you keep talking,
        // and silent pauses are never sent (PauseSplitter). Turning it on downloads the 1.2 MB
        // speech detector once (SileroVad), so the app stays the same size for everyone else.
        val liveSwitch = MaterialSwitch(this).apply {
            isChecked = prefs().getBoolean(WhisperAccessibilityService.PREF_LIVE, false)
            isClickable = false
        }
        val liveSubtitle = "Types your words each time you pause"
        lateinit var liveRow: LinearLayout
        liveRow = settingsRow("Live transcription", liveSubtitle, liveSwitch) {
            val on = !liveSwitch.isChecked
            val sub = liveRow.findViewWithTag<TextView>("subtitle")
            if (!on || SileroVad.downloaded(this)) {
                prefs().edit().putBoolean(WhisperAccessibilityService.PREF_LIVE, on).apply()
                liveSwitch.isChecked = on
                return@settingsRow
            }
            liveRow.isEnabled = false
            sub.text = "Downloading (1.2 MB)..."
            Thread {
                val failed = SileroVad.download(this)
                runOnUiThread {
                    liveRow.isEnabled = true
                    sub.text = liveSubtitle
                    if (failed != null) {
                        Toast.makeText(this, failed, Toast.LENGTH_LONG).show()
                    } else {
                        prefs().edit().putBoolean(WhisperAccessibilityService.PREF_LIVE, true).apply()
                        liveSwitch.isChecked = true
                    }
                }
            }.start()
        }
        transcriptionPage.addView(liveRow)

        val keyRow = settingsRow("OpenRouter API Key", "Tap to set") { promptApiKey() }
        keyRowSub = keyRow.findViewWithTag("subtitle")
        transcriptionPage.addView(keyRow)

        // Isaac (2026-12-01): with your own ElevenLabs key, Live transcription uses Scribe v3 Live.
        val elevenRow = settingsRow("ElevenLabs API Key", "") { promptElevenLabsKey() }
        elevenRowSub = elevenRow.findViewWithTag("subtitle")
        transcriptionPage.addView(elevenRow)

        // Local Models section
        modelContainer = vertical(0)
        for (m in MODEL_CATALOG) modelContainer.addView(buildModelRow(m))
        // Not added to the screen: this fork doesn't ship the on-phone speech engine.

        // --- Post-Processing (removed from the screen) ---
        // This fork never rewrites your words, so the cleanup option is gone and any
        // earlier "on" setting is turned off. The views below are built but not shown.
        prefs().edit().putBoolean("use_post_processing", false).apply()

        promptContainer = vertical(0)
        for (preset in promptPresets()) promptContainer.addView(buildPromptRow(preset))

        promptRow = settingsRow("Edit current prompt", currentPrompt()) { promptPostProcessing() }
        promptRowSub = promptRow.findViewWithTag("subtitle")
        promptRowSub.maxLines = 2
        promptRowSub.ellipsize = android.text.TextUtils.TruncateAt.END

        // --- Mic button page ---
        val micPage = page("Mic button")

        vibrateSwitch = MaterialSwitch(this).apply { isClickable = false }
        micPage.addView(settingsRow("Vibrate", "A short buzz when recording starts and stops", vibrateSwitch) {
            prefs().edit().putBoolean("vibrate", !prefs().getBoolean("vibrate", true)).apply()
            refresh()
        })

        // Isaac (2026-11-16): turn off showing the button for the cursor alone, or bring it back in
        // apps where it was dropped on the X. Renamed 2026-12-01 at his request.
        cursorSwitch = MaterialSwitch(this).apply { isClickable = false }
        micPage.addView(settingsRow("Show with the keyboard closed",
            "When a text box has the cursor. Off: only while the keyboard is open. To turn it off in one app, drag the button to the X at the bottom",
            cursorSwitch) {
            val p = prefs()
            p.edit().putBoolean(WhisperAccessibilityService.PREF_SHOW_WITH_CURSOR,
                !p.getBoolean(WhisperAccessibilityService.PREF_SHOW_WITH_CURSOR, true)).apply()
            refresh()
        })
        hiddenAppsRow = settingsRow("Only with the keyboard open in", "") { pickHiddenApps() }
        hiddenAppsRowSub = hiddenAppsRow.findViewWithTag("subtitle")
        micPage.addView(hiddenAppsRow)

        // --- Privacy page ---
        val privacyPage = page("Privacy")

        analyticsSwitch = MaterialSwitch(this).apply { isClickable = false }
        privacyPage.addView(settingsRow("Share usage data",
            "Anonymous counts, like recordings made and errors. Never your audio, words or API key", analyticsSwitch) {
            Analytics.setEnabled(this, !Analytics.enabled(this))
            refresh()
        })

        // Google Play requires the privacy policy inside the app. Isaac (2026-11-11): Play build only.
        if (BuildConfig.FLAVOR == "play") {
            privacyPage.addView(settingsRow("Privacy policy", "How recordings, text and usage data are handled") {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(
                    "https://nuchemweber.com/wordforword/privacy")))
            })
        }

        // --- Export and import page ---
        val backupPage = page("Export and import")
        backupPage.addView(settingsRow("Export settings", "Save all settings, including your API key, to a file") {
            exportLauncher.launch("word-for-word-settings.json")
        })
        backupPage.addView(settingsRow("Import settings", "Load settings from a file you exported") {
            importLauncher.launch(arrayOf("*/*"))
        })
        backupPage.addView(settingsRow("Export history", "Save every transcription and saved recording as one ZIP file") {
            startHistoryExport()
        })

        // --- Keyboard shortcuts page (for phones with a physical keyboard) ---
        val shortcutPage = page("Keyboard shortcuts")
        shortcutSwitch = MaterialSwitch(this).apply {
            isChecked = prefs().getBoolean("shortcut_enabled", false)
            isClickable = false
        }
        val shortcutRow = settingsRow("Start and stop talking", "", shortcutSwitch) {
            when {
                shortcutSwitch.isChecked -> setShortcutEnabled(false)
                Shortcut.keys(prefs()).isEmpty() -> captureShortcut(onSaved = { setShortcutEnabled(true) })
                else -> setShortcutEnabled(true)
            }
        }
        shortcutRowSub = shortcutRow.findViewWithTag("subtitle")
        shortcutPage.addView(shortcutRow)
        shortcutKeysRow = settingsRow("Shortcut keys", "") { captureShortcut(null) }
        shortcutKeysRowSub = shortcutKeysRow.findViewWithTag("subtitle")
        shortcutPage.addView(shortcutKeysRow)
        // Shown only with Yiddish picked as the language: a second shortcut for Yiddish takes.
        shortcutYiddishRow = settingsRow("Yiddish shortcut keys", "") { captureShortcut(null, "shortcut_yiddish_keys") }
        shortcutYiddishRowSub = shortcutYiddishRow.findViewWithTag("subtitle")
        shortcutPage.addView(shortcutYiddishRow)
        shortcutHoldRow = settingsRow("How long to press", "") { pickHoldTime() }
        shortcutHoldRowSub = shortcutHoldRow.findViewWithTag("subtitle")
        shortcutPage.addView(shortcutHoldRow)
        // Shown only for a one-key shortcut; two-key shortcuts never block their keys.
        shortcutBlockSwitch = MaterialSwitch(this).apply { isClickable = false }
        shortcutBlockRow = settingsRow("Turn off the key's normal job", "", shortcutBlockSwitch) {
            prefs().edit().putBoolean("shortcut_block_key", !shortcutBlockSwitch.isChecked).apply()
            WhisperAccessibilityService.instance?.applyShortcutSettings()
            refresh()
        }
        shortcutBlockRowSub = shortcutBlockRow.findViewWithTag("subtitle")
        shortcutPage.addView(shortcutBlockRow)

        // --- The main page's list ---
        root.addView(settingsRow("Transcription settings", "") { openPage(transcriptionPage) })
        root.addView(settingsRow("Mic button", "") { openPage(micPage) })
        root.addView(settingsRow("History", "") {
            startActivity(Intent(this, HistoryActivity::class.java))
        })

        // The paid plan, Play build only (Isaac, 2026-11-20): subscribe, then add hours or manage it.
        // Shows the hours left (Isaac, 2026-11-29: "It doesn't tell you how many hours you have").
        planRow = settingsRow("Subscribe", "") { onPlanTap() }
        planRowTitle = planRow.findViewWithTag("title")
        planRowSub = planRow.findViewWithTag("subtitle")
        planRow.visibility = if (Billing.available) View.VISIBLE else View.GONE
        root.addView(planRow)

        // Hours someone gave you (Access) come only from tapping their link; no build has a row to type
        // the code (Play since 2026-11-24, GitHub builds since Isaac asked on 2026-11-28). This row only
        // shows how many are left, while the phone has them (Isaac, 2026-11-29).
        givenRow = settingsRow("Your hours", "")
        givenRowTitle = givenRow.findViewWithTag("title")
        givenRowSub = givenRow.findViewWithTag("subtitle")
        givenRow.visibility = View.GONE
        root.addView(givenRow)

        permissionsRow = settingsRow("Permissions", "") { openPage(permissionsPage) }
        permissionsRowSub = permissionsRow.findViewWithTag("subtitle")
        root.addView(permissionsRow)
        root.addView(settingsRow("Keyboard shortcuts", "") { openPage(shortcutPage) })
        root.addView(settingsRow("Privacy", "") { openPage(privacyPage) })
        root.addView(settingsRow("Export and import", "") { openPage(backupPage) })

        mainPage = root
        scroll = ScrollView(this).apply {
            setBackgroundColor(attrColor(android.R.attr.colorBackground))
            addView(root)
            // Android 15+ draws apps under the status and navigation bars; pad so nothing hides behind them.
            clipToPadding = false
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
                val bars = insets.getInsets(
                    androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(scroll)
        onBackPressedDispatcher.addCallback(this, backToMain)

        // The setup walkthrough (maybeRunSetup) asks for the microphone, so no request here.
        refresh()
        useAccessLink(intent)
        // A subscription bought on another phone, or a month that renewed, reaches the server.
        // Also with the person's own key: Yiddish takes use the minutes and hours whatever key is typed.
        if (Billing.available) Billing.sync(this) { runOnUiThread { if (!isFinishing) refresh() } }
    }

    override fun onResume() {
        super.onResume()
        historyExportFront = this
        // The service can finish turning on a moment after you return from Settings; update when it does.
        WhisperAccessibilityService.onStateChanged = { refresh(); maybeRunSetup() }
        refresh(); maybeRunSetup()
        // Reopening from recent apps doesn't restart the screen, so check here, not only at start.
        checkForUpdate()
        loadFreeMinutes()
        if (historyExportJob != null) showHistoryExportProgress()
        WebAccount.flush(this)
    }

    /** Signed out: the phone's Google accounts in Android's sheet. Signed in: sign out, or delete the account there. */
    private fun webAccountTapped() {
        val email = WebAccount.email(this)
        if (email == null) {
            WebAccount.signIn(this) { problem ->
                if (problem != null) Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
                refresh()
            }
            return
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("yiddishvoicetotext.com")
            .setMessage("Signed in as $email. New Yiddish texts are saved to your history there.")
            .setPositiveButton("Sign out") { _, _ -> WebAccount.signOut(this); refresh() }
            .setNeutralButton("Delete account") { _, _ ->
                try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("${WebAccount.SITE}/account"))) }
                catch (_: Exception) { Toast.makeText(this, "${WebAccount.SITE}/account", Toast.LENGTH_LONG).show() }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    override fun onPause() {
        if (historyExportFront === this) historyExportFront = null
        hideHistoryExportProgress()
        WhisperAccessibilityService.onStateChanged = null
        super.onPause()
    }

    override fun onDestroy() {
        hideHistoryExportProgress()
        if (historyExportFront === this) historyExportFront = null
        super.onDestroy()
    }
    override fun onRequestPermissionsResult(c: Int, p: Array<String>, r: IntArray) {
        super.onRequestPermissionsResult(c, p, r); refresh(); maybeRunSetup()
    }

    // --- Setup walkthrough ---

    /** What's still missing, in the order the walkthrough asks for it. */
    private enum class SetupStep { MIC, ACCESSIBILITY, API_KEY, DONE }

    private fun nextSetupStep(): SetupStep {
        val useLocal = prefs().getBoolean("use_local", false)
        val usePostProcessing = prefs().getBoolean("use_post_processing", false)
        val hasKey = !prefs().getString("api_key", "").isNullOrBlank()
        // The Play build's free minutes need no key; cleanup (post-processing) still does.
        val canTranscribe = hasKey || FreeMinutes.available || Access.code(this) != null
        return when {
            !hasPerm(Manifest.permission.RECORD_AUDIO) -> SetupStep.MIC
            WhisperAccessibilityService.instance == null -> SetupStep.ACCESSIBILITY
            (!useLocal && !canTranscribe) || (usePostProcessing && !hasKey) -> SetupStep.API_KEY
            else -> SetupStep.DONE
        }
    }

    /**
     * Shows the next setup step as a dialog. Runs every time the app comes back to the
     * front, so after the person turns something on in Android settings and returns,
     * the next step appears on its own. "Later" stops it until the app is reopened
     * or the Status row is tapped.
     */
    private fun maybeRunSetup() {
        if (isFinishing || setupSnoozed) return
        val step = nextSetupStep()
        // A dialog for this same step is already up: leave it. If the person finished that
        // step some other way (say, turned accessibility on by hand), swap in the next one.
        if (setupDialog?.isShowing == true) {
            if (step == setupDialogStep) return
            setupDialog?.dismiss()
        }
        setupDialogStep = step
        if (step == SetupStep.DONE) {
            if (setupWasIncomplete) {
                setupWasIncomplete = false
                Toast.makeText(this, "Setup complete. Tap the floating dot in any app to dictate.", Toast.LENGTH_LONG).show()
            }
            return
        }
        setupWasIncomplete = true
        when (step) {
            SetupStep.MIC -> showMicStep()
            SetupStep.ACCESSIBILITY -> showAccessibilityStep()
            SetupStep.API_KEY -> promptApiKey(fromSetup = true)
            SetupStep.DONE -> Unit
        }
    }

    private fun setupBuilder(stepNumber: Int, title: String) =
        android.app.AlertDialog.Builder(this)
            .setTitle("Step $stepNumber of 2: $title")
            .setCancelable(false)

    /**
     * Microphone: asks with Android's own prompt the moment the app opens, with no
     * dialog of ours first. After a "Don't allow", a dialog offers to ask again, or
     * sends the person to App info once Android refuses to show its prompt.
     */
    private fun showMicStep() {
        if (!audioAsked) {
            audioAsked = true
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        // Denied this session. Android shows its own prompt again only if it still allows asking.
        val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO)
        setupDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Microphone needed")
            .setMessage(
                if (canAskAgain) "Word for Word needs the microphone to record what you say. Tap Ask again and choose \"While using the app.\""
                else "Word for Word needs the microphone to record what you say. Android won't ask again, so tap Open App info, tap Permissions, tap Microphone, and choose \"Allow only while using the app.\"")
            .setCancelable(false)
            .setPositiveButton(if (canAskAgain) "Ask again" else "Open App info") { _, _ ->
                if (canAskAgain) ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1)
                else openAppInfo()
            }
            .setNegativeButton("Later") { _, _ -> setupSnoozed = true }
            .show()
    }

    /**
     * Accessibility, in the order Android forces on sideloaded apps:
     *   1. Accessibility settings: try to turn it on (Android blocks it as a "restricted setting").
     *   2. App info: three-dot menu, Allow restricted settings.
     *   3. Accessibility settings again: turn it on for real.
     * The phase is saved, so each return to the app shows the next part. If the
     * service turns on at any point (some phones never block it), the walkthrough moves on.
     */
    private fun showAccessibilityStep() {
        // Google Play requires this disclosure, and a clear yes, before sending anyone to turn the service on.
        if (!prefs().getBoolean("acc_disclosure_agreed", false)) { showAccessibilityDisclosure(); return }
        // Isaac (2026-11-17): Android doesn't block apps installed from Google Play, so the Play build
        // skips the restricted-settings detour and goes straight to the switch.
        if (BuildConfig.FLAVOR == "play") {
            setupDialog = setupBuilder(1, "Accessibility")
                .setMessage("Tap Word for Word, then turn it on.")
                .setPositiveButton("Open Accessibility") { _, _ -> openAccessibilitySettings() }
                .setNegativeButton("Later") { _, _ -> setupSnoozed = true }
                .show()
            return
        }
        val phase = prefs().getInt("acc_setup_phase", 0)
        val b = setupBuilder(1, "Accessibility (part ${phase + 1} of 3)")
        when (phase) {
            0 -> b.setMessage("Tap Word for Word. Android will block it. Tap Close and come back.")
                .setPositiveButton("Open Accessibility") { _, _ ->
                    setAccPhase(1); openAccessibilitySettings()
                    // Shows over Settings. Android blocks reminders from a background app with notifications off,
                    // so this is the only one.
                    Toast.makeText(this, "When Android blocks it, tap Close and come back", Toast.LENGTH_LONG).show()
                }
                .setNegativeButton("Later") { _, _ -> setupSnoozed = true }
            // If Android didn't block it, the service is on and the walkthrough has moved on.
            1 -> b.setMessage("Tap ⋮ at the top right, then Allow restricted settings. Then come back.")
                .setPositiveButton("Open App info") { _, _ ->
                    setAccPhase(2); openAppInfo()
                    Toast.makeText(this, "Tap ⋮, then Allow restricted settings. Then come back", Toast.LENGTH_LONG).show()
                }
            else -> b.setMessage("Last part. Turn on Word for Word.")
                .setPositiveButton("Open Accessibility") { _, _ -> openAccessibilitySettings() }
                // In case it's still blocked: back to Allow restricted settings.
                .setNeutralButton("App info") { _, _ -> openAppInfo() }
                .setNegativeButton("Later") { _, _ -> setupSnoozed = true }
        }
        setupDialog = b.show()
    }

    /**
     * The phone maker's battery and auto-start settings, so Android doesn't stop the service
     * (see [BackgroundSettings]). Each step opens its settings screen.
     */
    private fun showKeepRunning() {
        val steps = BackgroundSettings.steps(BackgroundSettings.vendor(), packageName)
        val items = steps.mapIndexed { i, step ->
            val done = step.status(this) == BackgroundSettings.Status.DONE
            "${i + 1}. ${step.title}\n" + (if (done) "✓ Done" else step.howTo)
        }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Keep running")
            .setItems(items) { _, which -> BackgroundSettings.open(this, steps[which]) }
            .setNegativeButton("Close", null)
            .show()
    }

    // --- Free minutes and the paid plan (Play build) ---

    private fun onPlanTap() {
        val done: (String?) -> Unit = { message ->
            runOnUiThread {
                if (message != null && message != Billing.CANCELED && !isFinishing) {
                    android.app.AlertDialog.Builder(this).setMessage(message).setPositiveButton("OK", null).show()
                }
                loadFreeMinutes()
                refresh()
            }
        }
        if (!FreeMinutes.subscribed(this)) { Billing.subscribe(this, done); return }
        android.app.AlertDialog.Builder(this)
            .setTitle("Subscription")
            .setItems(arrayOf("Add 4 hours for \$1", "Manage subscription")) { _, which ->
                if (which == 0) Billing.buyHours(this, done) else Billing.manage(this)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /** Shows how a code from a tapped link went, then updates the screen. */
    private val accessDone: (Access.Answer) -> Unit = { answer ->
        runOnUiThread {
            if (!isFinishing) {
                android.app.AlertDialog.Builder(this)
                    .setMessage(answer.error ?: "Done. Your hours are ready to use.")
                    .setPositiveButton("OK", null).show()
                loadFreeMinutes()
                refresh()
            }
        }
    }

    /** A tapped access link (Access.LINK) opens this screen with the code. */
    private fun useAccessLink(intent: Intent?) {
        val code = Access.codeIn(intent?.data) ?: return
        intent?.data = null
        Access.useCode(this, code, accessDone)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        useAccessLink(intent)
    }

    private var freeMinutesText = "Optional. Without a key you get free minutes each month"
    private lateinit var givenRow: View
    private lateinit var givenRowTitle: TextView
    private lateinit var givenRowSub: TextView
    /** What the server last said about hours given by link and the subscription's hours, for the rows above. */
    private var lastUsage: FreeMinutes.Usage? = null

    /** Hours in plain words, rounded down to a tenth: "19.5", "20", "0". */
    private fun hours(seconds: Double): String {
        val tenths = Math.floor(Math.max(0.0, seconds) / 360).toLong()
        return if (tenths % 10 == 0L) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
    }

    /** Shows how many of this month's free minutes are used, under the API key row. */
    private fun loadFreeMinutes() {
        // With the person's own key too, while Yiddish can use the minutes and hours: it also updates
        // the Subscribe row, which kept saying "Subscribed" after a subscription ended (2026-11-25).
        if (!FreeMinutes.inUse(this) && !YiddishServer.available(this)) return
        FreeMinutes.usage(this) { usage ->
            if (usage == null) return@usage
            runOnUiThread {
                val used = Math.ceil(usage.usedSeconds / 60).toInt().coerceAtMost((usage.freeSeconds / 60).toInt())
                val free = (usage.freeSeconds / 60).toInt()
                freeMinutesText = "Optional. Without a key: $used of $free free minutes used this month"
                lastUsage = usage
                if (!isFinishing) refresh()
            }
        }
    }

    // --- In-app updates ---

    private fun currentVersion(): String = packageManager.getPackageInfo(packageName, 0).versionName ?: "0"

    private fun checkForUpdate() {
        if (!BuildConfig.UPDATES || updateChecking) return
        updateChecking = true
        val current = currentVersion()
        Thread {
            val release = Updater.checkForUpdate(current)
            runOnUiThread { updateChecking = false }
            if (release == null) return@Thread
            runOnUiThread {
                update = release
                (updateRow.getChildAt(0) as? LinearLayout)?.let { texts ->
                    (texts.getChildAt(0) as? TextView)?.text = "Update to ${release.version}"
                }
                updateRowSub.text = "Tap to download"
                updateRow.visibility = View.VISIBLE
            }
        }.start()
    }

    private fun onUpdateTapped() {
        val release = update ?: return
        updateAction.onTap(release)
    }

    private fun exportSettings(uri: android.net.Uri) {
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(SettingsBackup.export(prefs().all).toByteArray()) }
            Toast.makeText(this, "Settings saved. The file includes your API key, so keep it private.", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't save the settings file.", Toast.LENGTH_LONG).show()
        }
    }

    private fun importSettings(uri: android.net.Uri) {
        val values = try {
            contentResolver.openInputStream(uri)?.use { SettingsBackup.parse(it.readBytes().toString(Charsets.UTF_8)) }
        } catch (e: Exception) {
            null
        }
        if (values == null) {
            Toast.makeText(this, "That isn't a Word for Word settings file.", Toast.LENGTH_LONG).show()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Import settings?")
            .setMessage("This replaces all your current settings, including your API key.")
            .setPositiveButton("Import") { _, _ ->
                // Agreements, the device token and the Yiddish install id stay this phone's own (SettingsBackup.THIS_PHONE).
                SettingsBackup.apply(prefs(), values)
                WhisperAccessibilityService.instance?.applyShortcutSettings()
                refresh()
                Toast.makeText(this, "Settings imported", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startHistoryExport() {
        if (historyExportJob != null) { showHistoryExportProgress(); return }
        if (HistoryStore.all(this).isEmpty()) {
            Toast.makeText(this, "There is no history to export", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            exportHistoryLauncher.launch(HistoryExport.fileName())
        } catch (ex: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "This phone has no app for choosing where to save files", Toast.LENGTH_LONG).show()
        }
    }

    /** Writes History into the ZIP file at [uri] on a background thread. */
    private fun runHistoryExport(uri: android.net.Uri) {
        if (historyExportJob != null) return
        val app = applicationContext
        // What History holds right now; entries added while it runs go into the next export.
        val entries = HistoryStore.all(app)
        val running = HistoryExportJob(uri, entries.size)
        historyExportJob = running
        showHistoryExportProgress()
        Thread({
            val outcome: Pair<String, String> = try {
                val counts = app.contentResolver.openOutputStream(uri)?.use { raw ->
                    java.io.BufferedOutputStream(raw, 256 * 1024).let { out ->
                        HistoryExport.write(entries, HistoryExport.opener(HistoryStore.audioDir(app)), out,
                            cancelled = { running.cancel.get() }, progress = { running.done.set(it) },
                            copied = { running.bytes.set(it) })
                            .also { out.flush() }
                    }
                } ?: throw java.io.IOException("The chosen place can't be written to")
                "History exported" to historyExportSummary(counts)
            } catch (c: HistoryExport.Cancelled) {
                "Export stopped" to (if (removePartialExport(app, uri)) "No file was saved."
                    else "The unfinished ZIP file couldn't be removed; delete it where you saved it.")
            } catch (ex: Throwable) {
                android.util.Log.w("PhoneWhisper", "History export failed", ex)
                "Export failed" to ("The ZIP file couldn't be written" + (ex.message?.let { ": $it" } ?: "") + ". " +
                    (if (removePartialExport(app, uri)) "No file was saved." else "Delete the unfinished file where you saved it.") +
                    " Your history is unchanged.")
            }
            // Not [historyExportTicker]: hiding the progress box clears that one's queue.
            Handler(Looper.getMainLooper()).post {
                historyExportJob = null
                val screen = historyExportFront
                if (screen != null && !screen.isFinishing) {
                    screen.hideHistoryExportProgress()
                    android.app.AlertDialog.Builder(screen).setTitle(outcome.first).setMessage(outcome.second)
                        .setPositiveButton("OK", null).show()
                } else {
                    Toast.makeText(app, outcome.first + ". " + outcome.second, Toast.LENGTH_LONG).show()
                }
            }
        }, "history-export").start()
    }

    private fun historyExportSummary(c: HistoryExport.Counts): String = buildString {
        append("${c.entries} ${if (c.entries == 1) "entry" else "entries"} saved in the ZIP file.\n")
        append("\n${c.withText} with text")
        if (c.notTyped > 0) append(", ${c.notTyped} not typed")
        append(".\n${c.audio} ${if (c.audio == 1) "recording" else "recordings"} included.")
        if (c.noAudio > 0) append("\n${c.noAudio} had no saved recording.")
        if (c.audioMissing > 0) append("\n${c.audioMissing} ${if (c.audioMissing == 1) "recording was" else "recordings were"} no longer on the phone.")
        append("\n\nindex.csv and index.json in the file list every entry with its time and text.")
    }

    /** Deletes the unfinished file at [uri]; true when it is gone. */
    private fun removePartialExport(app: android.content.Context, uri: android.net.Uri): Boolean = try {
        android.provider.DocumentsContract.deleteDocument(app.contentResolver, uri)
    } catch (_: Exception) { false }

    private fun showHistoryExportProgress() {
        val running = historyExportJob ?: return
        if (historyExportDialog == null) {
            historyExportDialog = android.app.AlertDialog.Builder(this)
                .setTitle("Exporting history")
                .setMessage("Starting…")
                .setCancelable(false)
                .setNegativeButton("Cancel", null)
                .show().apply {
                    getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                        running.cancel.set(true)
                        setMessage("Stopping…")
                    }
                }
        }
        val tick = object : Runnable {
            override fun run() {
                val d = historyExportDialog ?: return
                val now = historyExportJob ?: return
                if (!now.cancel.get()) d.setMessage("${now.done.get()} of ${now.total} entries, " +
                    "${now.bytes.get() / 1_000_000} MB of recordings")
                historyExportTicker.postDelayed(this, 250)
            }
        }
        historyExportTicker.removeCallbacksAndMessages(null)
        tick.run()
    }

    private fun hideHistoryExportProgress() {
        historyExportTicker.removeCallbacksAndMessages(null)
        historyExportDialog?.dismiss()
        historyExportDialog = null
    }

    private fun setAccPhase(phase: Int) = prefs().edit().putInt("acc_setup_phase", phase).apply()

    /**
     * The "prominent disclosure" Google Play requires for apps that use the accessibility
     * service: what the app can see, what it does with it, and an explicit Agree button.
     */
    private fun showAccessibilityDisclosure() {
        setupDialog = setupBuilder(1, "Accessibility")
            .setMessage(
                "Word for Word uses Accessibility to show the mic button and type your words into the text box you're in. " +
                // Google Play requires this text to say exactly what is read and where it goes.
                // Isaac (2026-11-17): edits to a Yiddish take are no longer followed or sent anywhere.
                "It reads only that text box, to put your words at the cursor, and never saves or shares what's in it. " +
                "If you turn on the keyboard shortcut, it also watches for that key press. " +
                "It does not collect other screen content.")
            .setPositiveButton("Agree") { _, _ ->
                prefs().edit().putBoolean("acc_disclosure_agreed", true).apply()
                showAccessibilityStep()
            }
            .setNegativeButton("No thanks") { _, _ -> setupSnoozed = true }
            .show()
    }

    /**
     * Opens Android's accessibility list with Word for Word highlighted. (Jumping straight
     * to the app's own page needs a permission only system apps get, so the list is as close as
     * a regular app can go.)
     */
    private fun openAccessibilitySettings() {
        val key = android.content.ComponentName(this, WhisperAccessibilityService::class.java).flattenToString()
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .putExtra(":settings:fragment_args_key", key)
            .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", key) })
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't open Accessibility settings. Open Settings, then Accessibility.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openAppInfo() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            android.net.Uri.fromParts("package", packageName, null)))
    }

    // --- Model Rows ---

    private fun buildModelRow(model: Model): View {
        val radio = MaterialRadioButton(this).apply {
            isClickable = false
            buttonTintList = ColorStateList.valueOf(attrColor(com.google.android.material.R.attr.colorPrimary))
        }
        val dlBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
            text = "↓"
            textSize = 18f
            setTextColor(attrColor(com.google.android.material.R.attr.colorPrimary))
        }
        
        val progress = LinearProgressIndicator(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, dp(4)).apply {
                topMargin = dp(8)
            }
        }

        val rightContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(dlBtn)
            addView(radio)
        }

        val row = settingsRow(
            if (model.recommended) model.name else model.name,
            "${model.quality} · ${model.sizeMb} MB",
            rightContainer
        ) {
            onModelAction(model)
        }
        
        val textContainer = row.getChildAt(0) as LinearLayout
        textContainer.addView(progress)
        
        modelRows[model.archive] = ModelRowViews(
            radio, progress, textContainer.findViewWithTag("subtitle"), dlBtn
        )
        refreshCard(model)
        
        return row
    }

    private fun onModelAction(model: Model) {
        val views = modelRows[model.archive] ?: return

        if (ModelDownloader.isInstalled(this, model)) {
            selectModel(model.archive)
            return
        }

        views.dlBtn.isEnabled = false
        views.progress.visibility = View.VISIBLE
        views.progress.isIndeterminate = false
        views.subtitle.text = "Starting download..."

        ModelDownloader.download(this, model) { state ->
            runOnUiThread {
                when (state) {
                    is DownloadState.Downloading -> {
                        views.progress.progress = (state.progress * 100).toInt()
                        views.subtitle.text = "Downloading: ${(state.progress * 100).toInt()}%"
                    }
                    is DownloadState.Extracting -> {
                        views.progress.isIndeterminate = true
                        views.subtitle.text = "Extracting..."
                    }
                    is DownloadState.Done -> {
                        views.progress.visibility = View.GONE
                        selectModel(model.archive)
                        toast("${model.name} ready!")
                    }
                    is DownloadState.Error -> {
                        views.progress.visibility = View.GONE
                        views.subtitle.text = "Error: ${state.message}"
                        views.dlBtn.isEnabled = true
                    }
                }
            }
        }
    }

    private fun selectModel(archive: String) {
        prefs().edit().putString("model_name", archive).apply()
        WhisperAccessibilityService.instance?.reloadModel()
        refreshAllCards(); refresh()
    }

    private fun refreshCard(model: Model) {
        val views = modelRows[model.archive] ?: return
        val active = prefs().getString("model_name", "") == model.archive
        val installed = ModelDownloader.isInstalled(this, model)
        
        views.radio.isChecked = active
        views.radio.visibility = if (installed) View.VISIBLE else View.GONE
        views.dlBtn.visibility = if (installed) View.GONE else View.VISIBLE
        
        if (views.progress.visibility == View.GONE) {
            views.subtitle.text = "${model.quality} · ${model.sizeMb} MB"
        }
    }

    private fun refreshAllCards() = MODEL_CATALOG.forEach { refreshCard(it) }

    // --- Prompt Rows ---

    private fun buildPromptRow(preset: PromptPreset): View {
        val radio = MaterialRadioButton(this).apply {
            isClickable = false
            buttonTintList = ColorStateList.valueOf(attrColor(com.google.android.material.R.attr.colorPrimary))
        }

        val row = settingsRow(preset.title, preset.subtitle, radio) {
            selectPrompt(preset.key)
        }

        promptRows[preset.key] = PromptRowViews(radio, row.findViewWithTag("subtitle"))
        refreshPromptRow(preset)
        return row
    }

    private fun selectPrompt(key: String) {
        val prompt = when (key) {
            "custom" -> customPrompt()
            else -> promptPresets().firstOrNull { it.key == key }?.prompt
        } ?: return
        prefs().edit().putString("post_processing_prompt", prompt).apply()
        refreshPromptRows(); refresh()
    }

    private fun refreshPromptRow(preset: PromptPreset) {
        val views = promptRows[preset.key] ?: return
        val current = currentPrompt()
        val active = when (preset.key) {
            "custom" -> current != PostProcessor.DEV_PROMPT && current != PostProcessor.SIMPLE_PROMPT
            else -> current == preset.prompt
        }
        views.radio.isChecked = active
        views.subtitle.text = if (preset.key == "custom") customPromptSummary() else preset.subtitle
    }

    private fun refreshPromptRows() = promptPresets().forEach { refreshPromptRow(it) }

    // --- State Updates ---

    private fun refresh() {
        val audio = hasPerm(Manifest.permission.RECORD_AUDIO)
        val acc = WhisperAccessibilityService.instance != null
        val useLocal = prefs().getBoolean("use_local", false)
        val usePostProcessing = prefs().getBoolean("use_post_processing", false)
        val hasKey = !prefs().getString("api_key", "").isNullOrBlank()
        val hasModel = LocalTranscriber.availableModels(this).isNotEmpty()

        audioRowSub.text = if (audio) "Granted" else "Tap to grant permission"
        accRowSub.text = if (acc) "Enabled" else "Tap to enable in settings"
        val keepSteps = BackgroundSettings.steps(BackgroundSettings.vendor(), packageName)
        val keepDone = keepSteps.all { it.status(this) == BackgroundSettings.Status.DONE }
        keepRunningRowSub.text = if (keepDone) "Done" else "Battery settings so Android doesn't turn off the mic button"
        // The main page names only what still needs doing.
        permissionsRowSub.text = listOfNotNull(
            "Audio permission".takeIf { !audio }, "Accessibility service".takeIf { !acc }, "Keep running".takeIf { !keepDone }
        ).let { if (it.isEmpty()) "" else "Not done: " + it.joinToString(", ") }

        modelContainer.visibility = if (useLocal) View.VISIBLE else View.GONE
        // With free minutes, Word for Word picks the model, so there's nothing to choose.
        cloudModelRow.visibility = if (useLocal || FreeMinutes.inUse(this)) View.GONE else View.VISIBLE
        verbatimRow.visibility = if (useLocal) View.GONE else View.VISIBLE
        val cloudModel = currentModel()
        cloudModelRowSub.text = TranscriberClient.summaryFor(cloudModel)
        // Only models that accept a language show the row.
        val modelLanguages = TranscriberClient.languagesFor(cloudModel)
        languageRow.visibility = if (useLocal) View.GONE else View.VISIBLE
        val language = prefs().getString("language", "auto") ?: "auto"
        speakersRow.visibility = if (!useLocal && YiddishServer.enabled(prefs())) View.VISIBLE else View.GONE
        webAccountRow.visibility = speakersRow.visibility
        webAccountRow.findViewWithTag<TextView>("subtitle").text = WebAccount.email(this)
            ?.let { "Signed in as $it. Your Yiddish texts are saved to your history there" }
            ?: "Sign in with Google to keep your Yiddish texts in your history there"
        languageRowSub.text = when {
            language == "yi" && YiddishServer.available(this) -> "Yiddish: hold the mic button for Yiddish. A quick tap stays Auto"
            language in modelLanguages -> TranscriberClient.LANGUAGES[language]
            language == "auto" -> "Auto: the model guesses"
            else -> "Auto: no ${TranscriberClient.LANGUAGES[language]} on this model"
        }
        promptContainer.visibility = if (usePostProcessing) View.VISIBLE else View.GONE
        promptRow.visibility = if (usePostProcessing) View.VISIBLE else View.GONE

        val apiKey = prefs().getString("api_key", "") ?: ""
        if (Billing.available) {
            val subscribed = FreeMinutes.subscribed(this)
            val out = FreeMinutes.out(this)
            val plan = lastUsage?.plan?.takeIf { subscribed }
            val given = lastUsage?.given?.takeIf { Access.code(this) != null }
            planRowTitle.text = if (subscribed) "Subscribed" else "Subscribe"
            planRowSub.text = when {
                plan != null -> "${hours(plan.seconds - plan.usedSeconds)} of ${hours(plan.seconds)} hours left this month" +
                    (if (plan.extraSeconds > 0) ", plus ${hours(plan.extraSeconds)} extra hours" else "") +
                    ". Tap to add 4 hours for \$1"
                given != null && !subscribed -> "10 hours of dictation a month for \$3"
                subscribed && out -> "This month's hours are used. Tap to add 4 hours for \$1"
                subscribed -> "Tap to add 4 hours for \$1, or manage the subscription"
                out -> "This month's free minutes are used. 10 hours a month for \$3"
                else -> "10 hours of dictation a month for \$3"
            }
        }
        val given = lastUsage?.given?.takeIf { Access.code(this) != null }
        givenRow.visibility = if (given != null) View.VISIBLE else View.GONE
        if (given != null) {
            givenRowTitle.text = if (given.who.isNotBlank()) "Hours from ${given.who}" else "Your hours"
            givenRowSub.text = given.seconds?.let { "${hours(it - given.usedSeconds)} of ${hours(it)} hours left this month" }
                ?: "Unlimited"
        }
        keyRowSub.text = if (apiKey.isBlank() && (Access.code(this) != null ||
                                FreeMinutes.available && FreeMinutes.subscribed(this))) "Optional"
                         else if (apiKey.isBlank() && FreeMinutes.available) freeMinutesText
                         else if (apiKey.isBlank()) "Tap to set" 
                         else if (apiKey.length > 7) "${apiKey.take(6)}...${apiKey.takeLast(4)}" 
                         else "Set"

        val elevenKey = prefs().getString(WhisperAccessibilityService.PREF_ELEVENLABS_KEY, "") ?: ""
        elevenRowSub.text = "For ElevenLabs Live" +
            (if (elevenKey.length > 7) " · ${elevenKey.take(6)}...${elevenKey.takeLast(4)}" else if (elevenKey.isNotBlank()) " · Set" else "")

        val prompt = currentPrompt()
        promptRowSub.text = prompt

        val cur = prefs().getString("model_name", "") ?: ""
        if (cur.isBlank() || !File(filesDir, "models/$cur").exists()) {
            MODEL_CATALOG.firstOrNull { ModelDownloader.isInstalled(this, it) }
                ?.let { selectModel(it.archive) }
        }

        // Ready logic
        val localReady = useLocal && hasModel
        val cloudReady = !useLocal && (hasKey || FreeMinutes.available || Access.code(this) != null)
        val postReady = !usePostProcessing || hasKey
        val ready = audio && acc && (localReady || cloudReady) && postReady

        val shortcutOn = Shortcut.enabled(prefs())
        statusSubtitle.text = "Setup required. Tap here to continue"
        statusRow.visibility = if (ready) View.GONE else View.VISIBLE
        
        vibrateSwitch.isChecked = prefs().getBoolean("vibrate", true)
        analyticsSwitch.isChecked = Analytics.enabled(this)
        val cursorOn = prefs().getBoolean(WhisperAccessibilityService.PREF_SHOW_WITH_CURSOR, true)
        val hiddenApps = prefs().getStringSet(WhisperAccessibilityService.PREF_CURSOR_HIDDEN_APPS, emptySet())!!
        cursorSwitch.isChecked = cursorOn
        // With the keyboard shortcut on, the button shows only while you talk, so neither applies.
        hiddenAppsRow.visibility = if (cursorOn && !shortcutOn && hiddenApps.isNotEmpty()) View.VISIBLE else View.GONE
        hiddenAppsRowSub.text = hiddenApps.map { appLabel(it) }.sorted().joinToString(", ") + ". Tap to change"

        shortcutSwitch.isChecked = shortcutOn
        shortcutRowSub.text = if (shortcutOn) "On. The mic button shows only while you talk" else "Off"
        shortcutKeysRow.visibility = if (shortcutOn) View.VISIBLE else View.GONE
        shortcutHoldRow.visibility = if (shortcutOn) View.VISIBLE else View.GONE
        shortcutKeysRowSub.text = Shortcut.describe(Shortcut.keys(prefs()))
        shortcutYiddishRow.visibility = if (shortcutOn && YiddishServer.enabled(prefs())) View.VISIBLE else View.GONE
        shortcutYiddishRowSub.text = Shortcut.yiddishKeys(prefs()).let { if (it.isEmpty()) "Tap to set" else Shortcut.describe(it) }
        shortcutHoldRowSub.text = Shortcut.describeHold(Shortcut.holdMs(prefs()))
        val oneKey = Shortcut.keys(prefs()).size == 1
        val block = prefs().getBoolean("shortcut_block_key", false)
        shortcutBlockRow.visibility = if (shortcutOn && oneKey) View.VISIBLE else View.GONE
        shortcutBlockSwitch.isChecked = block
        shortcutBlockRowSub.text = if (block) "On: the key only starts and stops talking"
                                   else "Off: the key also does its normal job"

        refreshAllCards()
        refreshPromptRows()
    }

    private fun appLabel(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg
    }

    /** Lists the apps where the button was dropped on the X; unticking one brings the button back there. */
    private fun pickHiddenApps() {
        val key = WhisperAccessibilityService.PREF_CURSOR_HIDDEN_APPS
        val apps = prefs().getStringSet(key, emptySet())!!.sortedBy { appLabel(it).lowercase() }
        if (apps.isEmpty()) return
        val keep = BooleanArray(apps.size) { true }
        android.app.AlertDialog.Builder(this)
            .setTitle("Only with the keyboard open in")
            .setMultiChoiceItems(apps.map { appLabel(it) }.toTypedArray(), keep) { _, i, checked -> keep[i] = checked }
            .setPositiveButton("Save") { _, _ ->
                prefs().edit().putStringSet(key, apps.filterIndexed { i, _ -> keep[i] }.toSet()).apply()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // --- Keyboard shortcut ---

    private fun setShortcutEnabled(on: Boolean) {
        prefs().edit().putBoolean("shortcut_enabled", on).apply()
        WhisperAccessibilityService.instance?.applyShortcutSettings()
        refresh()
    }

    /**
     * Listens for the key or keys you press and offers to save them. While it listens,
     * every key press goes to this dialog; once it has caught a shortcut, the keys move
     * between the buttons normally again.
     */
    private fun captureShortcut(onSaved: (() -> Unit)?, prefKey: String = "shortcut_keys") {
        val ask = "Press the key or keys you want to use, then let go. " +
            "The keys keep working as usual."
        val held = mutableSetOf<Int>()
        val pressed = mutableSetOf<Int>()
        var caught: Set<Int>? = null
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Set shortcut")
            .setMessage(ask)
            .setPositiveButton("Save", null)
            .setNeutralButton("Try again", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnKeyListener { _, code, ev ->
            if (caught != null) return@setOnKeyListener false
            when (ev.action) {
                android.view.KeyEvent.ACTION_DOWN -> if (ev.repeatCount == 0) { held += code; pressed += code }
                android.view.KeyEvent.ACTION_UP -> {
                    held -= code
                    if (held.isEmpty() && pressed.isNotEmpty()) {
                        caught = pressed.toSet()
                        dialog.setMessage("Shortcut: ${Shortcut.describe(pressed)}")
                        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).apply { isEnabled = true; requestFocus() }
                    }
                }
            }
            true
        }
        dialog.setOnDismissListener { WhisperAccessibilityService.capturingShortcut = false }
        WhisperAccessibilityService.capturingShortcut = true
        dialog.show()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).apply {
            isEnabled = false
            setOnClickListener {
                val keys = caught ?: return@setOnClickListener
                prefs().edit().putString(prefKey, Shortcut.encode(keys)).apply()
                dialog.dismiss()
                WhisperAccessibilityService.instance?.applyShortcutSettings()
                refresh()
                onSaved?.invoke()
            }
        }
        dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            caught = null; held.clear(); pressed.clear()
            dialog.setMessage(ask)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).isEnabled = false
        }
    }

    private fun pickHoldTime() {
        val presets = listOf(0L, 500L, 1000L)
        val names = (presets.map { Shortcut.describeHold(it) } + "Custom").toTypedArray()
        val current = presets.indexOf(Shortcut.holdMs(prefs())).let { if (it < 0) presets.size else it }
        android.app.AlertDialog.Builder(this)
            .setTitle("How long to press")
            .setSingleChoiceItems(names, current) { d, which ->
                d.dismiss()
                if (which < presets.size) saveHoldTime(presets[which]) else promptCustomHoldTime()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptCustomHoldTime() {
        val input = EditText(this).apply {
            hint = "Seconds, for example 1.5"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(Shortcut.formatSeconds(Shortcut.holdMs(prefs())))
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("How long to press")
            .setView(input.apply { setPadding(dp(24), dp(8), dp(24), dp(8)) })
            .setPositiveButton("Save") { _, _ ->
                val seconds = input.text.toString().trim().toDoubleOrNull()
                if (seconds == null || seconds < 0) toast("Type a number of seconds, like 1.5")
                else saveHoldTime((seconds * 1000).toLong())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveHoldTime(ms: Long) {
        prefs().edit().putLong("shortcut_hold_ms", ms).apply()
        WhisperAccessibilityService.instance?.applyShortcutSettings()
        refresh()
    }

    private fun promptApiKey(fromSetup: Boolean = false) {
        val input = EditText(this).apply {
            hint = "sk-or-v1-..."
            isSingleLine = true
            setText(prefs().getString("api_key", ""))
        }
        val builder = if (fromSetup) setupBuilder(2, "OpenRouter API key")
                      else android.app.AlertDialog.Builder(this).setTitle("OpenRouter API Key")
        val dialog = builder
            .setMessage("Paste your OpenRouter API key. It starts with sk-or-v1. Don't have one? Tap Get a key.")
            .setView(input.apply { setPadding(dp(24), dp(8), dp(24), dp(8)) })
            .setPositiveButton("Save") { _, _ ->
                val key = input.text.toString().trim()
                prefs().edit().putString("api_key", key).apply()
                refresh()
                if (key.isNotEmpty()) verifyKey(key)
                if (fromSetup) maybeRunSetup()
            }
            .setNeutralButton("Get a key") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://openrouter.ai/keys")))
            }
            .setNegativeButton(if (fromSetup) "Later" else "Cancel") { _, _ ->
                if (fromSetup) setupSnoozed = true
            }
            .show()
        if (fromSetup) setupDialog = dialog
    }

    private fun promptElevenLabsKey() {
        val input = EditText(this).apply {
            isSingleLine = true
            setText(prefs().getString(WhisperAccessibilityService.PREF_ELEVENLABS_KEY, ""))
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("ElevenLabs API Key")
            .setMessage("With your own ElevenLabs key, Live transcription uses ElevenLabs' Scribe v3 Live.")
            .setView(input.apply { setPadding(dp(24), dp(8), dp(24), dp(8)) })
            .setPositiveButton("Save") { _, _ ->
                prefs().edit().putString(WhisperAccessibilityService.PREF_ELEVENLABS_KEY, input.text.toString().trim()).apply()
                refresh()
            }
            .setNeutralButton("Get a key") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://elevenlabs.io/app/settings/api-keys")))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Asks OpenRouter whether the saved key works, and says so either way. */
    private fun verifyKey(key: String) {
        keyRowSub.text = "Checking key..."
        TranscriberClient.checkKey(key) { problem ->
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                refresh()
                if (problem == null) {
                    Toast.makeText(this, "Key works. OpenRouter accepted it.", Toast.LENGTH_SHORT).show()
                } else {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Key problem")
                        .setMessage(problem)
                        .setPositiveButton("Fix key") { _, _ -> promptApiKey() }
                        .setNegativeButton("Close", null)
                        .show()
                }
            }
        }
    }

    /**
     * Model picker: each row shows the name, company, and price, plus an (i) button
     * for the details. The last row takes any OpenRouter model ID you paste.
     */
    private fun pickCloudModel() {
        val current = prefs().getString("cloud_model", TranscriberClient.DEFAULT_MODEL) ?: TranscriberClient.DEFAULT_MODEL
        val isCustom = TranscriberClient.CLOUD_MODELS.none { it.id == current }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        var dialog: android.app.AlertDialog? = null

        fun row(title: String, subtitle: String, selected: Boolean, info: String?,
                onDelete: (() -> Unit)? = null, onPick: () -> Unit): View {
            val radio = MaterialRadioButton(this).apply {
                isChecked = selected
                isClickable = false
                buttonTintList = ColorStateList.valueOf(attrColor(com.google.android.material.R.attr.colorPrimary))
            }
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@MainActivity).apply { text = title; textSize = 16f })
                addView(TextView(this@MainActivity).apply {
                    text = subtitle; textSize = 13f
                    setTextColor(attrColor(android.R.attr.textColorSecondary))
                })
            }
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(8), dp(10))
                isClickable = true
                isFocusable = true
                background = selectableBackground()
                setOnClickListener { onPick() }
                addView(radio)
                addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                if (info != null) {
                    addView(TextView(this@MainActivity).apply {
                        text = "ⓘ"
                        textSize = 22f
                        gravity = Gravity.CENTER
                        setTextColor(attrColor(com.google.android.material.R.attr.colorPrimary))
                        setPadding(dp(12), dp(4), dp(12), dp(4))
                        isClickable = true
                        isFocusable = true
                        background = selectableBackground()
                        contentDescription = "About $title"
                        setOnClickListener {
                            android.app.AlertDialog.Builder(this@MainActivity)
                                .setTitle(title)
                                .setMessage(info)
                                .setPositiveButton("OK", null)
                                .show()
                        }
                    })
                }
                if (onDelete != null) {
                    addView(TextView(this@MainActivity).apply {
                        text = "✕"
                        textSize = 18f
                        gravity = Gravity.CENTER
                        setTextColor(attrColor(android.R.attr.textColorSecondary))
                        setPadding(dp(14), dp(4), dp(14), dp(4))
                        isClickable = true
                        isFocusable = true
                        background = selectableBackground()
                        contentDescription = "Delete $title"
                        setOnClickListener { onDelete() }
                    })
                }
            }
        }

        for (m in TranscriberClient.CLOUD_MODELS) {
            list.addView(row(m.title, m.price, m.id == current, m.details) {
                prefs().edit().putString("cloud_model", m.id).apply()
                dialog?.dismiss(); refresh()
            })
        }
        // A custom model chosen before saved models existed still shows up, and is kept.
        if (isCustom && current !in savedCustomModels()) setSavedCustomModels(savedCustomModels() + current)
        for (id in savedCustomModels().filter { s -> TranscriberClient.CLOUD_MODELS.none { it.id == s } }) {
            list.addView(row(id, "Custom model", id == current, null, onDelete = {
                setSavedCustomModels(savedCustomModels() - id)
                if (id == current) prefs().edit().putString("cloud_model", TranscriberClient.DEFAULT_MODEL).apply()
                dialog?.dismiss(); refresh(); pickCloudModel()
            }) {
                prefs().edit().putString("cloud_model", id).apply()
                dialog?.dismiss(); refresh()
            })
        }
        list.addView(row("Add custom model", "Paste any OpenRouter model ID", false,
            "Use any speech-to-text model on OpenRouter. Copy its ID from the model's OpenRouter page " +
            "(for example, deepgram/nova-3) and paste it here.\n\n" +
            "Verbatim mode sends a keep-everything setting to Microsoft, ElevenLabs, and AssemblyAI models. " +
            "Other models use their own default. In testing, Mistral and AssemblyAI kept \"um\" and \"uh\" anyway, " +
            "while Deepgram removed them no matter what.") {
            dialog?.dismiss(); promptCustomModel()
        })

        dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Cloud model")
            .setView(ScrollView(this).apply { addView(list) })
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Language picker: Auto plus the languages the chosen model accepts. */
    private fun pickLanguage() {
        val model = currentModel()
        // Yiddish is always offered where Yiddish takes go to the Yiddish model, whatever the cloud model.
        val keys = listOf("auto") + (TranscriberClient.languagesFor(model) + listOfNotNull("yi".takeIf { YiddishServer.available(this) })).distinct()
        val names = keys.map { if (it == "auto") "Auto" else TranscriberClient.LANGUAGES[it] }.toTypedArray()
        val current = keys.indexOf(prefs().getString("language", "auto")).coerceAtLeast(0)
        android.app.AlertDialog.Builder(this)
            .setTitle("Language")
            .setSingleChoiceItems(names, current) { d, which ->
                prefs().edit().putString("language", keys[which]).apply()
                WhisperAccessibilityService.instance?.applyShortcutSettings()
                d.dismiss(); refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The model recordings go to: the picked one, or the default with free minutes. */
    private fun currentModel(): String =
        if (FreeMinutes.inUse(this)) TranscriberClient.DEFAULT_MODEL
        else prefs().getString("cloud_model", TranscriberClient.DEFAULT_MODEL) ?: TranscriberClient.DEFAULT_MODEL

    /** Custom model IDs the user added, in the order they were added. */
    private fun savedCustomModels(): List<String> =
        (prefs().getString("custom_models", "") ?: "").split('\n').filter { it.isNotBlank() }

    private fun setSavedCustomModels(ids: List<String>) =
        prefs().edit().putString("custom_models", ids.distinct().joinToString("\n")).apply()

    private fun promptCustomModel() {
        val input = EditText(this).apply {
            hint = "provider/model-name"
            isSingleLine = true
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Add custom model")
            .setMessage("Paste the model's ID from OpenRouter, for example deepgram/nova-3.")
            .setView(input.apply { setPadding(dp(24), dp(8), dp(24), dp(8)) })
            .setPositiveButton("Save") { _, _ ->
                // Accept a pasted page link too: keep only the "provider/model" part.
                val id = input.text.toString().trim()
                    .removePrefix("https://").removePrefix("openrouter.ai/").trim('/')
                if (id.contains('/')) {
                    if (TranscriberClient.CLOUD_MODELS.none { it.id == id }) setSavedCustomModels(savedCustomModels() + id)
                    prefs().edit().putString("cloud_model", id).apply()
                    refresh()
                } else {
                    Toast.makeText(this, "That doesn't look like a model ID. It should look like provider/model-name.", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton("Browse models") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://openrouter.ai/collections/speech-to-text-models")))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun selectableBackground(): android.graphics.drawable.Drawable? {
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        return ContextCompat.getDrawable(this, tv.resourceId)
    }

    private fun promptPostProcessing() {
        val input = EditText(this).apply {
            hint = "Prompt"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            setText(currentPrompt())
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Edit current prompt")
            .setView(input.apply { setPadding(dp(24), dp(8), dp(24), dp(8)) })
            .setPositiveButton("Save") { _, _ ->
                val text = input.text.toString().trim()
                val finalPrompt = if (text.isBlank()) PostProcessor.DEFAULT_PROMPT else text
                prefs().edit()
                    .putString("custom_post_processing_prompt", finalPrompt)
                    .putString("post_processing_prompt", finalPrompt)
                    .apply()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // --- UI Helpers ---

    private fun settingsRow(title: String, subtitle: String, widget: View? = null, onClick: (() -> Unit)? = null): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(16))
            isClickable = onClick != null
            isFocusable = onClick != null
            if (onClick != null) {
                val outValue = TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                setBackgroundResource(outValue.resourceId)
                setOnClickListener { onClick() }
            }
        }

        val textContainer = vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(0, LP_WRAP, 1f)
        }
        
        textContainer.addView(TextView(this).apply {
            tag = "title"
            text = title
            textSize = 18f
            setTextColor(attrColor(android.R.attr.textColorPrimary))
        })
        
        textContainer.addView(TextView(this).apply {
            tag = "subtitle"
            text = subtitle
            textSize = 14f
            setTextColor(attrColor(android.R.attr.textColorSecondary))
            setPadding(0, dp(2), 0, 0)
            // Rows with nothing to say show only their name.
            visibility = if (subtitle.isEmpty()) View.GONE else View.VISIBLE
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) {
                    visibility = if (e.isNullOrEmpty()) View.GONE else View.VISIBLE
                }
            })
        })

        row.addView(textContainer)
        if (widget != null) row.addView(widget)

        return row
    }

    /** A settings page: a back arrow and its name on top, then its rows. */
    private fun page(title: String) = vertical(0, 0).apply {
        addView(BackBar.make(this@MainActivity, title) { openPage(mainPage) })
    }

    private fun openPage(page: LinearLayout) {
        scroll.removeAllViews()
        scroll.addView(page)
        scroll.scrollTo(0, 0)
        backToMain.isEnabled = page !== mainPage
    }

    private fun vertical(padH: Int, padV: Int = padH) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(padH, padV, padH, padV)
    }

    private fun currentPrompt() = prefs().getString("post_processing_prompt", PostProcessor.DEFAULT_PROMPT) ?: PostProcessor.DEFAULT_PROMPT
    private fun customPrompt() = prefs().getString("custom_post_processing_prompt", PostProcessor.DEFAULT_PROMPT) ?: PostProcessor.DEFAULT_PROMPT

    private fun customPromptSummary(): String {
        val prompt = customPrompt()
        return if (prompt == PostProcessor.DEFAULT_PROMPT) "Your edited prompt"
        else prompt.replace("\n", " ")
    }

    private data class PromptPreset(val key: String, val title: String, val subtitle: String, val prompt: String)

    private fun promptPresets() = listOf(
        PromptPreset(
            key = "dev",
            title = "Dev cleanup",
            subtitle = "Best for coding, CLI, and project names",
            prompt = PostProcessor.DEV_PROMPT
        ),
        PromptPreset(
            key = "simple",
            title = "Simple cleanup",
            subtitle = "Grammar, punctuation, and light cleanup",
            prompt = PostProcessor.SIMPLE_PROMPT
        ),
        PromptPreset(
            key = "custom",
            title = "Custom",
            subtitle = customPromptSummary(),
            prompt = customPrompt()
        )
    )

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
    private fun attrColor(attr: Int): Int {
        val ta = obtainStyledAttributes(intArrayOf(attr))
        val color = ta.getColor(0, 0)
        ta.recycle()
        return color
    }
    private fun prefs() = getSharedPreferences("phonewhisper", MODE_PRIVATE)
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val LP_MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        private const val LP_WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
        @Volatile private var historyExportJob: HistoryExportJob? = null
        /** The MainActivity screen in front, which shows the history export's result; null when none is. */
        private var historyExportFront: MainActivity? = null
    }
}
