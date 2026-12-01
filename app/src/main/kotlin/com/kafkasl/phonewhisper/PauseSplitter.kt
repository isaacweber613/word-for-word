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
 * Input is 16 kHz, 16-bit mono PCM, as the microphone gives it. The recording thread feeds it and the
 * main thread finishes it; after [finish], [feed] takes nothing more.
 *
 * @param speech how likely one [FRAME_SAMPLES] frame (-1 to 1) is speech, frames in order; [SileroVad.probability].
 */
class PauseSplitter(private val speech: (FloatArray) -> Float) {
    companion object {
        const val FRAME_SAMPLES = 512
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        const val FRAME_MS = 32
        /** Speech starts at this probability, and ends below [THRESHOLD] - 0.15: Silero's own defaults. */
        const val THRESHOLD = 0.5f
        private const val END_THRESHOLD = THRESHOLD - 0.15f
        /** A pause this long ends a piece: the upper end of the 300 to 500 ms in OpenRouter's guide, so short breaths don't cut a sentence. */
        const val PAUSE_MS = 500
        /** Quiet kept before and after speech: faster-whisper's default for its Silero filter (speech_pad_ms). */
        const val PAD_MS = 400
        /** A piece needs this much speech to be sent, so a click or a cough alone isn't: Silero's default (min_speech_duration_ms). */
        const val MIN_SPEECH_MS = 250

        private fun frames(ms: Int) = (ms + FRAME_MS - 1) / FRAME_MS
        private val PAUSE_FRAMES = frames(PAUSE_MS)
        private val PAD_FRAMES = frames(PAD_MS)
        private val MIN_SPEECH_FRAMES = frames(MIN_SPEECH_MS)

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

    private val partial = ByteArray(FRAME_BYTES)
    private var partialLength = 0
    private val samples = FloatArray(FRAME_SAMPLES)
    private var finished = false

    /** Quiet frames since the last piece; the last [PAD_FRAMES] of them start the next one. */
    private val before = ArrayDeque<ByteArray>()
    /** The piece being built, frame by frame; empty until speech starts it. */
    private val piece = ArrayList<ByteArray>()
    private var speechFrames = 0
    private var quietRun = 0

    /** Adds [length] bytes of [pcm]; returns the pieces a pause just finished, in order (often none). */
    @Synchronized
    fun feed(pcm: ByteArray, length: Int): List<ByteArray> {
        if (finished) return emptyList()
        val done = ArrayList<ByteArray>()
        var i = 0
        while (i < length) {
            val take = minOf(FRAME_BYTES - partialLength, length - i)
            System.arraycopy(pcm, i, partial, partialLength, take)
            partialLength += take
            i += take
            if (partialLength == FRAME_BYTES) {
                frame(partial.copyOf())?.let { done.add(it) }
                partialLength = 0
            }
        }
        return done
    }

    /** The last piece when the recording stops, or null when there is no speech left to send. */
    @Synchronized
    fun finish(): ByteArray? {
        if (finished) return null
        finished = true
        if (piece.isEmpty()) return null
        if (partialLength > 0 && quietRun == 0) piece.add(partial.copyOf(partialLength))
        return close()
    }

    private fun frame(f: ByteArray): ByteArray? {
        for (s in 0 until FRAME_SAMPLES) {
            samples[s] = ((f[s * 2 + 1].toInt() shl 8) or (f[s * 2].toInt() and 0xFF)).toShort() / 32768f
        }
        val p = speech(samples)

        if (piece.isEmpty()) {
            if (p < THRESHOLD) {
                before.addLast(f)
                if (before.size > PAD_FRAMES) before.removeFirst()
                return null
            }
            piece.addAll(before)
            before.clear()
        }
        piece.add(f)
        // In speech, only a clear drop counts as quiet; after a quiet frame, speech must clearly start again.
        val talking = if (quietRun == 0) p >= END_THRESHOLD else p >= THRESHOLD
        if (talking) { speechFrames++; quietRun = 0; return null }
        quietRun++
        return if (quietRun >= PAUSE_FRAMES) close() else null
    }

    /** Ends the piece with [PAD_FRAMES] of its trailing quiet; the quiet after that may start the next one. */
    private fun close(): ByteArray? {
        val extra = (quietRun - PAD_FRAMES).coerceAtLeast(0)
        val kept = piece.subList(0, piece.size - extra)
        before.clear()
        piece.subList(piece.size - extra, piece.size).takeLast(PAD_FRAMES).forEach { before.addLast(it) }
        val out = if (speechFrames >= MIN_SPEECH_FRAMES) {
            val bytes = ByteArray(kept.sumOf { it.size })
            var o = 0
            for (k in kept) { System.arraycopy(k, 0, bytes, o, k.size); o += k.size }
            bytes
        } else null
        piece.clear()
        speechFrames = 0
        quietRun = 0
        return out
    }
}
