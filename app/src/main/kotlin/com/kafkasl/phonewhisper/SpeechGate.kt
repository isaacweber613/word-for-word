package com.kafkasl.phonewhisper

import com.kafkasl.phonewhisper.PauseSplitter.Companion.END_THRESHOLD
import com.kafkasl.phonewhisper.PauseSplitter.Companion.FRAME_BYTES
import com.kafkasl.phonewhisper.PauseSplitter.Companion.FRAME_SAMPLES
import com.kafkasl.phonewhisper.PauseSplitter.Companion.MIN_SPEECH_FRAMES
import com.kafkasl.phonewhisper.PauseSplitter.Companion.PAD_FRAMES
import com.kafkasl.phonewhisper.PauseSplitter.Companion.PAUSE_FRAMES
import com.kafkasl.phonewhisper.PauseSplitter.Companion.THRESHOLD

/**
 * Lets only speech through, frame by frame, and marks each pause ([Commit]), for "Live
 * transcription". Silence is never let through (Isaac: "if it is silent it doesn't have to be sent
 * at all"): [PauseSplitter.PAD_MS] of quiet is kept around speech so word starts and ends aren't
 * clipped, and the rest of a pause is dropped. Speech shorter than [PauseSplitter.MIN_SPEECH_MS]
 * (a click, a cough) is never let through. Quiet past the pad is held back until it is clear
 * whether speech carries on (then it goes through) or a pause began (then it's dropped).
 *
 * [PauseSplitter] collects the frames between marks into pieces to send whole. (ElevenLabs Live
 * doesn't use it: it streams everything with ElevenLabs' own defaults.)
 *
 * Input is 16 kHz, 16-bit mono PCM, as the microphone gives it. The recording thread feeds it and
 * the main thread finishes it; after [finish], [feed] takes nothing more.
 */
class SpeechGate(
    /**
     * Frames of speech a stretch needs before it is let through. Live transcription's pieces use
     * Silero's 250 ms default so a cough isn't sent alone; trimming a whole recording uses 1, so a
     * short word like "yes" between two pauses is never dropped (a cough costs only its length).
     */
    private val minSpeechFrames: Int = MIN_SPEECH_FRAMES,
    private val speech: (FloatArray) -> Float,
) {
    sealed interface Event
    /** 16-bit PCM to send. */
    class Audio(val pcm: ByteArray) : Event
    /** A pause (or the end): what was let through since the last mark is one stretch of speech. */
    object Commit : Event

    private val partial = ByteArray(FRAME_BYTES)
    private var partialLength = 0
    private val samples = FloatArray(FRAME_SAMPLES)
    private var finished = false

    /** Quiet frames since the last stretch of speech; the last [PAD_FRAMES] of them start the next one. */
    private val before = ArrayDeque<ByteArray>()
    /** Frames of the current stretch not let through yet. */
    private val pending = ArrayList<ByteArray>()
    private var inSpeech = false
    /** The stretch has enough speech to be let through. */
    private var open = false
    private var speechFrames = 0
    private var quietRun = 0

    @Synchronized
    fun feed(pcm: ByteArray, length: Int): List<Event> {
        if (finished) return emptyList()
        val out = ArrayList<Event>()
        var i = 0
        while (i < length) {
            val take = minOf(FRAME_BYTES - partialLength, length - i)
            System.arraycopy(pcm, i, partial, partialLength, take)
            partialLength += take
            i += take
            if (partialLength == FRAME_BYTES) {
                frame(partial.copyOf(), out)
                partialLength = 0
            }
        }
        return out
    }

    /** What's left when the recording stops: the end of the last stretch and its mark, or nothing. */
    @Synchronized
    fun finish(): List<Event> {
        if (finished) return emptyList()
        finished = true
        if (!inSpeech) return emptyList()
        if (partialLength > 0 && quietRun == 0) pending.add(partial.copyOf(partialLength))
        val out = ArrayList<Event>()
        if (open) { release(out); out.add(Commit) }
        return out
    }

    private fun frame(f: ByteArray, out: MutableList<Event>) {
        for (s in 0 until FRAME_SAMPLES) {
            samples[s] = ((f[s * 2 + 1].toInt() shl 8) or (f[s * 2].toInt() and 0xFF)).toShort() / 32768f
        }
        val p = speech(samples)

        if (!inSpeech) {
            if (p < THRESHOLD) {
                before.addLast(f)
                if (before.size > PAD_FRAMES) before.removeFirst()
                return
            }
            inSpeech = true
            pending.addAll(before)
            before.clear()
        }
        pending.add(f)
        // In speech, only a clear drop counts as quiet; after a quiet frame, speech must clearly start again.
        val talking = if (quietRun == 0) p >= END_THRESHOLD else p >= THRESHOLD
        if (talking) { speechFrames++; quietRun = 0 } else quietRun++
        if (speechFrames >= minSpeechFrames) open = true
        if (quietRun >= PAUSE_FRAMES) close(out) else if (open) release(out)
    }

    /** Lets through every pending frame except quiet past the pad, which waits to see what comes next. */
    private fun release(out: MutableList<Event>) {
        val n = pending.size - (quietRun - PAD_FRAMES).coerceAtLeast(0)
        if (n <= 0) return
        val sent = pending.subList(0, n)
        sent.forEach { out.add(Audio(it)) }
        sent.clear()
    }

    /** Ends the stretch with [PAD_FRAMES] of its trailing quiet; the quiet after that may start the next one. */
    private fun close(out: MutableList<Event>) {
        if (open) { release(out); out.add(Commit) }
        val extra = (quietRun - PAD_FRAMES).coerceAtLeast(0)
        before.clear()
        pending.takeLast(extra).takeLast(PAD_FRAMES).forEach { before.addLast(it) }
        pending.clear()
        inSpeech = false
        open = false
        speechFrames = 0
        quietRun = 0
    }
}
