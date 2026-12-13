package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test
import okhttp3.MediaType.Companion.toMediaType
import okio.buffer

class TranscriberClientTest {

    @Test fun `stream flushes early pages and closes with the final audio bytes`() {
        val wire = okio.Buffer()
        val sink = (wire as okio.Sink).buffer()
        val body = TranscriberClient.StreamBody("audio/ogg".toMediaType(), "", "", false)
        body.put(byteArrayOf(1, 2), false)
        body.put(byteArrayOf(3), true)
        body.end()
        body.writeTo(sink)
        assertArrayEquals(byteArrayOf(1, 2), wire.readByteArray())
        sink.close()
        assertArrayEquals(byteArrayOf(3), wire.readByteArray())
    }

    @Test fun `parses success response`() {
        val r = TranscriberClient.parseResponse("""{"text": "Hello world"}""")
        assertEquals("Hello world", r.text)
        assertNull(r.error)
    }

    @Test fun `parses error response`() {
        val r = TranscriberClient.parseResponse("""{"error":{"message":"Invalid key","type":"auth"}}""")
        assertNull(r.text)
        assertEquals("Invalid key", r.error)
    }

    @Test fun `handles unknown format`() {
        val r = TranscriberClient.parseResponse("""{"foo":"bar"}""")
        assertNull(r.text)
        assertNotNull(r.error)
    }

    @Test fun `handles malformed json`() {
        val r = TranscriberClient.parseResponse("not json")
        assertNull(r.text)
        assertNotNull(r.error)
    }

    @Test fun `language codes per model`() {
        assertEquals("yi", TranscriberClient.languageCode("elevenlabs/scribe-v2", "yi"))
        assertEquals("he", TranscriberClient.languageCode("openai/gpt-transcribe", "yi"))
        assertEquals("he", TranscriberClient.languageCode("microsoft/mai-transcribe-2", "he"))
        assertNull(TranscriberClient.languageCode("microsoft/mai-transcribe-2", "yi"))
        assertNull(TranscriberClient.languageCode("elevenlabs/scribe-v2", "auto"))
        assertNull(TranscriberClient.languageCode("mistralai/voxtral-mini-transcribe-3-0", "he"))
        assertEquals("fr", TranscriberClient.languageCode("mistralai/voxtral-mini-transcribe-3-0", "fr"))
        assertEquals("nb", TranscriberClient.languageCode("microsoft/mai-transcribe-2", "no"))
        assertEquals("fil", TranscriberClient.languageCode("elevenlabs/scribe-v2", "tl"))
        assertNull(TranscriberClient.languageCode("someone/custom-model", "fr"))
        assertTrue(TranscriberClient.languagesFor("openai/gpt-transcribe").size > 50)
    }

    @Test fun `tries another model only when that could help`() {
        for (code in listOf(404, 408, 429, 500, 503)) assertTrue(TranscriberClient.shouldTryAnotherModel(code))
        for (code in listOf(null, 400, 401, 402, 403, 413)) assertTrue(!TranscriberClient.shouldTryAnotherModel(code))
        // OpenRouter's answer for a model it doesn't have.
        assertTrue(TranscriberClient.shouldTryAnotherModel(400, "Model nope/nope does not exist"))
        assertTrue(!TranscriberClient.shouldTryAnotherModel(400, "Invalid audio format"))
    }

    @Test fun `falls back to GPT Transcribe from MAI, and to MAI from anything else`() {
        assertEquals("openai/gpt-transcribe", TranscriberClient.fallbackFor("microsoft/mai-transcribe-2"))
        assertEquals("microsoft/mai-transcribe-2", TranscriberClient.fallbackFor("openai/gpt-transcribe"))
        assertEquals("microsoft/mai-transcribe-2", TranscriberClient.fallbackFor("deepgram/nova-3"))
    }

    private fun azureStyle(verbatim: Boolean): String {
        val body = TranscriberClient.buildBodyJson("", "microsoft/mai-transcribe-2", verbatim)
        return body.getJSONObject("provider").getJSONObject("options")
            .getJSONObject("azure").getJSONObject("enhancedMode")
            .getJSONObject("modelOptions").getString("transcribeStyle")
    }

    @Test fun `verbatim off asks MAI for clean text`() {
        assertEquals("clean", azureStyle(false))
    }

    @Test fun `verbatim on asks MAI to keep fillers`() {
        assertEquals("verbatim", azureStyle(true))
    }

