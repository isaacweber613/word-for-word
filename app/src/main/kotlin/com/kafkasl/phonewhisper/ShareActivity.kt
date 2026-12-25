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
 * box, with Stop. Isaac (2026-12-24): files shared together come back as one text; a separate share,
 * also while another is going, is asked about its language and comes back separately ([Share]).
 * That needs notifications
 * on and the accessibility service running (it keeps the app's process awake; a plain background
 * app can be frozen). Otherwise the progress box stays up, now with the timer.
 */
class ShareActivity : AppCompatActivity() {
    private enum class State { WAITING, DECODING, ACTIVE, DONE, SKIPPED, FAILED }

    /** Files shared together: one language answer, and one text with a paragraph for each file. */
    private class Share(uris: List<Uri>, val yiddish: Boolean) {
        val tasks = uris.mapIndexed { i, uri -> Task(this, i, uri) }
        /** When transcribing started (0 before): wall clock for the notification, uptime for the time it took. */
        var startedAt = 0L
        var startedUptime = 0L
        var keepAudio = false
        var skipped = 0
        var model = ""
        /** Speaker labels (Isaac, 2026-12-16): the share's speakers; any piece had them. */
        val speakers = Speakers.Share()
        var labelled = false
        /** Some of the text came from the Yiddish model: it goes to the website history when signed in (WebAccount). */
        var typedYiddish = false
        /** Shown with the result, for example that the Yiddish model was off. */
        var notice: String? = null
        /** After dismissing out-of-time, more failed files are dropped instead of asking again. */
        var suppressFailures = false
        /** Its text was delivered or it was dropped: nothing more is sent, and late answers are ignored. */
        @Volatile var over = false

        fun hasText() = tasks.any { it.texts.isNotEmpty() }
    }

    /** One shared file: its own PCM file, pieces sent, text, and progress. State is changed on the main thread. */
    private class Task(val share: Share, val index: Int, val uri: Uri) {
        /** It goes to the Yiddish model. Turns off if the PC is off. */
        @Volatile var yiddish = share.yiddish
        @Volatile var pcm: File? = null
        @Volatile var total = 0L
        @Volatile var done = 0L
        @Volatile var at = 0L
        val texts = mutableListOf<String>()
        /** With Speaker labels: its turns (the share's speaker number, text; -1 for a piece typed without them). */
        val turns = mutableListOf<Pair<Int, String>>()
        var state = State.WAITING
        var paused = false
        /** For the piece being sent, the same when it is tried again. */
        @Volatile var tries = CloudTranscription.Tries()
    }

    private class FailedPiece(val task: Task, val piece: ByteArray, val message: String)

