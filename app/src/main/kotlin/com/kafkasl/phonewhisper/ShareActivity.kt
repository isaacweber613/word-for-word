package com.kafkasl.phonewhisper

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import java.io.File
import java.io.RandomAccessFile
import kotlin.concurrent.thread

/**
 * Isaac (2026-11-11): share an audio file (a voice note, a recording) to Word for Word from any
 * app. It is transcribed with the same model as dictation, copied to the clipboard and saved to
 * History. With Yiddish picked as the language it first asks if the file is Yiddish; yes sends it
 * to the Yiddish model on Isaac's PC like a Yiddish take, marked "app-share" there because the
 * voice in a shared file is often someone else's. A long file is sent in pieces of about 5
 * minutes, one after another (see [AudioSplitter]). Isaac (2026-11-17): a shared video works the
 * same way; only its sound is read.
 *
 * Isaac (2026-12-06): several files can be shared at once; they are transcribed in order and each
 * file starts a new paragraph. The screen goes behind the app he came from while it works, and
 * [ShareNotice] shows a timer counting up, how far along it is, and Stop. That needs notifications
 * on and the accessibility service running (it keeps the app's process awake; a plain background
 * app can be frozen). Otherwise the progress box stays up, now with the timer.
 */
class ShareActivity : AppCompatActivity() {
    private var dialog: android.app.Dialog? = null
    /** The label of the progress dialog while it is showing. */
    private var progress: TextView? = null
    /** The shared files, in the order they were picked; [fileIndex] is the one being transcribed. */
    private val files = ArrayList<Uri>()
    private var fileIndex = 0
    /** The text of each finished file, and how many files had no readable sound. */
    private val finished = mutableListOf<String>()
    private var skipped = 0
    /** The current file as 16 kHz mono PCM, kept in the app's cache until it's done. */
    @Volatile private var pcm: File? = null
    private val recordings = mutableListOf<File>()
    private var keepAudio = false
    /** How many bytes of [pcm] are transcribed, and the text of those pieces. */
    private var done = 0L
    private val texts = mutableListOf<String>()
    /** How many bytes of [pcm] are typed out, counting what the Yiddish model reports mid-piece. */
    private var at = 0L
    /** The rest of the files go to the Yiddish model. Turns off if the PC is off. */
    @Volatile private var yiddish = false
    /** The person answered a question (Yiddish or not) before transcribing started. */
    private var answered = false
    private var submitted: android.app.Dialog? = null
    private var model = ""
    /** Shown with the result, for example that the Yiddish model was off. */
    @Volatile private var notice: String? = null
    /** When transcribing started (0 before): wall clock for the notification, uptime for the box. */
    private var startedAt = 0L
    private var startedUptime = 0L
    private var notified: String? = null
    /** False while a question or failure waits for an answer, so the notification isn't brought back. */
    private var working = false
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { refresh(); ticker.postDelayed(this, 1000) }
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { start() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = shared(intent)
        // Opened from an old notification after the app restarted, or brought back after Android closed it.
        if (uris == null || savedInstanceState != null) { finish(); return }
        if (uris.isEmpty()) { fail(NOT_AUDIO); return }
        files += uris
        if (YiddishServer.enabled(prefs())) {
            show(AlertDialog.Builder(this)
                .setMessage(if (files.size > 1) "Are these recordings in Yiddish?" else "Is this recording in Yiddish?")
                .setPositiveButton("Yiddish") { _, _ ->
                    if (YiddishServer.needsConsent(prefs())) askYiddishConsent() else begin(yiddish = true, answered = true)
                }
                .setNegativeButton("Not Yiddish") { _, _ -> begin(yiddish = false, answered = true) }
                // Isaac (2026-12-15): a way out without transcribing, only on this question.
                .setNeutralButton("Cancel") { _, _ -> finish() })
        } else {
            begin(yiddish = false)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        when (intent.action) {
            ACTION_STOP -> stop()
            // More files shared while these are going: they join the end of the list. Sharing brings
            // this screen forward; when the notification shows the progress it goes back behind
            // (Isaac, 2026-12-15: "It's supposed to be just a notification").
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                files += shared(intent).orEmpty()
                if (working && canHide()) {
                    dialog?.dismiss()
                    dialog = null
                    progress = null
                    showProgress()
                } else {
                    refresh()
                }
            }
            // The notification was tapped: show the progress box.
            else -> if (startedAt > 0 && dialog?.isShowing != true) showProgress(box = true)
        }
    }