    @Test fun `verbatim off asks Scribe for non-verbatim text`() {
        val body = TranscriberClient.buildBodyJson("", "elevenlabs/scribe-v2", false)
        assertTrue(body.getJSONObject("provider").getJSONObject("options")
            .getJSONObject("elevenlabs").getBoolean("no_verbatim"))
    }

    @Test fun `verbatim off leaves models without a cleanup switch alone`() {
        val body = TranscriberClient.buildBodyJson("", "openai/gpt-transcribe", false)
        assertFalse(body.has("provider"))
    }

    @Test fun `out of free minutes offers the subscription, not an OpenRouter key`() {
        val m = TranscriberClient.serverError(402, """{"error":{"message":"x","code":"free_minutes_used"}}""", "x", "m")
        assertEquals(FreeMinutes.OUT_FREE, m)
        assertFalse(m.contains("OpenRouter"))
        assertEquals(FreeMinutes.OUT_HOURS,
            TranscriberClient.serverError(402, """{"error":{"message":"x","code":"hours_used"}}""", "x", "m"))
    }

    private fun target(recordingId: String? = null, viaServer: Boolean = true) = TranscriberClient.Target(
        apiKey = "k", model = "microsoft/mai-transcribe-2", verbatim = true, language = "auto",
        deviceId = if (viaServer) "a".repeat(64) else null, deviceToken = "t", accessCode = null, recordingId = recordingId)

    @Test fun `sends the recording ID to Word for Word's server, and to no one else`() {
        assertEquals("5b0f2f9e-6b64-4f47-9f1c-0f2a7a0e6d41",
            TranscriberClient.recordingHeader(target("5b0f2f9e-6b64-4f47-9f1c-0f2a7a0e6d41")))
        assertNull(TranscriberClient.recordingHeader(target()))
        // OpenRouter (the person's own key) has no use for it: no header goes there.
        assertNull(TranscriberClient.recordingHeader(target("5b0f2f9e-6b64-4f47-9f1c-0f2a7a0e6d41", viaServer = false)))
    }

    @Test fun `keeps the recording ID on every try at it`() {
        val id = "5b0f2f9e-6b64-4f47-9f1c-0f2a7a0e6d41"
        val t = target(id)
        // The whole file again, the backup model, and a fresh device token all name the same recording.
        assertEquals(id, t.withModel("openai/gpt-transcribe").withLanguage("en").withToken("new").recordingId)
        assertEquals(id, t.withRecording(id).recordingId)
    }

    @Test fun `retries the whole file buffered when the transport refused the upload`() {
        // 411 Length Required: the body streamed in pieces (no length up front) wasn't accepted.
        assertEquals(TranscriberClient.Retry.BUFFERED_OGG,
            TranscriberClient.retryFor(TranscriberClient.Result(null, "x", 411), streamed = true, rawSent = true))
        // A proxy or a server that stopped taking raw Ogg.
        for (code in listOf(405, 415, 501)) {
            assertEquals(TranscriberClient.Retry.BUFFERED_OGG,
                TranscriberClient.retryFor(TranscriberClient.Result(null, "x", code), streamed = false, rawSent = true))
        }
        // The server rolled back to the one before raw Ogg: its answer says the body isn't JSON.
        assertEquals(TranscriberClient.Retry.BUFFERED_OGG,
            TranscriberClient.retryFor(TranscriberClient.Result(null, "x", 400, detail = "The request isn't valid JSON."),
                streamed = true, rawSent = true))
        // The connection dropped while recording (no HTTP answer at all).
        assertEquals(TranscriberClient.Retry.BUFFERED_OGG,
            TranscriberClient.retryFor(TranscriberClient.Result(null, "x", null), streamed = true, rawSent = true))
        // The model heard the Ogg and refused the audio: WAV, not a third Ogg try.
        assertEquals(TranscriberClient.Retry.WAV,
            TranscriberClient.retryFor(TranscriberClient.Result(null, "x", 400), streamed = false, rawSent = false))
        // Nothing to try again: too many requests, no time left, or a body past the limit.
        for (code in listOf(402, 413, 429, 503)) {
            assertEquals(TranscriberClient.Retry.NONE,
                TranscriberClient.retryFor(TranscriberClient.Result(null, "x", code), streamed = false, rawSent = false))
        }
        // The same answer after a buffered retry (streamed is false, raw is off) changes nothing.
        assertEquals(TranscriberClient.Retry.NONE,
            TranscriberClient.retryFor(TranscriberClient.Result(null, "x", 411), streamed = false, rawSent = false))
    }
}
