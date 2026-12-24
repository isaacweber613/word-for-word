package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptClipboardUnitTest {
    private val text = "Transcription ".repeat(800)

    @Test fun retriesSilentDropAndChecksTheWholeText() {
        var attempts = 0
        val result = TranscriptClipboard.write(text, true, { attempts++ }) {
            if (attempts == 1) text.dropLast(1) else text
        }
        assertEquals(TranscriptClipboard.Result.VERIFIED, result)
        assertEquals(2, attempts)
    }

    @Test fun neverClaimsSuccessOnMissingStaleOrRejectedClip() {
        for (old in listOf(null, "other clip", "")) {
            assertEquals(TranscriptClipboard.Result.FAILED, TranscriptClipboard.write(text, true, {}) { old })
        }
        assertEquals(TranscriptClipboard.Result.FAILED,
            TranscriptClipboard.write(text, true, { throw SecurityException() }) { text })
    }

    @Test fun saysTheLockIsWhyNothingCameBackAndKeepsTheFirstCopy() {
        var attempts = 0
        assertEquals(TranscriptClipboard.Result.LOCKED,
            TranscriptClipboard.write(text, true, { attempts++ }, { true }) { null })
        assertEquals(1, attempts)
        // A copy that reads back fine is fine, whatever the lock says.
        assertEquals(TranscriptClipboard.Result.VERIFIED, TranscriptClipboard.write(text, true, {}, { true }) { text })
    }

    @Test fun backgroundCopyDoesNotReadOrOverwriteAnotherCopyLater() {
        var attempts = 0
        assertEquals(TranscriptClipboard.Result.UNVERIFIED,
            TranscriptClipboard.write(text, false, { attempts++ }) { throw AssertionError() })
        assertEquals(1, attempts)
    }
}
