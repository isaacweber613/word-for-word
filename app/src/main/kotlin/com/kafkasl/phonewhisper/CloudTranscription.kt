package com.kafkasl.phonewhisper

import android.content.Context
import android.util.Log
import kotlin.concurrent.thread

/**
 * One recording through the picked cloud model, and through another model when that one is busy
 * or down. Used for dictation and for audio files shared to the app (ShareActivity).
 */
object CloudTranscription {
    private const val TAG = "PhoneWhisper"
    const val NO_KEY = "Set your OpenRouter API key in the Word for Word app"

    /**
     * [text] is null when no words came back; [failure] is then the answer to report.
     * [unavailable] is the picked model when the backup model wrote the text instead.
     */
    class Outcome(val text: String?, val model: String, val unavailable: String?, val failure: TranscriberClient.Result?) {
        /** Says which model answered, when it wasn't the picked one. */
        val notice get() = unavailable?.let {
            "${TranscriberClient.titleFor(it)} was unavailable. Used ${TranscriberClient.titleFor(model)}."
        }
    }

    /**
     * What stays the same on every try at one recording, so Word for Word's server counts it once: its name [id], and the
     * compressed file and its seconds of sound the first try [sent]. After a failure it is [waiting] until Try again typed
     * it or the person let it go. While any is, every request to the server says so (X-Recording-Waiting), and the server
     * keeps what it needs to know the recording again.
     */
    class Tries {
        val id: String = java.util.UUID.randomUUID().toString()
        @Volatile internal var sent: Pair<ByteArray, Double>? = null
        internal var waiting: Boolean
            get() = this in failed
            set(on) { if (on) failed += this else failed -= this }

