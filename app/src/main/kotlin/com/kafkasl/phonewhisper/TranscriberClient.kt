package com.kafkasl.phonewhisper

import android.util.Base64
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Sends recorded audio to OpenRouter's speech-to-text endpoint and returns the
 * transcript exactly as the model wrote it. No cleanup or rewording happens here.
 */
object TranscriberClient {
    /**
     * [code] and [detail] are OpenRouter's HTTP status and own error text for a failed answer;
     * null for success or no connection.
     */
    data class Result(val text: String?, val error: String?, val code: Int? = null, val detail: String? = null,
                      /** Word for Word's server's own error code, like "free_minutes_used". */
                      val errorCode: String? = null,
                      /** The model Word for Word's server picked and that answered (its X-Model header). */
                      val servedBy: String? = null,
                      /** How a failed request may be tried again (see [retryFor]); [Retry.NONE] when it can't. */
                      val retry: Retry = Retry.NONE,
                      /** A Yiddish shared file's whole answer (its words and speakers; [Speakers.parse]). */
                      val job: org.json.JSONObject? = null)

    /**
     * How a failed request may be tried again: as the whole file, buffered (its streamed or raw Ogg shape wasn't
     * accepted), as WAV (the model refused the Ogg audio), or not at all.
     */
    enum class Retry { NONE, BUFFERED_OGG, WAV }
    data class CloudModel(
        val id: String,
        val name: String,
        val company: String,
        val price: String,
        val details: String
    ) {
        val title get() = "$name ($company)"
    }

    const val DEFAULT_MODEL = "microsoft/mai-transcribe-2"

    val CLOUD_MODELS = listOf(
        CloudModel("microsoft/mai-transcribe-2", "MAI-Transcribe 2", "Microsoft", "\$0.10/hour",
            "Most accurate of the three tested (2.0% word errors on the Artificial Analysis benchmark) and the fastest, " +
            "about half a second per clip. Has its own verbatim switch, which Verbatim mode turns on; off asks it for clean text.\n\n" +
            "Still a preview. The \$0.10/hour price is a launch promotion through December 31, 2026."),
        CloudModel("openai/gpt-transcribe", "GPT Transcribe", "OpenAI", "\$0.27/hour",
            "OpenAI's speech-to-text model, released August 2026. Has no verbatim switch, " +
            "so it decides on its own whether to keep \"um\" and \"uh.\""),
        CloudModel("mistralai/voxtral-mini-transcribe-3-0", "Voxtral Mini Transcribe 3", "Mistral", "\$0.21/hour",
            "Close second on accuracy (2.2% word errors) and about as fast, around half a second to 1 second per clip. " +
            "Kept every \"um\" and repeated word in testing. Released October 2026."),
        CloudModel("elevenlabs/scribe-v2", "Scribe v2", "ElevenLabs", "\$0.22/hour",
            "Close second on accuracy (2.2% word errors) but slower, about 1.5 seconds per clip. " +
            "Verbatim by default; Verbatim mode off asks it for clean text. Writes times with :00, so \"six\" becomes \"6:00.\"")
    )

    /** Spoken-language choices besides "auto", where the model guesses, by ISO-639-1 code. */
    val LANGUAGES = linkedMapOf(
        "af" to "Afrikaans", "ar" to "Arabic", "hy" to "Armenian", "az" to "Azerbaijani",
        "be" to "Belarusian", "bn" to "Bengali", "bs" to "Bosnian", "bg" to "Bulgarian",
        "ca" to "Catalan", "zh" to "Chinese", "hr" to "Croatian", "cs" to "Czech",
        "da" to "Danish", "nl" to "Dutch", "en" to "English", "et" to "Estonian",
        "tl" to "Filipino", "fi" to "Finnish", "fr" to "French", "gl" to "Galician",
        "de" to "German", "el" to "Greek", "gu" to "Gujarati", "he" to "Hebrew",
        "hi" to "Hindi", "hu" to "Hungarian", "is" to "Icelandic", "id" to "Indonesian",
        "it" to "Italian", "ja" to "Japanese", "kn" to "Kannada", "kk" to "Kazakh",
        "ko" to "Korean", "lv" to "Latvian", "lt" to "Lithuanian", "mk" to "Macedonian",
        "ms" to "Malay", "ml" to "Malayalam", "mr" to "Marathi", "ne" to "Nepali",
        "no" to "Norwegian", "fa" to "Persian", "pl" to "Polish", "pt" to "Portuguese",
        "pa" to "Punjabi", "ro" to "Romanian", "ru" to "Russian", "sr" to "Serbian",
        "sk" to "Slovak", "sl" to "Slovenian", "es" to "Spanish", "sw" to "Swahili",
        "sv" to "Swedish", "ta" to "Tamil", "te" to "Telugu", "th" to "Thai",
        "tr" to "Turkish", "uk" to "Ukrainian", "ur" to "Urdu", "vi" to "Vietnamese",
        "cy" to "Welsh", "yi" to "Yiddish",
    )

