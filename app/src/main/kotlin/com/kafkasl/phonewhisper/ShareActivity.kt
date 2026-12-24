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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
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
 * Isaac (2026-12-06): several files can be shared at once; they are transcribed and each file
 * starts a new paragraph. Isaac (2026-12-15): all the files go to the cloud model at once (each
 * file is one request in flight, up to the phone's decoder/encoder slots) instead of one after
 * another, so a batch of voice notes finishes in a few seconds. The Yiddish PC model still gets
 * one file at a time. The screen goes behind the app he came from while it works, and
 * [ShareNotice] shows a timer counting up and how far along it is; tapping it opens the progress
 * box, with Stop. Isaac (2026-12-24): files shared while others are going join them, but the Yiddish
 * question is asked for each share, so a batch can mix languages. That needs notifications
 * on and the accessibility service running (it keeps the app's process awake; a plain background
 * app can be frozen). Otherwise the progress box stays up, now with the timer.
 */
class ShareActivity : AppCompatActivity() {
    private enum class State { WAITING, DECODING, ACTIVE, DONE, SKIPPED, FAILED }

    /** One shared file: its own PCM file, pieces sent, text, and progress. State is changed on the main thread. */
    private class Task(val index: Int, val uri: Uri, val saidYiddish: Boolean) {
        /** It goes to the Yiddish model. Turns off if the PC is off. */
        @Volatile var yiddish = saidYiddish
        @Volatile var pcm: File? = null
        @Volatile var total = 0L
        @Volatile var done = 0L
        @Volatile var at = 0L
        val texts = mutableListOf<String>()
        /** With Speaker labels: its turns (the share's speaker number, text; -1 for a piece typed without them). */
        val turns = mutableListOf<Pair<Int, String>>()
        var state = State.WAITING
        var paused = false
    }

    private class FailedPiece(val task: Task, val piece: ByteArray, val message: String)

    private var dialog: android.app.Dialog? = null
    /** The label of the progress dialog while it is showing. */
    private var progress: TextView? = null
    /** Shared files whose Yiddish question isn't answered yet. The batch doesn't finish while there are any. */
    private val asking = ArrayList<Uri>()
    /** One entry per shared file, in the order they were picked. */
    private val tasks = ArrayList<Task>()
    private var skipped = 0
    private var keepAudio = false
    /** The person answered a question (Yiddish or not) before transcribing started. */
    private var answered = false
    private var submitted: android.app.Dialog? = null
    private var model = ""
    /** Speaker labels (Isaac, 2026-12-16): on in settings for Yiddish shares; the share's speakers; any piece had them. */
    private val speakersOn by lazy { Speakers.enabled(getSharedPreferences("phonewhisper", MODE_PRIVATE)) }
    private val speakerShare = Speakers.Share()
    /** Some of the text came from the Yiddish model: it goes to the website history when signed in (WebAccount). */
    private var typedYiddish = false
    private var labelled = false
    /** Shown with the result, for example that the Yiddish model was off. */
    @Volatile private var notice: String? = null
    /** When transcribing started (0 before): wall clock for the notification, uptime for the box. */
    private var startedAt = 0L
    private var startedUptime = 0L
    private var notified: String? = null
    /** False while a question or failure waits for an answer, so the notification isn't brought back. */
    @Volatile private var working = false
    /** Once Stop/finish begins no further pieces are sent or callbacks acted on. */
    @Volatile private var stopping = false
    @Volatile private var closed = false
    private var failureShowing = false
    /** After dismissing out-of-time, more failed files are dropped instead of asking again. */
    private var suppressFailures = false
    private val failed = mutableListOf<FailedPiece>()
    private val decodePool: ExecutorService = Executors.newFixedThreadPool(DECODERS)
    private val piecePool: ExecutorService = Executors.newFixedThreadPool(WORKERS)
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
        if (uris.isEmpty()) { failEnd(NOT_AUDIO); return }
        accept(uris)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        when (intent.action) {
            // More files shared while these are going: they join the end of the list. Sharing brings
            // this screen forward; when the notification shows the progress it goes back behind
            // (Isaac, 2026-12-15: "It's supposed to be just a notification").
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val added = shared(intent) ?: return
                // The last share ended with a message that is still up: this one starts fresh.
                if (stopping) reset()
                when {
                    added.isNotEmpty() -> accept(added)
                    tasks.isEmpty() && asking.isEmpty() -> failEnd(NOT_AUDIO)
                    else -> resume()
                }
            }
            // The notification was tapped: show the progress box.
            else -> if (startedAt > 0 && dialog?.isShowing != true) showProgress(box = true)
        }
    }

    /** Newly shared files: with Yiddish picked, asks about them first, also while others are going. */
    private fun accept(uris: List<Uri>) {
        if (YiddishServer.enabled(prefs())) {
            asking += uris
            ask()
        } else {
            begin(uris, yiddish = false)
        }
    }

    private fun ask() {
        show(AlertDialog.Builder(this)
            .setMessage(if (asking.size > 1) "Are these recordings in Yiddish?" else "Is this recording in Yiddish?")
            .setPositiveButton("Yiddish") { _, _ ->
                if (YiddishServer.needsConsent(prefs())) askYiddishConsent() else answer(yiddish = true)
            }
            .setNegativeButton("Not Yiddish") { _, _ -> answer(yiddish = false) }
            // Isaac (2026-12-15): a way out without transcribing, only on this question.
            .setNeutralButton("Cancel") { _, _ -> dropAsked() }, ::dropAsked)
    }

    private fun answer(yiddish: Boolean) {
        val uris = asking.toList()
        asking.clear()
        begin(uris, yiddish, answered = true)
    }

    /** Backing out of the question drops only the files it asked about. */
    private fun dropAsked() {
        asking.clear()
        if (tasks.isEmpty()) finish() else resume()
    }

    /** Clears a share that ended with a message, so the next one can use this screen. */
    private fun reset() {
        ticker.removeCallbacksAndMessages(null)
        for (task in tasks) {
            task.pcm?.delete()
            task.pcm = null
        }
        tasks.clear()
        failed.clear()
        failureShowing = false
        suppressFailures = false
        skipped = 0
        notice = null
        notified = null
        startedAt = 0L
        stopping = false
        ShareNotice.cancelProgress(this)
    }

    override fun onDestroy() {
        closed = true
        stopping = true
        ticker.removeCallbacksAndMessages(null)
        dismissDialog()
        for (task in tasks) {
            task.pcm?.delete()
            task.pcm = null
        }
        decodePool.shutdownNow()
        piecePool.shutdownNow()
        ShareNotice.cancelProgress(this)
        super.onDestroy()
    }

    private fun shared(intent: Intent?): List<Uri>? {
        // Recents can replay the original SEND, including its files, even with no saved state.
        // Ignore that launch both on creation and when a batch is already running.
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
        return when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty().filterNotNull()
            else -> null
        }
    }

    /** Play build only (see [YiddishServer.needsConsent]). "No thanks" still transcribes, with the normal model. */
    private fun askYiddishConsent() {
        show(AlertDialog.Builder(this)
            .setTitle("Yiddish training")
            .setMessage(YiddishServer.DISCLOSURE)
            .setPositiveButton("Agree") { _, _ ->
                prefs().edit().putBoolean(YiddishServer.CONSENT, true).apply()
                answer(yiddish = true)
            }
            .setNegativeButton("No thanks") { _, _ -> answer(yiddish = false) }, ::dropAsked)
    }

    /**
     * Adds [uris] to the batch and starts it, or carries on if it's already going.
     * Android 13+ asks once for notifications, so the work can go on behind other apps. [answered]:
     * started from a question, which then shows "Submitted" briefly instead of sliding away.
     */
    private fun begin(uris: List<Uri>, yiddish: Boolean, answered: Boolean = false) {
        for (uri in uris) tasks += Task(tasks.size, uri, yiddish)
        suppressFailures = false
        this.answered = answered
        if (startedAt > 0) {
            resume(answered)
        } else if (Build.VERSION.SDK_INT >= 33 && WhisperAccessibilityService.instance != null &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            start()
        }
    }

    private fun start() {
        if (startedAt > 0) return
        keepAudio = HistoryStore.alwaysSaveAudio(this)
        startedAt = System.currentTimeMillis()
        startedUptime = SystemClock.elapsedRealtime()
        ticker.post(tick)
        if (answered && canHide() && asking.isEmpty()) confirm() else showProgress()
        pump()
    }

    /** Carries on with a batch that's going, after more files were shared or the question about them was closed. */
    private fun resume(answered: Boolean = false) {
        if (stopping || startedAt == 0L) return
        // Finishes here if everything was done while the question was open.
        checkFinished()
        if (stopping || asking.isNotEmpty()) return
        // A failure that came up behind the question, or that the question replaced.
        if (failed.isNotEmpty()) { showFailure(); return }
        if (canHide()) {
            dismissDialog()
            dialog = null
            progress = null
        }
        if (answered && canHide()) confirm() else showProgress()
        refresh()
    }

    private fun canHide() = ShareNotice.allowed(this) && WhisperAccessibilityService.instance != null

    /** Starts waiting files: all at once for the cloud model, one at a time for the Yiddish PC model, side by side. */
    private fun pump() {
        if (stopping || closed || failureShowing || suppressFailures || startedAt == 0L) return
        for (task in tasks.toList()) if (!task.yiddish && task.state == State.WAITING) startTask(task)
        val yiddish = tasks.filter { it.yiddish }
        if (yiddish.none { it.state == State.DECODING || it.state == State.ACTIVE }) {
            yiddish.firstOrNull { it.state == State.WAITING }?.let { startTask(it) }
        }
    }

    /** Decodes one file to 16 kHz mono PCM (at most [DECODERS] at a time). */
    private fun startTask(task: Task) {
        task.state = State.DECODING
        val app = applicationContext
        try {
            decodePool.execute {
                if (closed || stopping) return@execute
                val file = try {
                    File.createTempFile("pcm", null, cacheDir)
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't create the decoded file", e)
                    null
                }
                val ok = try {
                    if (file == null) false else {
                        AudioDecoder.decode(app, task.uri, file)
                        file.length() > 0
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't decode the shared file", e)
                    false
                }
                if (!ok || file == null) {
                    file?.delete()
                    ui { if (!stopping) onDecodeFailed(task) }
                    return@execute
                }
                task.pcm = file
                task.total = file.length()
                if (closed || stopping) {
                    file.delete()
                    task.pcm = null
                    return@execute
                }
                ui { onDecoded(task) }
            }
        } catch (e: RejectedExecutionException) {}
    }

    private fun onDecoded(task: Task) {
        if (stopping || closed || task !in tasks) {
            task.pcm?.delete()
            task.pcm = null
            return
        }
        val file = task.pcm ?: return
        task.total = file.length()
        task.state = State.ACTIVE
        if (failureShowing) task.paused = true else nextPiece(task)
    }

    /** One unreadable file among several is skipped and named at the end; a lone one is an error. */
    private fun onDecodeFailed(task: Task) {
        if (stopping || task !in tasks) return
        task.state = State.SKIPPED
        if (tasks.size > 1 || asking.isNotEmpty()) {
            skipped++
            checkFinished()
        } else {
            failEnd(NOT_AUDIO)
        }
    }

    /**
     * Reads and sends the next piece of [task], or retires the file when all its pieces are done.
     * Pieces within one file stay in order; different files go at the same time.
     */
    private fun nextPiece(task: Task) {
        if (stopping) return
        val file = task.pcm ?: return
        if (task.done >= task.total) { taskDone(task); return }
        if (failureShowing) { task.paused = true; return }
        task.paused = false
        val start = task.done
        try {
            piecePool.execute {
                if (closed || stopping) return@execute
                val piece = try {
                    RandomAccessFile(file, "r").use { f ->
                        ByteArray(AudioSplitter.pieceSize(f, start)).also { f.seek(start); f.readFully(it) }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't read the next piece", e)
                    null
                }
                if (piece == null) ui { onDecodeFailed(task) } else transmit(task, piece)
            }
        } catch (e: RejectedExecutionException) {}
    }

    /** Compresses one piece and sends it to the cloud or the Yiddish PC model. Runs off the main thread. */
    private fun transmit(task: Task, piece: ByteArray) {
        if (closed || stopping) return
        val wav = WavWriter.encode(piece)
        if (!task.yiddish) sendCloud(task, piece, wav)
        else sendYiddish(task, piece, wav)
    }

    private fun submitPiece(task: Task, piece: ByteArray) {
        try {
            piecePool.execute {
                if (closed || stopping) return@execute
                transmit(task, piece)
            }
        } catch (e: RejectedExecutionException) {}
    }

    private fun sendCloud(task: Task, piece: ByteArray, wav: ByteArray) {
        if (closed || stopping) return
        if (!CloudTranscription.ready(this)) {
            ui {
                if (stopping || task !in tasks) return@ui
                // Without a key only the cloud files are stuck: Yiddish ones and finished text carry on.
                if (asking.isNotEmpty() || tasks.any { it.yiddish || it.texts.isNotEmpty() }) addFailure(task, piece, CloudTranscription.NO_KEY)
                else failEnd(CloudTranscription.NO_KEY)
            }
            return
        }
        CloudTranscription.run(applicationContext, wav) { o ->
            ui {
                if (stopping) return@ui
                if (o.text != null) {
                    if (notice == null) notice = o.notice
                    pieceDone(task, piece.size, o.text, o.model)
                } else {
                    pieceFailed(task, piece, o.model, o.failure!!)
                }
            }
        }
    }

    private fun sendYiddish(task: Task, piece: ByteArray, wav: ByteArray, rechecked: Boolean = false) {
        if (closed || stopping) return
        // The phone's last answer said nothing was left: ask the server again first (a renewal or a purchase since).
        if (FreeMinutes.out(this) && !rechecked) {
            Billing.sync(this) { left ->
                if (closed || stopping) return@sync
                if (left) {
                    try {
                        piecePool.execute { if (!closed && !stopping) sendYiddish(task, piece, wav, rechecked = true) }
                    } catch (e: RejectedExecutionException) {}
                } else ui { if (!stopping) addFailure(task, piece, FreeMinutes.outMessage(this)) }
            }
            return
        }
        val app = applicationContext
        val install = YiddishServer.installId(app)
        val base = task.done
        // The whole file's length (16 kHz 16-bit PCM, 32,000 bytes a second), so its short last piece goes where the rest did.
        val result = YiddishServer.transcribeJob(app, wav, BuildConfig.VERSION_NAME, install, "app-share",
                task.total / 32000.0, speakersOn) { f ->
            ui { if (!stopping) { task.at = base + (f * piece.size).toLong(); refresh() } }
        }
        if (closed || stopping) return
        ui {
            if (stopping) return@ui
            if (!result.text.isNullOrBlank()) {
                val seconds = Math.round(piece.size / 3200.0) / 10.0
                Analytics.track("transcribed", mapOf("model" to "yiddish-pc",
                    "seconds" to seconds, "backup_model" to false, "free_minutes" to false))
                pieceDone(task, piece.size, result.text, "yiddish-pc", if (speakersOn) Speakers.parse(result.job) else null)
            } else if (YiddishServer.isOff(result)) {
                for (t in tasks) t.yiddish = false
                notice = YiddishServer.OFF_NOTICE
                // Send this piece with the cloud model too; the remaining files now go all at once.
                try {
                    piecePool.execute { if (!closed && !stopping) sendCloud(task, piece, wav) }
                } catch (e: RejectedExecutionException) {}
                pump()
            } else {
                pieceFailed(task, piece, "yiddish-pc", result)
            }
        }
    }

    private fun pieceFailed(task: Task, piece: ByteArray, model: String, result: TranscriberClient.Result) {
        val heardNothing = CloudTranscription.trackFailure(model, result)
        // A piece with no words in it (a pause, music) is skipped; the rest still goes.
        if (heardNothing) { pieceDone(task, piece.size, null, model); return }
        addFailure(task, piece, result.error ?: NO_WORDS)
    }

    private fun addFailure(task: Task, piece: ByteArray, message: String) {
        if (stopping) return
        if (suppressFailures) {
            task.state = State.SKIPPED
            checkFinished()
            return
        }
        task.state = State.FAILED
        failed += FailedPiece(task, piece, message)
        // While the question about newly shared files is open, the failure waits for its answer (resume).
        if (!failureShowing && asking.isEmpty()) showFailure()
    }

    /**
     * One failure question for the batch. Failed files wait in [failed]; other files keep going.
     * Try again sends all failed pieces again; Close drops them and keeps what finished.
     */
    private fun showFailure() {
        if (stopping) return
        val first = failed.firstOrNull() ?: run { failureShowing = false; return }
        failureShowing = true
        val retry = {
            if (!stopping) {
                val items = failed.toList()
                failed.clear()
                failureShowing = false
                notified = null
                showProgress()
                for (item in items) {
                    item.task.state = State.ACTIVE
                    submitPiece(item.task, item.piece)
                }
                resumePaused()
                pump()
                refresh()
            }
        }
        val close = { if (!stopping) abandonFailed(outOfTime = SubscribeSheet.offers(first.message)) }
        showProblem(first.message, retry, close)
    }

    /** Close on a failure: drop the failed files, let files already in flight finish, keep their text. */
    private fun abandonFailed(outOfTime: Boolean) {
        val items = failed.toList()
        failed.clear()
        failureShowing = false
        for (item in items) item.task.state = State.SKIPPED
        if (outOfTime) {
            suppressFailures = true
            for (task in tasks) if (task.state == State.WAITING) task.state = State.SKIPPED
        }
        val active = tasks.any { it.state == State.DECODING || it.state == State.ACTIVE }
        if (hasText()) notice = if (tasks.size > 1) "Only part of the files was transcribed." else "Only the first part was transcribed."
        if (active) {
            notified = null
            showProgress()
            resumePaused()
            pump()
            checkFinished()
        } else if (hasText()) {
            finishWith()
        } else {
            stopping = true
            finish()
        }
    }

    private fun resumePaused() {
        if (stopping || failureShowing || closed) return
        for (task in tasks.toList()) {
            if (task.paused && task.state == State.ACTIVE) {
                task.paused = false
                nextPiece(task)
            }
        }
    }

    private fun pieceDone(task: Task, pieceSize: Int, text: String?, model: String, speakers: Speakers.Piece? = null) {
        if (stopping) return
        if (text != null && model == "yiddish-pc") typedYiddish = true
        if (text != null) {
            task.texts += text.trim()
            this.model = model
            if (speakers != null) { task.turns += speakerShare.add(speakers); labelled = true }
            else if (text.isNotBlank()) task.turns += -1 to text.trim()
        }
        task.done += pieceSize
        task.at = task.done
        if (task.done >= task.total) taskDone(task) else nextPiece(task)
        refresh()
    }

    /** The file is done: its text becomes a paragraph of its own. */
    private fun taskDone(task: Task) {
        if (stopping) return
        task.state = State.DONE
        task.paused = false
        if (!(keepAudio && HistoryStore.alwaysSaveAudio(this))) {
            task.pcm?.delete()
            task.pcm = null
        }
        checkFinished()
    }

    /** Finishes once every file is done or skipped; starts the next Yiddish file if there is one. */
    private fun checkFinished() {
        if (stopping) return
        pump()
        if (failureShowing || asking.isNotEmpty()) return
        if (tasks.isNotEmpty() && tasks.all { it.state == State.DONE || it.state == State.SKIPPED }) finishWith()
    }

    private fun hasText() = tasks.any { it.texts.isNotEmpty() }

    /** Stop (in the box or the notification) keeps what is already transcribed. */
    private fun stop() {
        if (stopping) return
        if (!hasText()) { stopping = true; finish(); return }
        notice = "Only the first part was transcribed."
        finishWith()
    }

    private fun finishWith() {
        if (stopping) return
        val paragraphs = tasks.sortedBy { it.index }.filter { it.texts.isNotEmpty() }.map { it.texts.joinToString(" ") }
        if (paragraphs.isEmpty()) {
            if (suppressFailures) { stopping = true; finish(); return }
            failEnd(if (skipped > 0) NOT_AUDIO else NO_WORDS)
            return
        }
        stopping = true
        // Speaker labels: names given earlier in History for voices alike enough (Speakers.MATCH)
        val labels = if (labelled) speakerShare.prints.let { p ->
            Speakers.Labels(tasks.sortedBy { it.index }.filter { it.texts.isNotEmpty() }.map { it.turns.toList() }, p, Speakers.names(this, p))
        } else null
        val text = labels?.text() ?: paragraphs.joinToString("\n\n")
        val sources = mutableListOf<File>()
        for (task in tasks.sortedBy { it.index }) {
            val file = task.pcm ?: continue
            task.pcm = null
            if (keepAudio && task.done > 0 && HistoryStore.alwaysSaveAudio(this)) sources += file else file.delete()
        }
        // Signed in to the website: the Yiddish files' text (with its speaker labels, as History shows it) goes to its history too.
        if (typedYiddish) {
            val said = tasks.sortedBy { it.index }.filter { it.saidYiddish && it.texts.isNotEmpty() }
            val saidText = labels?.let { Speakers.Labels(said.map { t -> t.turns.toList() }, it.prints, it.names).text() }
                ?: said.joinToString("\n\n") { it.texts.joinToString(" ") }
            WebAccount.save(this, saidText, tasks.filter { it.saidYiddish }.sumOf { it.done } / 32000.0)
        }
        val entry = try {
            HistoryStore.add(this, text, model, labels?.toJson())
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't save to history", e)
            null
        }
        if (entry != null && sources.isNotEmpty() && HistoryStore.alwaysSaveAudio(this)) {
            val files = sources.toList()
            sources.clear()
            val app = applicationContext
            thread(name = "shared-history-audio") {
                try { HistoryStore.attachSharedAudio(app, entry, files) }
                catch (e: Exception) {
                    Log.w(TAG, "Couldn't save shared audio", e)
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(app, "Saved the text but couldn’t save the audio", Toast.LENGTH_LONG).show()
                    }
                }
            }
        } else {
            sources.forEach { it.delete() }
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

    /** Shows a failure that ends the whole share (no key, unreadable lone file, no words at all). */
    private fun failEnd(message: String) {
        if (stopping) return
        stopping = true
        working = false
        if (startedAt > 0 && !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) ShareNotice.problem(this, message)
        val close = { finish() }
        show(AlertDialog.Builder(this).setMessage(message).setNegativeButton("Close") { _, _ -> close() }, close)
    }

    /** Shows a failure with Try again/Close, or the subscribe sheet when time ran out. */
    private fun showProblem(message: String, retry: (() -> Unit)?, close: () -> Unit) {
        working = false
        if (startedAt > 0 && !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) ShareNotice.problem(this, message)
        if (retry != null && SubscribeSheet.offers(message)) {
            dismissDialog()
            progress = null
            dialog = SubscribeSheet.show(this, message == FreeMinutes.OUT_HOURS, null) { bought -> if (bought) retry() else close() }
            return
        }
        val b = AlertDialog.Builder(this).setMessage(message).setNegativeButton("Close") { _, _ -> close() }
        retry?.let { b.setPositiveButton("Try again") { _, _ -> it() } }
        show(b, close)
    }

    /** "Transcribing 2 of 3, 45%": which file, once there are several, and how far through the audio. */
    private fun label(): String {
        val total = tasks.sumOf { it.total }
        val at = tasks.sumOf { it.at }
        val count = if (tasks.size > 1) {
            val done = tasks.count { it.state == State.DONE || it.state == State.SKIPPED }
            " ${minOf(done + 1, tasks.size)} of ${tasks.size}"
        } else ""
        return if (at > 0 && total > 0) "Transcribing$count, ${at * 100 / total}%" else "Transcribing$count..."
    }

    private fun percent(): Int? {
        val total = tasks.sumOf { it.total }
        val at = tasks.sumOf { it.at }
        return if (at > 0 && total > 0) (at * 100 / total).toInt() else null
    }

    /** How long it has taken so far, like 0:42 or 1:05:09. */
    private fun elapsed(): String {
        val s = (SystemClock.elapsedRealtime() - startedUptime) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    /** Updates the box's label and timer, and the notification when the label changes. */
    private fun refresh() {
        if (stopping) return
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
        // The question about newly shared files stays up; answering it comes back here.
        if (progress != null || asking.isNotEmpty()) { refresh(); return }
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

    /** The subscribe sheet acts when it's dismissed; replacing it or closing the screen shouldn't trigger that. */
    private fun dismissDialog() {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
    }

    /** One dialog at a time. */
    private fun show(builder: AlertDialog.Builder, onCancel: () -> Unit) {
        dismissDialog()
        progress = null
        dialog = builder.setOnCancelListener { onCancel() }.create().apply {
            setCanceledOnTouchOutside(false)
            show()
        }
    }

    private fun ui(block: () -> Unit) = runOnUiThread { if (!isFinishing && !isDestroyed) block() }

    private fun prefs() = getSharedPreferences("phonewhisper", MODE_PRIVATE)

    companion object {
        const val TAG = "PhoneWhisper"
        private const val SUBMITTED_MS = 500L
        private const val DECODERS = 4
        private const val WORKERS = 4
        private const val NO_WORDS = "No words came back from this file."
        private const val NOT_AUDIO = "Couldn't read the sound in this file."
    }
}
