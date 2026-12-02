package com.kafkasl.phonewhisper

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * "Live transcription" with the person's own ElevenLabs key (Isaac, 2026-12-01): one recording
 * streamed to Scribe v3 Live, which writes each stretch of speech while the person keeps talking.
 * Only what [SpeechGate] lets through is sent, so silence is never sent (ElevenLabs bills every
 * second sent, silence included), and each pause is a manual commit. ElevenLabs keeps the earlier
 * words as context within a connection, so its text is typed as it comes.
 *
 * The connection opens at the first speech, so a take with no speech never connects. Listener
 * calls come on OkHttp's threads.
 */
class ElevenLabsLive(
    private val apiKey: String,
    private val language: String?,
    private val verbatim: Boolean,
    private val listener: Listener,
) {
    interface Listener {
        /** The words for one stretch of speech, and its audio (for History). */
        fun onText(text: String, pcm: ByteArray)
        /**
         * ElevenLabs' guess at the whole stretch being spoken so far, passed on the moment it comes;
         * later guesses and the final [onText] may change it. ElevenLabs answers in order, so a guess
         * is always for the stretch after the last [onText].
         */
        fun onPartial(text: String)
        /** Audio that couldn't be written. [fatal]: nothing more will work this take (a bad key, no credits). */
        fun onFailure(message: String, pcm: ByteArray, fatal: Boolean)
        /** After [finish] once every stretch is answered or failed, or right after a [fatal] failure. [sentAny]: any speech was sent. */
        fun onDone(sentAny: Boolean)
    }

    companion object {
        const val MODEL = "scribe_v3_live"
        /** How it's named in History. */
        const val HISTORY_MODEL = "elevenlabs/scribe-v3-live"
        /**
         * ElevenLabs closes a connection after 15 seconds without a message and needs audio to keep
         * it, so during a long pause 10 ms of digital silence goes out every 10 seconds (0.1% of the
         * pause is billed), keeping the earlier words as context.
         */
        private const val KEEPALIVE_MS = 10_000L
        private val KEEPALIVE = ByteArray(320)
        /** After the stop, the same wait the app gives a normal upload's answer (TranscriberClient's read timeout). */
        private const val ANSWER_WAIT_S = 70L

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).build()
        }

        /** Base64 for the audio; unit tests swap in the JVM's own (android.util.Base64 is only on phones). */
        internal var base64: (ByteArray) -> String = { Base64.encodeToString(it, Base64.NO_WRAP) }

        /** ElevenLabs' code for a picker language; "tl" is Filipino, "fil" to ElevenLabs. Null lets it guess. */
        fun languageCode(language: String): String? = when (language) {
            "auto", "yi" -> null
            "tl" -> "fil"
            else -> language
        }
    }

    private var ws: WebSocket? = null
    private val buf = ByteArrayOutputStream()
    /** Audio since the last commit, kept for History. */
    private val segment = ByteArrayOutputStream()
    /** Audio of each commit not answered yet, oldest first. */
    private val waiting = ArrayDeque<ByteArray>()
    private var lastSend = 0L
    private var sentAny = false
    private var finishing = false
    private var over = false
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()

    init {
        timer.scheduleWithFixedDelay({ keepAlive() }, 1, 1, TimeUnit.SECONDS)
    }

    /**
     * What [SpeechGate] let through from one microphone read, sent at once (Isaac, 2026-12-01: "Don't
     * add any extra delays"). ElevenLabs suggests chunks of 0.1 to 1 second; a read is shorter, which
     * it allows ("smaller chunks result in lower latency but more overhead").
     */
    @Synchronized
    fun handle(events: List<SpeechGate.Event>) {
        if (over || finishing) return
        for (e in events) when (e) {
            is SpeechGate.Audio -> {
                if (ws == null) connect()
                sentAny = true
                buf.write(e.pcm)
                segment.write(e.pcm)
            }
            SpeechGate.Commit -> {
                if (ws == null) continue
                send(if (buf.size() > 0) buf.toByteArray() else KEEPALIVE, true)
                waiting.addLast(segment.toByteArray())
                segment.reset()
            }
        }
        if (buf.size() > 0 && ws != null) send(buf.toByteArray(), false)
    }

    /** The recording stopped (after its last events): waits for the last words, then [Listener.onDone]. */
    @Synchronized
    fun finish() {
        if (over || finishing) return
        finishing = true
        if (ws == null || waiting.isEmpty()) { end(); return }
        timer.schedule({
            synchronized(this) {
                if (!over) failWaiting("ElevenLabs took too long to answer.", fatal = false)
                end()
            }
        }, ANSWER_WAIT_S, TimeUnit.SECONDS)
    }

    /** Drops the take: no more calls to the listener. */
    @Synchronized
    fun cancel() {
        over = true
        ws?.cancel()
        ws = null
        timer.shutdownNow()
    }

    private fun connect() {
        val url = StringBuilder("wss://api.elevenlabs.io/v1/speech-to-text/realtime")
            .append("?model_id=").append(MODEL)
            .append("&audio_format=pcm_16000&commit_strategy=manual")
            .append("&no_verbatim=").append(!verbatim)
        language?.let { url.append("&language_code=").append(URLEncoder.encode(it, "UTF-8")) }
        val request = Request.Builder().url(url.toString()).header("xi-api-key", apiKey).build()
        // Messages sent before the connection opens wait in OkHttp's queue.
        ws = client.newWebSocket(request, Socket())
    }

    private fun send(pcm: ByteArray, commit: Boolean) {
        val json = JSONObject()
            .put("message_type", "input_audio_chunk")
            .put("audio_base_64", base64(pcm))
            .put("commit", commit)
            .put("sample_rate", 16000)
        ws?.send(json.toString())
        buf.reset()
        lastSend = System.currentTimeMillis()
    }

    @Synchronized
    private fun keepAlive() {
        if (over || ws == null) return
        if (System.currentTimeMillis() - lastSend >= KEEPALIVE_MS) send(KEEPALIVE, false)
    }

    /** Reports every unanswered stretch, plus the one being spoken, as failed. */
    private fun failWaiting(message: String, fatal: Boolean) {
        val audio = ByteArrayOutputStream()
        waiting.forEach { audio.write(it) }
        waiting.clear()
        audio.write(segment.toByteArray())
        segment.reset()
        buf.reset()
        if (audio.size() > 0 || fatal) listener.onFailure(message, audio.toByteArray(), fatal)
    }

    private fun end() {
        if (over) return
        over = true
        ws?.close(1000, null)
        ws = null
        timer.shutdownNow()
        listener.onDone(sentAny)
    }

    private inner class Socket : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) { synchronized(this@ElevenLabsLive) {
            if (over || webSocket !== ws) return@synchronized
            val msg = try { JSONObject(text) } catch (e: Exception) { return@synchronized }
            when (val type = msg.optString("message_type")) {
                "committed_transcript" -> {
                    val audio = waiting.removeFirstOrNull() ?: ByteArray(0)
                    val words = msg.optString("text").trim()
                    if (words.isNotEmpty()) listener.onText(words, audio)
                    if (finishing && waiting.isEmpty()) end()
                }
                "partial_transcript" -> {
                    val words = msg.optString("text").trim()
                    if (words.isNotEmpty()) listener.onPartial(words)
                }
                "session_started", "warning" -> Unit
                else -> if (msg.has("error") || type.endsWith("error")) {
                    val fatal = type in setOf("auth_error", "quota_exceeded", "unaccepted_terms")
                    val message = when (type) {
                        "auth_error" -> "ElevenLabs didn't accept your API key. Check it in Transcription settings."
                        "quota_exceeded" -> "Your ElevenLabs account is out of credits."
                        "unaccepted_terms" -> "Accept ElevenLabs' terms at elevenlabs.io first."
                        else -> "ElevenLabs: " + msg.optString("error", type)
                    }
                    lost(message, fatal)
                }
            }
            Unit
        } }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { synchronized(this@ElevenLabsLive) {
            if (over || webSocket !== ws) return@synchronized
            when (response?.code) {
                401 -> lost("ElevenLabs didn't accept your API key. Check it in Transcription settings.", true)
                403 -> lost("Your ElevenLabs API key isn't allowed to use speech to text.", true)
                402 -> lost("Your ElevenLabs account is out of credits.", true)
                null -> lost("Couldn't reach ElevenLabs. Check your internet connection.", false)
                else -> lost("ElevenLabs error ${response.code}.", false)
            }
        } }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { synchronized(this@ElevenLabsLive) {
            if (over || webSocket !== ws) return@synchronized
            webSocket.close(1000, null)
            lost("ElevenLabs closed the connection" + (if (reason.isNotBlank()) ": $reason" else "."), false)
        } }
    }

    /**
     * The connection is gone. What wasn't answered is reported; unless [fatal], the next speech
     * opens a new connection (without the earlier words as context).
     */
    private fun lost(message: String, fatal: Boolean) {
        ws?.cancel()
        ws = null
        failWaiting(message, fatal)
        if (fatal || finishing) end()
    }
}