        internal companion object {
            private val failed: MutableSet<Tries> = java.util.Collections.synchronizedSet(HashSet())
            val anyWaiting get() = failed.isNotEmpty()
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences("phonewhisper", Context.MODE_PRIVATE)

    private val builtIn = TranscriberClient.CLOUD_MODELS.map { it.id }.toSet()

    // Switches for the latency bench (bench/README.md), to measure each change on its own.
    @Volatile internal var trimPauses = true
    @Volatile internal var uploadWhileRecording = true
    @Volatile internal var bitRate = OggOpus.BIT_RATE

    /** False when there is no OpenRouter key and this build has no free minutes. */
    fun ready(context: Context) =
        !prefs(context).getString("api_key", "").isNullOrBlank() || FreeMinutes.inUse(context)

    /**
     * Opens the connection to the server the recording will go to, while the person is still
     * speaking, so the upload doesn't spend about a second on it after they stop (Isaac's
     * 2026-11-19 upload: 967 ms connecting before the first byte went out).
     */
    fun warm(context: Context): UploadTiming? {
        val probe = if (ready(context)) TranscriberClient.warm(viaServer = FreeMinutes.inUse(context)) else null
        // A phone with no device token yet gets one while the person speaks.
        FreeMinutes.registerSoon(context)
        return probe
    }

    /** Where a recording goes and with which settings, from the app's settings now. */
    private fun targetFor(context: Context): TranscriberClient.Target {
        val p = prefs(context)
        val apiKey = p.getString("api_key", "") ?: ""
        // With no key entered, the Play build (free minutes) or any build with an access code uses Word for Word's server.
        val deviceId = if (FreeMinutes.inUse(context)) FreeMinutes.deviceId(context) else null
        val accessCode = if (deviceId != null) Access.code(context) else null
        // With free minutes, Word for Word picks the model; the picker is hidden.
        val model = if (deviceId != null) TranscriberClient.DEFAULT_MODEL
                    else p.getString("cloud_model", TranscriberClient.DEFAULT_MODEL) ?: TranscriberClient.DEFAULT_MODEL
        val verbatim = p.getBoolean("verbatim", false)
        // With Yiddish picked, Yiddish audio goes to the Yiddish model; anything else lets the model guess.
        // Builds without Yiddish takes send Yiddish to the cloud model like any language (YiddishServer.available).
        val language = (p.getString("language", "auto") ?: "auto").let { if (it == "yi" && YiddishServer.available(p)) "auto" else it }
        return TranscriberClient.Target(apiKey, model, verbatim, language, deviceId, null, accessCode)
    }

    /**
     * One dictation while it is being recorded (Isaac, 2026-12-07: "I want Word for Word to feel
     * instant"). Everything that used to wait for the stop happens while the person talks:
     *
     * - Long pauses are cut down to the quiet Silero keeps around speech (SpeechGate), so less
     *   audio is compressed, uploaded and transcribed. Until its weights are downloaded (once, in
     *   the background, 1.2 MB) a take is sent whole.
     * - The audio is compressed to Ogg Opus as it comes (OggOpus.Stream).
     * - The upload starts with the first Ogg page and each page follows as it's made
     *   (TranscriberClient.Upload), so at the stop only the last page is left to send.
     *
     * The settings are read when the take starts. [write] each piece from the microphone; then
     * [send] it, or [cancel] it.
     */
    class Take internal constructor(context: Context, private val warm: UploadTiming?, recording: String) {
        private val app = context.applicationContext
        internal val target: TranscriberClient.Target
        internal val stream: OggOpus.Stream?
        @Volatile internal var upload: TranscriberClient.Upload? = null
        @Volatile internal var stoppedNs: Long? = null
        @Volatile internal var drainMs = -1L
        @Volatile private var canceled = false

        init {
            val t = targetFor(app)
            // The app's own name for this recording, on every try at it (the upload while recording, the
            // whole file sent again, the backup model), so Word for Word's server counts it once.
            target = (if (t.viaServer) t.withToken(FreeMinutes.deviceToken(app)) else t)
                .withRecording(recording)
            // Sent while recording only as Ogg to a built-in model, and once the phone has its
            // device token (the first recording on a phone waits for Google Play the usual way).
            val needsToken = target.viaServer && FreeMinutes.available && !BuildConfig.DEBUG && target.deviceToken == null
            val live = uploadWhileRecording && ready(app) && target.model in builtIn && !needsToken
            // The weights are read on the stream's thread the first time, not here on the main thread;
            // if they can't be read, every frame counts as speech and the take goes whole.
            // Trimming a whole recording is conservative (SpeechGate.TRIM_PAUSE_FRAMES, TRIM_PAD_FRAMES):
            // only a clear pause is cut, with a generous margin, so a quiet syllable is never lost.
            val gate = if (!trimPauses) null else if (SileroVad.downloaded(app)) {
                val vad by lazy { SileroVad.weights(app)?.let { SileroVad(it) } }
                SpeechGate(minSpeechFrames = 1, pauseFrames = SpeechGate.TRIM_PAUSE_FRAMES,
                    padFrames = SpeechGate.TRIM_PAD_FRAMES) { vad?.probability(it) ?: 1f }
            } else { SileroVad.downloadSoon(app); null }
            stream = OggOpus.Stream.start(bitRate, gate, pages = if (live) ::page else null)
        }

        // End the upload before copying the full PCM for History and possible retries.
        internal var compressMs = 0L
        private val encoded by lazy {
            val start = System.nanoTime()
            val ogg = stream?.finish()
            compressMs = (System.nanoTime() - start) / 1_000_000
            upload?.let { if (ogg == null) it.cancel() else it.finish(ogg, stoppedNs) }
            ogg
        }
        internal fun finishUpload() = encoded

        /** Each Ogg page as it's made, on the stream's thread: the first one starts the upload. */
        private fun page(bytes: ByteArray, last: Boolean) {
            synchronized(this) {
                if (canceled || (last && upload == null)) return // A single page can use a known content length.
                (upload ?: TranscriberClient.Upload(target, warm).also { upload = it }).write(bytes, last)
            }
        }

        fun write(pcm: ByteArray, n: Int) { stream?.write(pcm, n) }

        /** Throws the take away: nothing more is compressed, and an upload already started is dropped unfinished. */
        fun cancel() {
            synchronized(this) { canceled = true }
            stream?.cancel()
            upload?.cancel()
        }
    }

    /** Starts a dictation take (see [Take]). [recording] is its name on every try ([Recording.id]). */
    fun begin(context: Context, warm: UploadTiming? = null, recording: String = java.util.UUID.randomUUID().toString()) =
        Take(context, warm, recording)

    /**
     * Transcribes a recording made with [take] (null for one made without, like after the Yiddish
     * PC was off). [pcm] is all of it, 16 kHz, 16-bit mono with no header; it goes as WAV only if
     * the Ogg can't be used.
     */
    fun send(context: Context, pcm: ByteArray, take: Take?, callback: (Outcome) -> Unit) =
        run(context, pcm.size.toLong(), { WavWriter.encode(pcm) }, take, null, callback)

    /**
     * The same for a dictation's [rec]. A later try, without its [take], sends the same compressed file under the same
     * name, so a recording the server already typed, whose answer never arrived, isn't counted again (review 2026-12-23).
     */
    fun send(context: Context, rec: Recording, take: Take?, callback: (Outcome) -> Unit) =
        run(context, rec.size, { WavWriter.encode(rec.pcm()) }, take, rec.tries, callback)

    /** [wav] is 16 kHz, 16-bit mono, as WavWriter makes it; compressed here before it's sent. Give a later try the same [tries]. */
    fun run(context: Context, wav: ByteArray, tries: Tries = Tries(), callback: (Outcome) -> Unit) =
        run(context, wav.size - 44L, { wav }, null, tries, callback)

    private fun run(context: Context, pcmBytes: Long, wavOf: () -> ByteArray, take: Take?, tries: Tries?,
                    callback: (Outcome) -> Unit) {
        // A recording made without a take (a shared file, or after the Yiddish PC was off) gets its own name too.
        var target = take?.target ?: targetFor(context).withRecording(tries?.id ?: java.util.UUID.randomUUID().toString())
        val model = target.model
        val deviceId = target.deviceId
        // Audio length to a tenth of a second (32,000 bytes a second), for usage stats.
        val seconds = Math.round(pcmBytes / 3200.0) / 10.0
        val wav by lazy(wavOf)

        // Built-in models take the much smaller Ogg Opus (see OggOpus); custom model IDs get WAV.
        // A model that refuses the Ogg audio (HTTP 400) gets the same recording as WAV.
        var ogg: ByteArray? = null
        var compressMs = 0L
        var sentSeconds = seconds
        // The upload made while recording: the first try at the picked model, once.
        var streamed: TranscriberClient.Upload? = null
        fun sendWav(m: String, cb: (TranscriberClient.Result) -> Unit) =
            TranscriberClient.transcribe(target.withModel(m), wav, "wav", cb)
        fun send(m: String, cb: (TranscriberClient.Result) -> Unit) {
            val small = ogg
            if (small == null || m !in builtIn) return sendWav(m, cb)
            // [buffered] counts the tries with the whole file in hand (raw Ogg while the server takes it, else JSON): a
            // second one only when the first was raw and the server turned out not to take it.
            fun attempt(r: TranscriberClient.Result, buffered: Int) {
                when (r.retry) {
                    // The model refused the Ogg audio.
                    TranscriberClient.Retry.WAV -> { Log.i(TAG, "$m refused Ogg audio; sending WAV"); sendWav(m, cb) }
                    // The upload sent while recording was refused shape-wise (411 Length Required, a server that no
                    // longer takes raw Ogg, a dropped connection): the same recording goes again, buffered, small.
                    TranscriberClient.Retry.BUFFERED_OGG -> if (buffered >= 2) cb(r) else {
                        Log.i(TAG, "The upload sent while recording failed (${r.code ?: "no answer"}); sending it again")
                        TranscriberClient.transcribe(target.withModel(m), small, "ogg") { attempt(it, buffered + 1) }
                    }
                    TranscriberClient.Retry.NONE -> cb(r)
                }
            }
            val first = streamed?.takeIf { m == model }
            streamed = null
            if (first == null) return TranscriberClient.transcribe(target.withModel(m), small, "ogg") { attempt(it, 0) }
            first.result { attempt(it, 0) }
        }

        fun done(text: String, used: String, picked: String = model) {
            Analytics.track("transcribed", mapOf("model" to used, "seconds" to seconds,
                "backup_model" to (used != picked), "free_minutes" to (deviceId != null),
                // How long the phone took to shrink the recording after the stop, and how much of it
                // went (the rest was long pauses cut down).
                "compress_ms" to compressMs, "sent_seconds" to sentSeconds,
                "mic_drain_ms" to (take?.drainMs ?: -1),
                "stop_to_result_ms" to (take?.stoppedNs?.let { (System.nanoTime() - it) / 1_000_000 } ?: -1)))
            callback(Outcome(text, used, picked.takeIf { it != used }, null))
        }

        // Through Word for Word's server (free minutes or the subscription), the server picks the
        // model and tries its backups itself (Isaac's Models page). When the server says nothing is
        // left, the phone's Google Play purchases are sent again once, in case the subscription just
        // renewed or was bought on another phone, and the recording goes again if time is left.
        fun viaServer(result: TranscriberClient.Result, retried: Boolean) {
            if (result.errorCode == "device_unverified" && !retried) {
                // The server no longer takes this phone's device token: ask Google Play again, once.
                thread {
                    val token = FreeMinutes.register(context, again = true)
                    target = target.withToken(token)
                    if (token != null) send(model) { viaServer(it, true) } else callback(Outcome(null, model, null, result))
                }
            } else if (!result.text.isNullOrBlank()) {
                FreeMinutes.remember(context, out = false)
                done(result.text, result.servedBy ?: model, result.servedBy ?: model)
            } else if (result.errorCode in FreeMinutes.OUT_CODES) {
                FreeMinutes.noTimeLeft(context, result.errorCode)
                if (Billing.available && !retried) {
                    Billing.sync(context) { left ->
                        if (left) send(model) { viaServer(it, true) } else callback(Outcome(null, model, null, result))
                    }
                } else {
                    callback(Outcome(null, model, null, result))
                }
            } else {
                callback(Outcome(null, result.servedBy ?: model, null, result))
            }
        }

        // Finishing the Ogg takes a moment, so it runs off the main thread; replies already come on OkHttp's.
        thread {
            val t = System.nanoTime()
            val stream = take?.stream
            // A take's stream already has everything but the last moments. It has nothing when its
            // gate heard no speech at all: the whole recording then goes as WAV, so a word Silero
            // missed still reaches the model.
            val before = tries?.sent
            ogg = if (stream != null) take.finishUpload() else before?.first ?: OggOpus.encode(wav, bitRate)
            compressMs = if (stream != null) take.compressMs else (System.nanoTime() - t) / 1_000_000
            if (stream != null && ogg != null) {
                sentSeconds = Math.round(stream.samplesKept / 1600.0) / 10.0
                streamed = take.upload
            } else if (before != null) sentSeconds = before.second
            ogg?.let { tries?.sent = it to sentSeconds }
            Log.i(TAG, "Compressed $pcmBytes bytes to ${ogg?.size ?: 0} in $compressMs ms (${sentSeconds} s of $seconds s sent)")
            if (deviceId != null) {
                // Usually saved long ago; only the first recording on a phone waits for Google Play here.
                if (target.deviceToken == null) target = target.withToken(FreeMinutes.register(context))
                send(model) { viaServer(it, false) }
                return@thread
            }
            send(model) { result ->
                if (!result.text.isNullOrBlank()) {
                    done(result.text, model)
                } else if (TranscriberClient.shouldTryAnotherModel(result.code, result.detail)) {
                    // The chosen model is busy or down: send the same recording to another model right away.
                    val backup = TranscriberClient.fallbackFor(model)
                    Log.i(TAG, "$model failed (${result.code}), trying $backup")
                    send(backup) { second ->
                        Log.i(TAG, "$backup answered: ${if (!second.text.isNullOrBlank()) "text" else second.code?.let { "error $it" } ?: "no text"}")
                        if (!second.text.isNullOrBlank()) done(second.text, backup)
                        else callback(Outcome(null, model, null, if (second.error == null && second.text != null) second else result))
                    }
                } else {
                    callback(Outcome(null, model, null, result))
                }
            }
        }
    }

    /** Counts a failed transcription. True when the model answered but heard no words. */
    fun trackFailure(model: String, result: TranscriberClient.Result): Boolean {
        val heardNothing = result.error == null && result.text != null
        Analytics.track("transcription_failed", mapOf(
            "model" to model,
            "reason" to if (heardNothing) "no_words" else "error",
            "http_code" to (result.code ?: 0)))
        return heardNothing
    }
}