    override fun onDestroy() {
        ticker.removeCallbacksAndMessages(null)
        // The subscribe sheet acts when it's dismissed; closing the screen shouldn't trigger that.
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        pcm?.delete()
        recordings.forEach { it.delete() }
        ShareNotice.cancelProgress(this)
        super.onDestroy()
    }

    private fun shared(intent: Intent?): List<Uri>? = when (intent?.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty().filterNotNull()
        else -> null
    }

    /** Play build only (see [YiddishServer.needsConsent]). "No thanks" still transcribes, with the normal model. */
    private fun askYiddishConsent() {
        show(AlertDialog.Builder(this)
            .setTitle("Yiddish training")
            .setMessage(YiddishServer.DISCLOSURE)
            .setPositiveButton("Agree") { _, _ ->
                prefs().edit().putBoolean(YiddishServer.CONSENT, true).apply()
                begin(yiddish = true, answered = true)
            }
            .setNegativeButton("No thanks") { _, _ -> begin(yiddish = false, answered = true) })
    }

    /**
     * Android 13+ asks once for notifications, so the work can go on behind other apps. [answered]:
     * started from a question, which then shows "Submitted" briefly instead of sliding away.
     */
    private fun begin(yiddish: Boolean, answered: Boolean = false) {
        this.yiddish = yiddish
        this.answered = answered
        if (Build.VERSION.SDK_INT >= 33 && WhisperAccessibilityService.instance != null &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            start()
        }
    }

    private fun start() {
        keepAudio = HistoryStore.alwaysSaveAudio(this)
        startedAt = System.currentTimeMillis()
        startedUptime = SystemClock.elapsedRealtime()
        ticker.post(tick)
        if (answered && canHide()) confirm() else showProgress()
        decodeNext()
    }

    private fun canHide() = ShareNotice.allowed(this) && WhisperAccessibilityService.instance != null

    /** Decodes the next file, or finishes when there is none left. */
    private fun decodeNext() {
        if (fileIndex >= files.size) { finishWith(); return }
        val uri = files[fileIndex]
        done = 0
        at = 0
        refresh()
        thread {
            val ok = try {
                val file = File.createTempFile("pcm", null, cacheDir).also { pcm = it }
                AudioDecoder.decode(this, uri, file)
                file.length() > 0
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't decode the shared file", e)
                false
            }
            ui {
                when {
                    ok -> nextPiece()
                    // One unreadable file among several is skipped and named at the end.
                    files.size > 1 -> { skipped++; nextFile() }
                    else -> fail(NOT_AUDIO)
                }
            }
        }
    }

    /** The current file is done: its text becomes a paragraph of its own. */
    private fun nextFile() {
        if (texts.isNotEmpty()) finished += texts.joinToString(" ")
        texts.clear()
        releaseFile()
        fileIndex++
        decodeNext()
    }

    /** Only keep successfully decoded files with completed audio, including a stopped take. */
    private fun releaseFile() {
        val file = pcm ?: return
        pcm = null
        if (keepAudio && done > 0 && HistoryStore.alwaysSaveAudio(this)) recordings.add(file)
        else file.delete()
    }

