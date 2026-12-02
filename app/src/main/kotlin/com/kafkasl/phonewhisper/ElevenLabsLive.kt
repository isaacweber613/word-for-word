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
 * streamed to Scribe v3 Live, with ElevenLabs' own defaults (Isaac: "I want to kind of use
 * ElevenLabs defaults"). Everything the microphone hears is sent as it's read, silence included,
 * and ElevenLabs' own pause detection (`commit_strategy=vad`, its default settings) decides when a
 * stretch of speech is done. Its guesses ([Listener.onPartial]) and final words ([Listener.onText])
 * are passed on the moment they come. ElevenLabs keeps the earlier words as context within a
 * connection. Silence is billed ($0.22/hour); skipping it is only for the OpenRouter pieces
 * (PauseSplitter), which aren't live.
 *
 * Listener calls come on OkHttp's threads.
 */
class ElevenLabsLive(
    private val apiKey: String,
    private val language: String?,
    private val verbatim: Boolean,
    private val listener: Listener,
) {
    interface Listener {
        /** The final words for one stretch of speech, and the audio since the last final words (for History). */
        fun onText(text: String, pcm: ByteArray)
        /**
         * ElevenLabs' guess at the whole stretch being spoken so far, passed on the moment it comes;
         * later guesses and the final [onText] may change it. ElevenLabs answers in order, so a guess
         * is always for the stretch after the last [onText].
         */
        fun onPartial(text: String)
        /** Audio that couldn't be written; the take then ends. [fatal]: a bad key or no credits, so later takes will fail too. */
        fun onFailure(message: String, pcm: ByteArray, fatal: Boolean)
        /** After [finish] once the last words are in, or right after a failure. [anyWords]: any words came. */
        fun onDone(anyWords: Boolean)
    }

    companion object {
        const val MODEL = "scribe_v3_live"
        /** How it's named in History. */
        const val HISTORY_MODEL = "elevenlabs/scribe-v3-live"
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
    /** Audio since the last final words, kept for History. */
    private val segment = ByteArrayOutputStream()
    /** A guess came after the last final words: speech that ElevenLabs hasn't finished. */
    private var unfinished = false
    private var anyWords = false
    private var finishing = false
    private var over = false
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()

    /** Opens the connection; call when the recording starts, so it's ready by the first word. */
    @Synchronized
    fun start() {
        if (over || ws != null) return
        val url = StringBuilder("wss://api.elevenlabs.io/v1/speech-to-text/realtime")
            .append("?model_id=").append(MODEL)
            .append("&audio_format=pcm_16000&commit_strategy=vad")
            .append("&no_verbatim=").append(!verbatim)
        language?.let { url.append("&language_code=").append(URLEncoder.encode(it, "UTF-8")) }
        val request = Request.Builder().url(url.toString()).header("xi-api-key", apiKey).build()
        // Audio sent before the connection opens waits in OkHttp's queue.
        ws = client.newWebSocket(request, Socket())
    }

    /** One microphone read, sent at once (Isaac: "Don't add any extra delays"). */
    @Synchronized
    fun audio(pcm: ByteArray, length: Int) {
        if (over || finishing || length <= 0) return
        if (ws == null) start()
        segment.write(pcm, 0, length)
        send(pcm.copyOf(length), false)
    }

    /**
     * The recording stopped. Speech ElevenLabs hasn't finished is committed, and its final words
     * awaited; then [Listener.onDone].
     */
    @Synchronized
    fun finish() {
        if (over || finishing) return
        finishing = true
        if (ws == null || !unfinished) { end(); return }
        // 10 ms of silence carries the commit.
        send(ByteArray(320), true)
        timer.schedule({
            synchronized(this) {
                if (!over) fail("ElevenLabs took too long to answer.", fatal = false)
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

    private fun send(pcm: ByteArray, commit: Boolean) {
        val json = JSONObject()
            .put("message_type", "input_audio_chunk")
            .put("audio_base_64", base64(pcm))
            .put("commit", commit)
            .put("sample_rate", 16000)
        ws?.send(json.toString())
    }

    /** Reports the audio of the unfinished stretch as failed. */
    private fun fail(message: String, fatal: Boolean) {
        val audio = segment.toByteArray()
        segment.reset()
        unfinished = false
        if (audio.isNotEmpty() || fatal) listener.onFailure(message, audio, fatal)
    }

    private fun end() {
        if (over) return
        over = true
        ws?.close(1000, null)
        ws = null
        timer.shutdownNow()
        listener.onDone(anyWords)
    }

    private inner class Socket : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) { synchronized(this@ElevenLabsLive) {
            if (over || webSocket !== ws) return@synchronized
            val msg = try { JSONObject(text) } catch (e: Exception) { return@synchronized }
            when (val type = msg.optString("message_type")) {
                "committed_transcript" -> {
                    val words = msg.optString("text").trim()
                    val audio = segment.toByteArray()
                    segment.reset()
                    unfinished = false
                    if (words.isNotEmpty()) { anyWords = true; listener.onText(words, audio) }
                    if (finishing) end()
                }
                "partial_transcript" -> {
                    val words = msg.optString("text").trim()
                    if (words.isNotEmpty()) { unfinished = true; listener.onPartial(words) }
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

    /** The connection is gone: the unfinished stretch is reported, and the take ends (the recording stops). */
    private fun lost(message: String, fatal: Boolean) {
        ws?.cancel()
        ws = null
        fail(message, fatal)
        end()
    }
}
