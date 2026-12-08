package com.kafkasl.phonewhisper

/**
 * "Live transcription" (Isaac, 2026-12-01): cuts a recording into pieces at pauses, so each piece
 * can be sent and typed while the person keeps talking. OpenRouter has no streaming speech-to-text,
 * so this is the pause-and-send way its guide suggests, with the Silero speech detector it names.
 *
 * Silence is never sent (Isaac: "if it is silent it doesn't have to be sent at all"): around speech
 * it keeps [PAD_MS] of quiet, so word starts and ends aren't clipped, and drops the rest of a pause.
 * A piece with no speech at all is never sent. Pieces are cut only in pauses and no frame is in
 * two pieces, so nothing is sent twice.
 *
 * Loudness alone was tried first and failed: on 231 real takes from the app, it dropped only about
 * 10% of the pauses of a second or more that Silero found, because phones' room noise is often as
 * loud as soft speech.
 *
 * The pauses are found by [SpeechGate]; this collects what it lets through into pieces.
 *
 * @param speech how likely one [FRAME_SAMPLES] frame (-1 to 1) is speech, frames in order; [SileroVad.probability].
 */
class PauseSplitter(speech: (FloatArray) -> Float) {
    companion object {
        const val FRAME_SAMPLES = 512
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        const val FRAME_MS = 32
        /** Speech starts at this probability, and ends below [THRESHOLD] - 0.15: Silero's own defaults. */
        const val THRESHOLD = 0.5f
        const val END_THRESHOLD = THRESHOLD - 0.15f
        /** A pause this long ends a piece: the upper end of the 300 to 500 ms in OpenRouter's guide, so short breaths don't cut a sentence. */
        const val PAUSE_MS = 500
        /** Quiet kept before and after speech: faster-whisper's default for its Silero filter (speech_pad_ms). */
        const val PAD_MS = 400
        /** A piece needs this much speech to be sent, so a click or a cough alone isn't: Silero's default (min_speech_duration_ms). */
        const val MIN_SPEECH_MS = 250

        private fun frames(ms: Int) = (ms + FRAME_MS - 1) / FRAME_MS
        val PAUSE_FRAMES = frames(PAUSE_MS)
        val PAD_FRAMES = frames(PAD_MS)
        val MIN_SPEECH_FRAMES = frames(MIN_SPEECH_MS)

        /**
         * Each piece is transcribed alone, so the model starts it with a capital even mid-sentence
         * (Isaac, 2026-12-01: "because Till it captures"). When [previous] didn't end a sentence,
         * [next] starts lowercase, except "I" and all-capital words like "OK". A name said right
         * after a pause comes out lowercase too; Isaac chose this over the stray capitals. Sending
         * the earlier words as context was not an option: MAI-Transcribe, the default model, ignores it.
         */
        fun carryOn(previous: String?, next: String): String {
            val before = previous?.trimEnd()?.trimEnd('"', '\'', ')', '”', '’') ?: return next
            if (before.isEmpty() || before.last() in ".?!…") return next
            val start = next.indexOfFirst { !it.isWhitespace() }
            if (start < 0 || !next[start].isUpperCase()) return next
            val word = next.substring(start).takeWhile { it.isLetter() || it == '\'' || it == '’' }
            if (word == "I" || word.startsWith("I'") || word.startsWith("I’")) return next
            if (word.length > 1 && word.all { !it.isLetter() || it.isUpperCase() }) return next
            return next.substring(0, start) + next[start].lowercaseChar() + next.substring(start + 1)
        }
    }

    private val gate = SpeechGate(speech = speech)
    private val piece = java.io.ByteArrayOutputStream()

    /** Adds [length] bytes of [pcm]; returns the pieces a pause just finished, in order (often none). */
    @Synchronized
    fun feed(pcm: ByteArray, length: Int): List<ByteArray> = collect(gate.feed(pcm, length))

    /** The last piece when the recording stops, or null when there is no speech left to send. */
    @Synchronized
    fun finish(): ByteArray? = collect(gate.finish()).firstOrNull()

    private fun collect(events: List<SpeechGate.Event>): List<ByteArray> {
        val done = ArrayList<ByteArray>()
        for (e in events) when (e) {
            is SpeechGate.Audio -> piece.write(e.pcm)
            SpeechGate.Commit -> { done.add(piece.toByteArray()); piece.reset() }
        }
        return done
    }
}