    /*
     * Which picker languages each model accepts, from each company's published list
     * (checked 2026-11-06). MAI-Transcribe 2: Microsoft's table of 60 (Norwegian is "nb",
     * Filipino "fil"). Voxtral: the 45 named in Mistral's launch post (Mistral says 50 but
     * doesn't list them all). Scribe v2: ElevenLabs' list; it also took "yi" in testing.
     * GPT Transcribe: OpenAI publishes no list; tested 2026-11-05, it rejects Yiddish with
     * error 400 and writes Yiddish best with Hebrew set, so Yiddish sends "he".
     * If a model still refuses a language, the request is sent again without one (see transcribe).
     */
    private val MAI = setOf("af", "ar", "az", "bg", "bn", "bs", "ca", "cs", "da", "de", "el", "en", "es",
        "et", "fa", "fi", "tl", "fr", "gl", "gu", "he", "hi", "hu", "hy", "id", "is", "it", "ja", "kk", "kn",
        "ko", "lt", "lv", "mk", "ml", "mr", "ms", "no", "ne", "nl", "pa", "pl", "pt", "ro", "ru", "sk", "sl",
        "sv", "sw", "ta", "te", "th", "tr", "uk", "ur", "vi", "zh")
    private val VOXTRAL = setOf("ar", "bn", "bg", "ca", "zh", "cs", "da", "nl", "en", "et", "fi", "fr", "de",
        "el", "gu", "hi", "hu", "is", "id", "it", "ja", "kn", "ko", "lv", "lt", "mk", "ms", "ml", "mr", "no",
        "fa", "pl", "pt", "ro", "ru", "sk", "sl", "es", "sv", "tl", "te", "th", "tr", "uk", "vi")

    fun languagesFor(model: String): List<String> = LANGUAGES.keys.filter { languageCode(model, it) != null }

    /** The code sent to [model] for the picked [language], or null to let the model guess. */
    fun languageCode(model: String, language: String): String? {
        if (language !in LANGUAGES) return null
        return when (model) {
            "microsoft/mai-transcribe-2" -> when (language) {
                !in MAI -> null
                "no" -> "nb"
                "tl" -> "fil"
                else -> language
            }
            "mistralai/voxtral-mini-transcribe-3-0" -> language.takeIf { it in VOXTRAL }
            // Every picker language is on ElevenLabs' list.
            "elevenlabs/scribe-v2" -> if (language == "tl") "fil" else language
            "openai/gpt-transcribe" -> if (language == "yi") "he" else language
            else -> null
        }
    }

    /** Shown in the app for a model ID: the friendly name for a built-in model, the raw ID for a custom one. */
    /**
     * Errors where another model may still work: the model is missing (OpenRouter answers 400
     * "Model ... does not exist"), busy, timed out, or its company's servers failed. Not key,
     * credit, or recording-size errors, which hit every model.
     */
    fun shouldTryAnotherModel(code: Int?, detail: String? = null) =
        code == 404 || code == 408 || code == 429 || (code != null && code in 500..599) ||
        (code == 400 && detail?.contains("does not exist", ignoreCase = true) == true)

    /** The model to try when [failed] doesn't answer: the first built-in model that isn't [failed]. */
    fun fallbackFor(failed: String) = CLOUD_MODELS.first { it.id != failed }.id