    /** Sends the next piece of the file, or moves to the next file when there is none left. */
    private fun nextPiece() {
        val file = pcm ?: return
        if (done >= file.length()) { nextFile(); return }
        showProgress()
        val start = done
        thread {
            val piece = try {
                RandomAccessFile(file, "r").use { f ->
                    ByteArray(AudioSplitter.pieceSize(f, start)).also { f.seek(start); f.readFully(it) }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't read the next piece", e)
                null
            }
            if (piece == null) ui { fail(NOT_AUDIO) } else send(piece)
        }
    }

    private fun send(piece: ByteArray, rechecked: Boolean = false) {
        val wav = WavWriter.encode(piece)
        if (!yiddish) { sendCloud(piece, wav); return }
        // The phone's last answer said nothing was left: ask the server again first (a renewal or a purchase since).
        if (FreeMinutes.out(this) && !rechecked) {
            Billing.sync(this) { left ->
                if (left) thread { send(piece, rechecked = true) }
                else ui { fail(FreeMinutes.outMessage(this)) { showProgress(); thread { send(piece) } } }
            }
            return
        }
        val install = YiddishServer.installId(this)
        val result = YiddishServer.transcribeJob(this, wav, BuildConfig.VERSION_NAME, install, "app-share") { f ->
            ui { at = done + (f * piece.size).toLong(); refresh() }
        }
        if (!result.text.isNullOrBlank()) {
            val seconds = Math.round(piece.size / 3200.0) / 10.0
            Analytics.track("transcribed", mapOf("model" to "yiddish-pc",
                "seconds" to seconds, "backup_model" to false, "free_minutes" to false))
            ui { pieceDone(piece, result.text, "yiddish-pc") }
        } else if (YiddishServer.isOff(result)) {
            yiddish = false
            notice = YiddishServer.OFF_NOTICE
            sendCloud(piece, wav)
        } else {
            pieceFailed(piece, "yiddish-pc", result)
        }
    }

    private fun sendCloud(piece: ByteArray, wav: ByteArray) {
        if (!CloudTranscription.ready(this)) { ui { fail(CloudTranscription.NO_KEY) }; return }
        CloudTranscription.run(this, wav) { o ->
            if (o.text != null) {
                if (notice == null) notice = o.notice
                ui { pieceDone(piece, o.text, o.model) }
            } else {
                pieceFailed(piece, o.model, o.failure!!)
            }
        }
    }

    private fun pieceFailed(piece: ByteArray, model: String, result: TranscriberClient.Result) {
        val heardNothing = CloudTranscription.trackFailure(model, result)
        ui {
            // A piece with no words in it (a pause, music) is skipped; the rest still goes.
            if (heardNothing) pieceDone(piece, null, model)
            else fail(result.error ?: NO_WORDS) { showProgress(); thread { send(piece) } }
        }
    }

    private fun pieceDone(piece: ByteArray, text: String?, model: String) {
        if (text != null) {
            texts += text.trim()
            this.model = model
        }
        done += piece.size
        at = done
        nextPiece()
    }

    private fun hasText() = texts.isNotEmpty() || finished.isNotEmpty()

    /** Stop (in the box or the notification) keeps what is already transcribed. */
    private fun stop() {
        if (!hasText()) { finish(); return }
        notice = "Only the first part was transcribed."
        finishWith()
    }

    private fun finishWith() {
        val paragraphs = finished + listOfNotNull(texts.takeIf { it.isNotEmpty() }?.joinToString(" "))
        if (paragraphs.isEmpty()) { fail(if (skipped > 0) NOT_AUDIO else NO_WORDS); return }
        val text = paragraphs.joinToString("\n\n")
        releaseFile()
        val entry = try { HistoryStore.add(this, text, model) } catch (e: Exception) {
            Log.w(TAG, "Couldn't save to history", e)
            null
        }
        if (entry != null && recordings.isNotEmpty() && HistoryStore.alwaysSaveAudio(this)) {
            val sources = recordings.toList()
            recordings.clear()
            val app = applicationContext
            thread(name = "shared-history-audio") {
                try { HistoryStore.attachSharedAudio(app, entry, sources) }
                catch (e: Exception) {
                    Log.w(TAG, "Couldn't save shared audio", e)
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(app, "Saved the text but couldn’t save the audio", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        val focused = hasWindowFocus() || dialog?.window?.decorView?.hasWindowFocus() == true
        val copy = TranscriptClipboard.copy(this, text, focused)
        if (notice == null && skipped > 0) notice = "Couldn't read the sound in $skipped of the files."
        // Android 13 and newer show their own "copied" preview.
        val message = when {
            entry == null -> "Couldn’t save to History"
            copy == TranscriptClipboard.Result.FAILED -> "Couldn’t confirm the copy. Tap the text in History to retry."
            notice != null -> notice
            copy == TranscriptClipboard.Result.VERIFIED && Build.VERSION.SDK_INT < 33 -> "Copied to clipboard"
            else -> null
        }
        message?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        // Done while he was in another app: the notification says so, and opens History.
        if (startedAt > 0 && !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            ShareNotice.done(this, text, elapsed(), entry, copy == TranscriptClipboard.Result.FAILED)
        }
        finish()
    }

    /**
     * [retry] adds a "Try again" button, for failures where sending the same audio again can work.
     * Closing after part of the files was transcribed keeps that part. With more files after this
     * one (also files shared while this question waited), Close goes on to them.
     */
    private fun fail(message: String, retry: (() -> Unit)? = null) {
        working = false
        val end = {
            if (!hasText()) finish()
            else { notice = "Only the first part was transcribed."; finishWith() }
        }
        val close = {
            if (startedAt > 0 && fileIndex + 1 < files.size) {
                notice = "Only part of the files was transcribed."
                showProgress()
                nextFile()
            } else end()
        }
        // Behind another app: the notification says it stopped, and tapping it shows the question.
        if (startedAt > 0 && !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) ShareNotice.problem(this, message)
        // Out of minutes or hours: offer the purchase right here, then carry on with the file (Isaac, 2026-11-25).
        if (retry != null && SubscribeSheet.offers(message)) {
            dialog?.dismiss()
            progress = null
            dialog = SubscribeSheet.show(this, message == FreeMinutes.OUT_HOURS, null) { bought -> if (bought) retry() else end() }
            return
        }
        val b = AlertDialog.Builder(this).setMessage(message).setNegativeButton("Close") { _, _ -> close() }
        retry?.let { b.setPositiveButton("Try again") { _, _ -> it() } }
        show(b, close)
    }

    /** "Transcribing 2 of 3, 45%": which file, once there are several, and how far into it. */
    private fun label(): String {
        val total = pcm?.length() ?: 0L
        val count = if (files.size > 1) " ${minOf(fileIndex + 1, files.size)} of ${files.size}" else ""
        return if (at > 0 && total > 0) "Transcribing$count, ${at * 100 / total}%" else "Transcribing$count..."
    }

    private fun percent(): Int? {
        val total = pcm?.length() ?: 0L
        return if (at > 0 && total > 0) (at * 100 / total).toInt() else null
    }

    /** How long it has taken so far, like 0:42 or 1:05:09. */
    private fun elapsed(): String {
        val s = (SystemClock.elapsedRealtime() - startedUptime) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    /** Updates the box's label and timer, and the notification when the label changes. */
    private fun refresh() {
        val label = label()
        progress?.text = "$label   ${elapsed()}"
        if (working && label != notified && canHide()) {
            notified = label
            ShareNotice.progress(this, startedAt, label, percent())
        }
    }

    /**
     * Shows the progress. When the notification can show it, the screen goes behind and no box
     * appears; the box only comes up when the notification is tapped ([box]). Otherwise the box
     * with its timer and Stop stays up. Backing out of the box hides it again.
     */
    private fun showProgress(box: Boolean = false) {
        working = true
        if (progress != null) { refresh(); return }
        if (!box && canHide()) {
            // "Submitted" fades out and goes behind on its own.
            if (dialog != null && dialog === submitted) { refresh(); return }
            dialog?.dismiss()
            dialog = null
            refresh()
            moveTaskToBack(true)
            return
        }
        val pad = (24 * resources.displayMetrics.density).toInt()
        val labelView = TextView(this).apply {
            textSize = 16f
            setPadding(pad, 0, 0, 0)
        }
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(ProgressBar(context))
            addView(labelView)
        }
        show(AlertDialog.Builder(this).setView(row).setNegativeButton("Stop") { _, _ -> stop() }) {
            dialog = null
            progress = null
            if (canHide()) moveTaskToBack(true) else finish()
        }
        progress = labelView
        notified = null
        refresh()
    }

    /**
     * Isaac (2026-12-15): after he answers the Yiddish question the box shouldn't slide away. It
     * says "Submitted", fades out after half a second, and then the empty screen goes behind.
     */
    private fun confirm() {
        working = true
        // Backing out of it hides it; the work goes on.
        show(AlertDialog.Builder(this).setMessage("Submitted")) { dialog = null; moveTaskToBack(true) }
        val shown = dialog ?: return
        submitted = shown
        ticker.postDelayed({
            val view = shown.window?.decorView
            if (dialog !== shown || view == null) return@postDelayed
            // Behind only once the fade has finished, so nothing visible moves.
            view.animate().alpha(0f)
                .setDuration(resources.getInteger(android.R.integer.config_shortAnimTime).toLong())
                .withEndAction {
                    if (dialog !== shown || isFinishing || isDestroyed) return@withEndAction
                    shown.window?.setWindowAnimations(0)
                    shown.dismiss()
                    dialog = null
                    moveTaskToBack(true)
                }
        }, SUBMITTED_MS)
        refresh()
    }

    /** One dialog at a time. Backing out of a question closes the screen and drops the result. */
    private fun show(builder: AlertDialog.Builder, onCancel: () -> Unit = { finish() }) {
        dialog?.dismiss()
        progress = null
        dialog = builder.setOnCancelListener { onCancel() }.create().apply {
            setCanceledOnTouchOutside(false)
            show()
        }
    }

    private fun ui(block: () -> Unit) = runOnUiThread { if (!isFinishing && !isDestroyed) block() }

    private fun prefs() = getSharedPreferences("phonewhisper", MODE_PRIVATE)

    companion object {
        const val ACTION_STOP = "com.kafkasl.phonewhisper.STOP_SHARE"
        private const val TAG = "PhoneWhisper"
        private const val SUBMITTED_MS = 500L
        private const val NO_WORDS = "No words came back from this file."
        private const val NOT_AUDIO = "Couldn't read the sound in this file."
    }
}