    private var dialog: android.app.Dialog? = null
    /** The label of the progress dialog while it is showing. */
    private var progress: TextView? = null
    /** Shares whose Yiddish question isn't answered yet. One answer is for all of them. */
    private val asking = ArrayList<List<Uri>>()
    /** The shares that are going, in the order they were shared. */
    private val shares = ArrayList<Share>()
    /** The person answered a question (Yiddish or not) before transcribing started. */
    private var answered = false
    private var askedNotifications = false
    private var submitted: android.app.Dialog? = null
    /** Speaker labels are on in settings for Yiddish shares. */
    private val speakersOn by lazy { Speakers.enabled(getSharedPreferences("phonewhisper", MODE_PRIVATE)) }
    private var notified: String? = null
    /** False while a question or failure waits for an answer, so the notification isn't brought back. */
    @Volatile private var working = false
    /** Once Stop/finish begins, or an error ends the last share, no further pieces are sent or callbacks acted on. */
    @Volatile private var stopping = false
    @Volatile private var closed = false
    private var failureShowing = false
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
            // Another share while one is going: it runs beside it. Sharing brings this screen forward; when the notification shows the progress it goes back behind
            // (Isaac, 2026-12-15: "It's supposed to be just a notification").
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val added = shared(intent) ?: return
                // The last share ended with a message that is still up: this one starts fresh.
                if (stopping) reset()
                when {
                    added.isNotEmpty() -> accept(added)
                    shares.isEmpty() && asking.isEmpty() -> failEnd(NOT_AUDIO)
                    else -> resume()
                }
            }
            // The notification was tapped: show the progress box.
            else -> if (shares.isNotEmpty() && dialog?.isShowing != true) showProgress(box = true)
        }
    }

    /** Newly shared files: with Yiddish picked, asks about them first, also while others are going. */
    private fun accept(uris: List<Uri>) {
        if (YiddishServer.enabled(prefs())) {
            asking.add(uris)
            ask()
        } else {
            begin(listOf(uris), yiddish = false)
        }
    }

    private fun ask() {
        show(AlertDialog.Builder(this)
            .setMessage(if (asking.sumOf { it.size } > 1) "Are these recordings in Yiddish?" else "Is this recording in Yiddish?")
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
        if (shares.isEmpty()) finish() else resume()
    }

    /** Clears a share that ended with a message, so the next one can use this screen. */
    private fun reset() {
        ticker.removeCallbacksAndMessages(null)
        for (share in shares.toList()) drop(share)
        failed.clear()
        failureShowing = false
        notified = null
        stopping = false
        ShareNotice.cancelProgress(this)
    }

    override fun onDestroy() {
        closed = true
        stopping = true
        ticker.removeCallbacksAndMessages(null)
        dismissDialog()
        for (share in shares.toList()) drop(share)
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
     * Starts [added], beside the shares already going.
     * Android 13+ asks once for notifications, so the work can go on behind other apps. [answered]:
     * started from a question, which then shows "Submitted" briefly instead of sliding away.
     */
    private fun begin(added: List<List<Uri>>, yiddish: Boolean, answered: Boolean = false) {
        for (uris in added) shares += Share(uris, yiddish)
        this.answered = answered
        if (!askedNotifications && Build.VERSION.SDK_INT >= 33 && WhisperAccessibilityService.instance != null &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askedNotifications = true
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            start()
        }
    }

    private fun start() {
        if (stopping) return
        for (share in shares) if (share.startedAt == 0L) {
            share.keepAudio = HistoryStore.alwaysSaveAudio(this)
            share.startedAt = System.currentTimeMillis()
            share.startedUptime = SystemClock.elapsedRealtime()
        }
        ticker.removeCallbacks(tick)
        ticker.post(tick)
        resume(answered)
    }

    /** Carries on after more was shared or the question about it was closed. */
    private fun resume(answered: Boolean = false) {
        if (stopping) return
        pump()
        if (asking.isNotEmpty()) {
            if (failed.isEmpty()) working = true
            refresh()
            return
        }
        // A failure that came up behind the question, or that the question replaced.
        if (failed.isNotEmpty()) { showFailure(); return }
        if (canHide()) {
            dismissDialog()
            dialog = null
            progress = null
        }
        if (answered && canHide()) confirm() else showProgress()
    }

    private fun canHide() = ShareNotice.allowed(this) && WhisperAccessibilityService.instance != null

    private fun gone(task: Task) = stopping || closed || task.share.over

    /** A failure of this share waits for an answer: it sends nothing more until then. Other shares go on. */
    private fun blocked(share: Share) = failed.any { it.task.share === share }

    private fun tasks() = shares.flatMap { it.tasks }

    /** Starts waiting files: all at once for the cloud model, one at a time for the Yiddish PC model, side by side. */
    private fun pump() {
        if (stopping || closed) return
        val ready = shares.filter { it.startedAt > 0 && !it.suppressFailures && !blocked(it) }.flatMap { it.tasks }
            .filter { it.state == State.WAITING }
        for (task in ready) if (!task.yiddish) startTask(task)
        if (tasks().none { it.yiddish && !it.paused && (it.state == State.DECODING || it.state == State.ACTIVE) }) {
            ready.firstOrNull { it.yiddish }?.let { startTask(it) }
        }
    }

    /** Decodes one file to 16 kHz mono PCM (at most [DECODERS] at a time). */
    private fun startTask(task: Task) {
        task.state = State.DECODING
        val app = applicationContext
        try {
            decodePool.execute {
                if (gone(task)) return@execute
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
                    ui { onDecodeFailed(task) }
                    return@execute
                }
                task.pcm = file
                task.total = file.length()
                if (gone(task)) {
                    file.delete()
                    task.pcm = null
                    return@execute
                }
                ui { onDecoded(task) }
            }
        } catch (e: RejectedExecutionException) {}
    }

    private fun onDecoded(task: Task) {
        if (gone(task)) {
            task.pcm?.delete()
            task.pcm = null
            return
        }
        val file = task.pcm ?: return
        task.total = file.length()
        task.state = State.ACTIVE
        nextPiece(task)
    }

    /** One unreadable file among several is skipped and named at the end; a lone one is an error. */
    private fun onDecodeFailed(task: Task) {
        if (gone(task)) return
        task.state = State.SKIPPED
        if (task.share.tasks.size > 1 || task.share.hasText()) {
            task.share.skipped++
            checkFinished(task.share)
        } else {
            failEnd(NOT_AUDIO, task.share)
        }
    }

    /**
     * Reads and sends the next piece of [task], or retires the file when all its pieces are done.
     * Pieces within one file stay in order; different files go at the same time.
     */
    private fun nextPiece(task: Task) {
        if (gone(task)) return
        val file = task.pcm ?: return
        if (task.done >= task.total) { taskDone(task); return }
        if (blocked(task.share)) { task.paused = true; return }
        task.paused = false
        val start = task.done
        try {
            piecePool.execute {
                if (gone(task)) return@execute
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
        if (gone(task)) return
        val wav = WavWriter.encode(piece)
        if (!task.yiddish) sendCloud(task, piece, wav)
        else sendYiddish(task, piece, wav)
    }

    private fun submitPiece(task: Task, piece: ByteArray) {
        try {
            piecePool.execute {
                if (gone(task)) return@execute
                transmit(task, piece)
            }
        } catch (e: RejectedExecutionException) {}
    }

    private fun sendCloud(task: Task, piece: ByteArray, wav: ByteArray) {
        if (gone(task)) return
        if (!CloudTranscription.ready(this)) {
            ui {
                if (gone(task)) return@ui
                if (task.share.hasText()) addFailure(task, piece, CloudTranscription.NO_KEY)
                else failEnd(CloudTranscription.NO_KEY, task.share)
            }
            return
        }
        CloudTranscription.run(applicationContext, wav, task.tries) { o ->
            ui {
                if (gone(task)) return@ui
                if (o.text != null) {
                    if (task.share.notice == null) task.share.notice = o.notice
                    pieceDone(task, piece.size, o.text, o.model)
                } else {
                    pieceFailed(task, piece, o.model, o.failure!!)
                }
            }
        }
    }

    private fun sendYiddish(task: Task, piece: ByteArray, wav: ByteArray, rechecked: Boolean = false) {
        if (gone(task)) return
        // The phone's last answer said nothing was left: ask the server again first (a renewal or a purchase since).
        if (FreeMinutes.out(this) && !rechecked) {
            Billing.sync(this) { left ->
                if (gone(task)) return@sync
                if (left) {
                    try {
                        piecePool.execute { if (!gone(task)) sendYiddish(task, piece, wav, rechecked = true) }
                    } catch (e: RejectedExecutionException) {}
                } else ui { if (!gone(task)) addFailure(task, piece, FreeMinutes.outMessage(this)) }
            }
            return
        }
        val app = applicationContext
        val install = YiddishServer.installId(app)
        val base = task.done
        // The whole file's length (16 kHz 16-bit PCM, 32,000 bytes a second), so its short last piece goes where the rest did.
        val result = YiddishServer.transcribeJob(app, wav, BuildConfig.VERSION_NAME, install, "app-share",
                task.total / 32000.0, speakersOn) { f ->
            ui { if (!gone(task)) { task.at = base + (f * piece.size).toLong(); refresh() } }
        }
        if (gone(task)) return
        ui {
            if (gone(task)) return@ui
            if (!result.text.isNullOrBlank()) {
                val seconds = Math.round(piece.size / 3200.0) / 10.0
                Analytics.track("transcribed", mapOf("model" to "yiddish-pc",
                    "seconds" to seconds, "backup_model" to false, "free_minutes" to false))
                pieceDone(task, piece.size, result.text, "yiddish-pc", if (speakersOn) Speakers.parse(result.job) else null)
            } else if (YiddishServer.isOff(result)) {
                for (t in tasks()) if (t.yiddish) {
                    t.yiddish = false
                    if (t.state != State.DONE && t.state != State.SKIPPED) t.share.notice = YiddishServer.OFF_NOTICE
                }
                // Send this piece with the cloud model too; the remaining files now go all at once.
                try {
                    piecePool.execute { if (!gone(task)) sendCloud(task, piece, wav) }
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
        if (gone(task)) return
        task.tries.waiting = !task.share.suppressFailures
        if (task.share.suppressFailures) {
            task.state = State.SKIPPED
            checkFinished(task.share)
            return
        }
        task.state = State.FAILED
        failed += FailedPiece(task, piece, message)
        // While the question about newly shared files is open, the failure waits for its answer (resume).
        if (!failureShowing && asking.isEmpty()) showFailure()
    }

    /**
     * One failure question for everything that failed. Failed files wait in [failed]; other shares keep going.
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
        for (item in items) { item.task.state = State.SKIPPED; item.task.tries.waiting = false }
        for (share in items.map { it.task.share }.distinct()) {
            if (outOfTime) {
                share.suppressFailures = true
                for (task in share.tasks) if (task.state == State.WAITING) task.state = State.SKIPPED
            }
            val active = share.tasks.any { it.state == State.DECODING || it.state == State.ACTIVE || it.state == State.WAITING }
            if (share.hasText()) share.notice = if (share.tasks.size > 1) "Only part of the files was transcribed." else "Only the first part was transcribed."
            else if (!active) drop(share)
        }
        if (shares.isEmpty()) { close(); return }
        notified = null
        resumePaused()
        for (share in shares.toList()) checkFinished(share)
        if (!stopping) resume()
    }

    private fun resumePaused() {
        if (stopping || closed) return
        for (task in tasks()) {
            if (task.paused && task.state == State.ACTIVE) {
                task.paused = false
                nextPiece(task)
            }
        }
    }

    private fun pieceDone(task: Task, pieceSize: Int, text: String?, model: String, speakers: Speakers.Piece? = null) {
        if (gone(task)) return
        val share = task.share
        if (text != null && model == "yiddish-pc") share.typedYiddish = true
        if (text != null) {
            task.texts += text.trim()
            share.model = model
            if (speakers != null) { task.turns += share.speakers.add(speakers); share.labelled = true }
            else if (text.isNotBlank()) task.turns += -1 to text.trim()
        }
        task.tries.waiting = false
        task.tries = CloudTranscription.Tries()
        task.done += pieceSize
        task.at = task.done
        if (task.done >= task.total) taskDone(task) else nextPiece(task)
        refresh()
    }

    /** The file is done: its text becomes a paragraph of its own. */
    private fun taskDone(task: Task) {
        if (gone(task)) return
        task.state = State.DONE
        task.paused = false
        if (!(task.share.keepAudio && HistoryStore.alwaysSaveAudio(this))) {
            task.pcm?.delete()
            task.pcm = null
        }
        checkFinished(task.share)
    }

    /** Delivers [share] once every file of it is done or skipped; starts the next Yiddish file if there is one. */
    private fun checkFinished(share: Share) {
        if (stopping || share.over) return
        pump()
        if (share.tasks.all { it.state == State.DONE || it.state == State.SKIPPED }) deliver(share)
    }

    /** Stop (in the box) keeps what is already transcribed. */
    private fun stop() {
        if (stopping) return
        failed.clear()
        for (share in shares.toList()) {
            if (share.hasText()) {
                share.notice = "Only the first part was transcribed."
                deliver(share)
            } else drop(share)
        }
        close()
    }

    /** Nothing is left to do or to ask. */
    private fun close() {
        if (stopping || shares.isNotEmpty() || asking.isNotEmpty()) return
        stopping = true
        finish()
    }

    /** Takes [share] off the list; its late answers are ignored. */
    private fun drop(share: Share) {
        share.over = true
        shares -= share
        for (task in share.tasks) {
            task.tries.waiting = false
            task.pcm?.delete()
            task.pcm = null
        }
    }

    /** [share]'s text goes to History and the clipboard, on its own; the other shares go on. */
    private fun deliver(share: Share) {
        if (stopping || share.over) return
        val done = share.tasks.filter { it.texts.isNotEmpty() }
        if (done.isEmpty()) {
            if (share.suppressFailures) { drop(share); close() }
            else failEnd(if (share.skipped > 0) NOT_AUDIO else NO_WORDS, share)
            return
        }
        // Speaker labels: names given earlier in History for voices alike enough (Speakers.MATCH)
        val labels = if (share.labelled) share.speakers.prints.let { p ->
            Speakers.Labels(done.map { it.turns.toList() }, p, Speakers.names(this, p))
        } else null
        val text = labels?.text() ?: done.joinToString("\n\n") { it.texts.joinToString(" ") }
        val sources = mutableListOf<File>()
        for (task in share.tasks) {
            val file = task.pcm ?: continue
            task.pcm = null
            if (share.keepAudio && task.done > 0 && HistoryStore.alwaysSaveAudio(this)) sources += file else file.delete()
        }
        drop(share)
        // Signed in to the website: the text (with its speaker labels, as History shows it) goes to its history too.
        if (share.typedYiddish) WebAccount.save(this, text, share.tasks.sumOf { it.done } / 32000.0)
        val entry = try {
            HistoryStore.add(this, text, share.model, labels?.toJson())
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
        if (share.notice == null && share.skipped > 0) share.notice = "Couldn't read the sound in ${share.skipped} of the files."
        // Android 13 and newer show their own "copied" preview.
        val message = when {
            entry == null -> "Couldn’t save to History"
            copy == TranscriptClipboard.Result.LOCKED -> "Your phone still thinks it’s locked, so nothing can be pasted. Lock and unlock it."
            copy == TranscriptClipboard.Result.FAILED -> "Couldn’t confirm the copy. Tap the text in History to retry."
            share.notice != null -> share.notice
            copy == TranscriptClipboard.Result.VERIFIED && Build.VERSION.SDK_INT < 33 -> "Copied to clipboard"
            else -> null
        }
        message?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        // Done while he was in another app, or while this screen is busy with another share: the notification
        // says so, and opens History.
        if (asking.isNotEmpty() || shares.isNotEmpty() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            ShareNotice.done(this, text, clock(share.startedUptime), entry, when (copy) {
                TranscriptClipboard.Result.LOCKED -> "Lock and unlock to paste"
                TranscriptClipboard.Result.FAILED -> "Couldn’t copy"
                else -> null
            })
        }
        // The timer goes on from the oldest share left.
        notified = null
        if (shares.isEmpty()) ShareNotice.cancelProgress(this)
        close()
        refresh()
    }

    /**
     * A failure that ends [share] (no key, unreadable lone file, no words at all). Shown on this screen
     * when it was the only one; otherwise a notification says so and the others go on.
     */
    private fun failEnd(message: String, share: Share? = null) {
        if (stopping) return
        share?.let { drop(it) }
        if (shares.isNotEmpty() || asking.isNotEmpty()) {
            if (!ShareNotice.ended(this, message)) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            notified = null
            if (shares.isEmpty()) ShareNotice.cancelProgress(this)
            refresh()
            return
        }
        stopping = true
        working = false
        if (share != null && !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) ShareNotice.problem(this, message)
        val close = { finish() }
        show(AlertDialog.Builder(this).setMessage(message).setNegativeButton("Close") { _, _ -> close() }, close)
    }

    /** Shows a failure with Try again/Close, or the subscribe sheet when time ran out. */
    private fun showProblem(message: String, retry: (() -> Unit)?, close: () -> Unit) {
        working = false
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) ShareNotice.problem(this, message)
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
        val tasks = tasks()
        val total = tasks.sumOf { it.total }
        val at = tasks.sumOf { it.at }
        val count = if (tasks.size > 1) {
            val done = tasks.count { it.state == State.DONE || it.state == State.SKIPPED }
            " ${minOf(done + 1, tasks.size)} of ${tasks.size}"
        } else ""
        return if (at > 0 && total > 0) "Transcribing$count, ${at * 100 / total}%" else "Transcribing$count..."
    }

    private fun percent(): Int? {
        val tasks = tasks()
        val total = tasks.sumOf { it.total }
        val at = tasks.sumOf { it.at }
        return if (at > 0 && total > 0) (at * 100 / total).toInt() else null
    }

    /** How long it has taken since [startedUptime], like 0:42 or 1:05:09. */
    private fun clock(startedUptime: Long): String {
        val s = (SystemClock.elapsedRealtime() - startedUptime) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    /** Updates the box's label and timer, and the notification when the label changes. */
    private fun refresh() {
        val first = shares.firstOrNull { it.startedAt > 0 }
        if (stopping || first == null) return
        val label = label()
        progress?.text = "$label   ${clock(first.startedUptime)}"
        if (working && label != notified && canHide()) {
            notified = label
            ShareNotice.progress(this, first.startedAt, label, percent())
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