    fun titleFor(id: String) = CLOUD_MODELS.firstOrNull { it.id == id }?.title ?: id

    fun summaryFor(id: String) = CLOUD_MODELS.firstOrNull { it.id == id }
        ?.let { "${it.title} · ${it.price}" } ?: "Custom: $id"

    // Where recordings go. The speed test (androidTest) points these at a server on the phone.
    internal var serverUrl = BuildConfig.SERVICE_URL + "/v1/transcriptions"
    internal var openRouterUrl = "https://openrouter.ai/api/v1/audio/transcriptions"

    // Use OkHttp's standard pool, timeouts and connection recovery for warm-up and
    // the initial streamed upload. The server recognizes a retry by recording ID.
    internal val client = OkHttpClient()

    // The Worker can spend 55 s trying models. Allow the full response on the final
    // upload, shared files and direct API calls (no server-side billing deduplication).
    // Keep shared batches parallel without queueing microphone requests behind them.
    internal val fullResponseClient = client.newBuilder()
        .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 32 })
        .readTimeout(70, TimeUnit.SECONDS)
        .build()

    fun parseResponse(json: String): Result = try {
        val obj = JSONObject(json)
        when {
            obj.has("text") -> Result(obj.getString("text"), null)
            obj.has("error") -> Result(null, obj.getJSONObject("error").optString("message", "Unknown error"))
            else -> Result(null, "Unknown response")
        }
    } catch (e: Exception) {
        Result(null, e.message ?: "Parse error")
    }

    /**
     * Each provider's switch for keeping fillers ("um", "uh"), repeats, and false
     * starts. Verbatim turns it on; cleaning turns it off. OpenRouter forwards only
     * the block for the provider that serves the request, so listing several is safe.
     */
    private fun styleOptions(verbatim: Boolean): JSONObject = JSONObject()
        // Microsoft (MAI-Transcribe): verbatim vs clean style switch. Its default is
        // verbatim, so Verbatim mode off has to ask for clean explicitly.
        .put("azure", JSONObject().put("enhancedMode",
            JSONObject().put("modelOptions", JSONObject().put("transcribeStyle",
                if (verbatim) "verbatim" else "clean"))))
        // ElevenLabs (Scribe): verbatim is its default too
        .put("elevenlabs", JSONObject().put("no_verbatim", !verbatim))
        // Deepgram (Nova): strips "uh" and "um" unless asked to keep them
        .put("deepgram", JSONObject().put("filler_words", verbatim))
        // AssemblyAI (Universal): removes fillers unless disfluencies is on
        .put("assemblyai", JSONObject().put("disfluencies", verbatim))

    /**
     * Built-in models with a switch that removes fillers. Custom model IDs keep the
     * old behavior: no options are sent with verbatim off, so they use their default.
     */
    private val CLEAN_SWITCH_MODELS = setOf(
        "microsoft/mai-transcribe-2",
        "elevenlabs/scribe-v2",
    )

    fun buildBody(audio: ByteArray, model: String, verbatim: Boolean, language: String = "auto",
                  format: String = "wav"): String =
        buildBodyJson(Base64.encodeToString(audio, Base64.NO_WRAP), model, verbatim, language, format).toString()

    /** The request body, separate from Android's Base64 encoder so it can be unit tested. */
    internal fun buildBodyJson(audioBase64: String, model: String, verbatim: Boolean,
                               language: String = "auto", format: String = "wav"): JSONObject {
        val body = JSONObject()
            .put("model", model)
            .put("input_audio", JSONObject().put("data", audioBase64).put("format", format))
        languageCode(model, language)?.let { body.put("language", it) }
        if (verbatim || model in CLEAN_SWITCH_MODELS) {
            body.put("provider", JSONObject().put("options", styleOptions(verbatim)))
        }
        return body
    }

    /**
     * Word for Word's server says it takes the recording as raw Ogg (an "audio/ogg" body with the
     * settings in an X-Options header) instead of base64 in JSON, a quarter fewer bytes to upload.
     * The production Worker accepts Ogg even before [warm] answers. Older servers fall back to JSON.
     */
    @Volatile internal var serverTakesOgg = true

    /**
     * A tiny request to the host [transcribe] will use, so its connection is open and ready when
     * the recording is (see CloudTranscription.warm). The answer, often 404, is ignored, except
     * that Word for Word's server says there whether it takes raw Ogg ([serverTakesOgg]).
     */
    fun warm(viaServer: Boolean): UploadTiming {
        val url = if (viaServer) serverUrl else openRouterUrl
        val timing = UploadTiming(if (viaServer) "server" else "openrouter", "", "head")
        val probe = client.newBuilder().eventListener(timing).build()
        probe.newCall(Request.Builder().url(url).head().build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                if (viaServer) serverTakesOgg = response.header("X-Accepts-Audio")?.split(",")?.any { it.trim() == "ogg" } == true
                response.close()
            }
        })
        return timing
    }

    // HTTP/2 can put the audio on the same stalled socket as the HEAD. Choose once
    // when the first page is ready, without waiting or sending a second upload.
    internal fun uploadClient(base: OkHttpClient, warm: UploadTiming?): OkHttpClient {
        if (warm?.waitingOnReusedHttp2 != true) return base
        // Keep all client settings. This pool retains no idle sockets, but OkHttp
        // still requires a positive keep-alive duration.
        return base.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.NANOSECONDS)).build()
    }

    /**
     * Who a recording goes to, and how it's described to them. [recordingId] is the app's own name for the recording
     * (a UUID): Word for Word's server counts one recording once, however many tries at it arrive (the upload while
     * recording, the whole file sent again, the backup model), so a dropped answer never charges twice.
     */
    class Target(val apiKey: String, val model: String, val verbatim: Boolean, val language: String,
                 val deviceId: String? = null, val deviceToken: String? = null, val accessCode: String? = null,
                 val recordingId: String? = null) {
        val viaServer get() = deviceId != null
        fun withLanguage(l: String) = Target(apiKey, model, verbatim, l, deviceId, deviceToken, accessCode, recordingId)
        fun withModel(m: String) = Target(apiKey, m, verbatim, language, deviceId, deviceToken, accessCode, recordingId)
        fun withToken(token: String?) = Target(apiKey, model, verbatim, language, deviceId, token, accessCode, recordingId)
        fun withRecording(id: String) = Target(apiKey, model, verbatim, language, deviceId, deviceToken, accessCode, id)
    }

    /** The header that names the recording to Word for Word's server, or null (OpenRouter, or no ID). */
    internal fun recordingHeader(t: Target): String? = t.recordingId?.takeIf { t.viaServer }

    private fun requestFor(t: Target): Request.Builder {
        val builder = Request.Builder()
        if (t.viaServer) {
            builder.url(serverUrl).header("X-Device-Id", t.deviceId!!)
            t.deviceToken?.let { builder.header("X-Device-Token", it) }
            t.accessCode?.let { builder.header("X-Access-Code", it) }
            recordingHeader(t)?.let { builder.header("X-Recording-Id", it) }
            if (CloudTranscription.Tries.anyWaiting) builder.header("X-Recording-Waiting", "1")
        } else {
            builder.url(openRouterUrl)
                .header("Authorization", "Bearer ${t.apiKey}")
                .header("X-Title", "Word for Word")
        }
        return builder
    }

    /** Raw Ogg to Word for Word's server when it takes it; JSON with base64 everywhere else. */
    private fun raw(t: Target, format: String) = t.viaServer && format == "ogg" && serverTakesOgg

    /** The settings sent with a raw Ogg body: the JSON body without the audio. */
    internal fun options(t: Target) = buildBodyJson("", t.model, t.verbatim, t.language, "ogg")
        .apply { remove("input_audio") }.toString()

    /**
     * The JSON body split around the audio, so the base64 can be streamed into the middle: the
     * part before the audio's first character and the part after its last.
     */
    internal fun bodyAround(t: Target, format: String): Pair<String, String> {
        val mark = "WFWAUDIOMARK"
        val json = buildBodyJson(mark, t.model, t.verbatim, t.language, format).toString()
        val at = json.indexOf(mark)
        return json.substring(0, at) to json.substring(at + mark.length)
    }

    fun transcribe(t: Target, audio: ByteArray, format: String, callback: (Result) -> Unit) {
        val builder = requestFor(t)
        val rawSent = raw(t, format)
        val request = if (rawSent) {
            builder.header("X-Options", options(t)).post(audio.toRequestBody("audio/$format".toMediaType())).build()
        } else {
            builder.post(buildBody(audio, t.model, t.verbatim, t.language, format).toRequestBody("application/json".toMediaType())).build()
        }
        send(t, fullResponseClient.timedCall(request, t.timing(format)), false, rawSent, callback) { retry ->
            transcribe(retry, audio, format, callback)
        }
    }

    /**
     * An upload that starts while the person is still talking (CloudTranscription.Take): the
     * request goes out with the first Ogg page and each later page follows as it's made, so when
     * they stop only the last page is left to send. [write] the pages in order, then [finish] with
     * the whole file (kept for a second try), or [cancel].
     */
    class Upload internal constructor(t: Target, warm: UploadTiming?) {
        private val timing = t.timing("ogg", streamed = true)
        private val body: StreamBody
        private val call: Call
        @Volatile private var full: ByteArray? = null
        private var result: Result? = null
        private var then: ((Result) -> Unit)? = null

        init {
            val builder = requestFor(t)
            val rawSent = raw(t, "ogg")
            body = if (rawSent) {
                builder.header("X-Options", options(t))
                StreamBody("audio/ogg".toMediaType(), "", "", base64 = false)
            } else {
                val (before, after) = bodyAround(t, "ogg")
                StreamBody("application/json".toMediaType(), before, after, base64 = true)
            }
            val http = if (t.viaServer) client else fullResponseClient
            call = uploadClient(http, warm).timedCall(builder.post(body).build(), timing)
            send(t, call, true, rawSent, ::answered) { retry ->
                // The model refused the language: the whole file again, letting it guess.
                val again = full
                if (again != null) transcribe(retry, again, "ogg", ::answered)
                else answered(Result(null, "The model refused the language."))
            }
        }

        fun write(page: ByteArray, last: Boolean) = body.put(page, last)

        /** Ends the upload; [ogg] is the whole file, for the retry when the model refuses the language. */
        fun finish(ogg: ByteArray, stoppedNs: Long?) {
            full = ogg
            timing.stoppedNs = stoppedNs
            body.end()
        }

        fun cancel() { body.abort(); call.cancel() }

        /** Calls [callback] once with the answer, when it comes (or now, if it came already). */
        fun result(callback: (Result) -> Unit) {
            val r = synchronized(this) { result ?: run { then = callback; null } } ?: return
            callback(r)
        }

        private fun answered(r: Result) {
            val cb = synchronized(this) { result = r; then } ?: return
            cb(r)
        }
    }

    /** Each step's time goes to the usage stats (UploadTiming), to find where slow uploads stall. */
    private fun Target.timing(format: String, streamed: Boolean = false) =
        UploadTiming(if (viaServer) "server" else "openrouter", model, format, streamed)

    private fun OkHttpClient.timedCall(request: Request, timing: UploadTiming) =
        newBuilder().eventListener(timing).build().newCall(request)

    /** Answers that mean raw Ogg isn't taken (a server from before it, or a proxy in front): the whole file goes again as JSON. */
    private val RAW_REJECTED = setOf(405, 415, 501)

    /**
     * How [r], an answer to a request that streamed its body in pieces ([streamed]) and/or sent raw Ogg ([rawSent]), may be
     * tried again (review 2026-12-07): 411 means the pieces weren't accepted (no length up front), and a server that no
     * longer takes raw Ogg says so with 405, 415 or 501, or with an answer that isn't JSON. Both go again as the whole
     * file, buffered, which has its length and the server's own JSON. 400 is the model refusing the Ogg audio: WAV.
     */
    internal fun retryFor(r: Result, streamed: Boolean, rawSent: Boolean): Retry = when {
        r.code == 411 && streamed -> Retry.BUFFERED_OGG
        rawSent && (r.code in RAW_REJECTED || r.detail?.contains("isn't valid JSON") == true) -> Retry.BUFFERED_OGG
        r.code == null && streamed -> Retry.BUFFERED_OGG
        r.code == 400 -> Retry.WAV
        else -> Retry.NONE
    }

    private fun send(t: Target, call: Call, streamed: Boolean, rawSent: Boolean, callback: (Result) -> Unit,
                     languageRetry: (Target) -> Unit) {
        val languageSent = languageCode(t.model, t.language) != null
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) =
                callback(Result(null, if (t.viaServer) serverNetworkError(e) else networkError(e),
                    retry = if (streamed) Retry.BUFFERED_OGG else Retry.NONE))
            override fun onResponse(call: Call, response: Response) {
                // Once headers arrive, OkHttp delivers body read errors here, not to onFailure.
                val body = try { response.use { it.body.string() } } catch (e: IOException) {
                    return onFailure(call, e)
                }
                val notJson = body.contains("isn't valid JSON")
                if (languageSent && (response.code == 400 || response.code == 422) &&
                    !body.contains("does not exist") && !notJson) {
                    // The model refused the language: send again and let it guess.
                    languageRetry(t.withLanguage("auto"))
                } else if (response.isSuccessful) {
                    callback(parseResponse(body).copy(servedBy = response.header("X-Model")))
                } else {
                    // A body streamed in pieces (411: no length up front) or raw Ogg the server no longer takes (rolled back, or
                    // a proxy): this recording goes again as the whole file, buffered JSON, and later uploads too.
                    if (rawSent && (notJson || response.code in RAW_REJECTED || (streamed && response.code == 411))) serverTakesOgg = false
                    val detail = parseResponse(body).error
                    val message = if (t.viaServer) serverError(response.code, body, detail, t.model)
                                  else httpError(response.code, detail, t.model)
                    val errorCode = try { JSONObject(body).getJSONObject("error").optString("code") } catch (e: Exception) { "" }
                    val failed = Result(null, message, response.code, detail, errorCode.ifBlank { null }, response.header("X-Model"))
                    callback(failed.copy(retry = retryFor(failed, streamed, rawSent)))
                }
            }
        })
    }

    /**
     * A request body written while it's being made: [prefix], then each piece put in (as base64
     * when [base64], three bytes at a time so the pieces join up), then [suffix]. Sent in chunks
     * with no length up front. One-shot: OkHttp never sends it twice.
     */
    internal class StreamBody(private val type: MediaType, private val prefix: String,
                              private val suffix: String, private val base64: Boolean) : RequestBody() {
        private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        private val end = ByteArray(0)
        private val abort = ByteArray(0)

        // Let OkHttp close the sink with the final bytes still buffered, so HTTP/2 can send
        // the end flag with the audio. The queue publishes the marker before the reader sees it.
        @Volatile private var finalPage: ByteArray? = null
        fun put(bytes: ByteArray, last: Boolean) {
            if (last) finalPage = bytes
            queue.put(bytes)
        }
        fun end() = queue.put(end)
        fun abort() = queue.put(abort)

        override fun contentType() = type
        override fun contentLength() = -1L
        override fun isOneShot() = true

        override fun writeTo(sink: okio.BufferedSink) {
            if (prefix.isNotEmpty()) { sink.writeUtf8(prefix); sink.flush() }
            var carry = ByteArray(0)
            while (true) {
                val piece = queue.take()
                if (piece === abort) throw IOException("Recording canceled")
                if (piece === end) break
                if (!base64) { sink.write(piece); if (piece !== finalPage) sink.flush(); continue }
                val all = carry + piece
                val n = all.size / 3 * 3
                if (n > 0) sink.writeUtf8(Base64.encodeToString(all, 0, n, Base64.NO_WRAP))
                carry = all.copyOfRange(n, all.size)
                if (piece !== finalPage) sink.flush()
            }
            if (carry.isNotEmpty()) sink.writeUtf8(Base64.encodeToString(carry, Base64.NO_WRAP))
            sink.writeUtf8(suffix)
        }
    }

    /**
     * With [deviceId] set (the Play build with no key entered, see FreeMinutes), the audio goes
     * to Word for Word's server, which uses its own OpenRouter key and counts free minutes.
     * [deviceToken] is the token the server gave once Google Play vouched for the phone; [accessCode]
     * is the code for hours given on the access page (Access).
     */
    fun transcribe(wavData: ByteArray, apiKey: String, model: String, verbatim: Boolean, language: String,
                   deviceId: String? = null, format: String = "wav", deviceToken: String? = null,
                   accessCode: String? = null, callback: (Result) -> Unit) =
        transcribe(Target(apiKey, model, verbatim, language, deviceId, deviceToken, accessCode), wavData, format, callback)

    private fun serverNetworkError(e: IOException): String = when (e) {
        is java.net.UnknownHostException -> "No internet connection. Your words weren't sent."
        is java.net.SocketTimeoutException -> "The transcription service took too long to answer. Try again."
        else -> "Couldn't reach Word for Word's server (${e.message ?: "connection error"}). Try again."
    }

    /** Plain-language message for an error answer from Word for Word's server. */
    fun serverError(code: Int, body: String, detail: String?, model: String): String {
        val errorCode = try { JSONObject(body).getJSONObject("error").optString("code") } catch (e: Exception) { "" }
        return when {
            // The paid plan comes first (Isaac, 2026-11-20); your own key stays an option in Settings.
            errorCode == "free_minutes_used" -> FreeMinutes.OUT_FREE
            errorCode == "hours_used" -> FreeMinutes.OUT_HOURS
            errorCode == "given_hours_used" -> FreeMinutes.OUT_GIVEN
            // Google Play didn't vouch for this phone (FreeMinutes.register).
            errorCode == "device_unverified" ->
                "Free minutes work only in Word for Word from Google Play, on a phone that passes Google Play's checks. " +
                    "You can add your own OpenRouter key in Word for Word instead."
            // The server's OpenRouter key reached its monthly spending limit.
            code == 402 || code == 401 || code == 403 ->
                "Free minutes are paused right now. Try again later, or add your own OpenRouter key in Word for Word."
            else -> httpError(code, detail, model)
        }
    }

    /** Plain-language message for a failed connection. */
    fun networkError(e: IOException): String = when (e) {
        is java.net.UnknownHostException -> "No internet connection. Your words weren't sent."
        is java.net.SocketTimeoutException -> "OpenRouter took too long to answer. Try again."
        else -> "Couldn't reach OpenRouter (${e.message ?: "connection error"}). Try again."
    }

    /** Plain-language message for an error answer from OpenRouter, by HTTP status code. */
    fun httpError(code: Int, detail: String?, model: String): String = when (code) {
        401 -> "OpenRouter rejected your API key. Open Word for Word and check the key."
        402 -> "Your OpenRouter account is out of credit. Add credit at openrouter.ai."
        403 -> "OpenRouter refused the request: ${detail ?: "forbidden"}."
        404 -> "OpenRouter doesn't have the model \"$model\". Pick another in Word for Word."
        408, 504 -> "The transcription service timed out. Try again."
        413 -> "That recording is too long to send in one piece. Try a shorter one."
        429 -> "Too many requests right now. Wait a moment and try again."
        in 500..599 -> "The transcription service is having problems (error $code). Try again, or pick another model."
        else -> "Transcription failed (error $code): ${detail ?: "no details"}"
    }

    /** Checks a key with OpenRouter. Calls back with null when the key works, or a message when it doesn't. */
    fun checkKey(apiKey: String, callback: (String?) -> Unit) {
        val request = Request.Builder()
            .url("https://openrouter.ai/api/v1/key")
            .header("Authorization", "Bearer $apiKey")
            .get()
            .build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = callback(networkError(e))
            override fun onResponse(call: Call, response: Response) {
                response.close()
                callback(when {
                    response.isSuccessful -> null
                    response.code == 401 -> "OpenRouter doesn't recognize this key. Check that you pasted all of it."
                    else -> "Couldn't check the key (error ${response.code})."
                })
            }
        })
    }
}
