package com.kafkasl.phonewhisper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

/** A successful setPrimaryClip call alone doesn't tell us what can be pasted. */
internal object TranscriptClipboard {
    enum class Result { VERIFIED, UNVERIFIED, FAILED }

    fun copy(context: Context, text: String, focused: Boolean): Result {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        return write(text, focused,
            put = { clipboard.setPrimaryClip(ClipData.newPlainText("Word for Word", text)) },
            read = { clipboard.primaryClip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text })
    }

    internal fun write(text: String, focused: Boolean, put: () -> Unit, read: () -> CharSequence?): Result {
        return try {
            put()
            // Unfocused apps can't read the clipboard on Android 10+. Never retry later over
            // something the person may have copied in another app.
            if (!focused) Result.UNVERIFIED
            else if (read()?.toString() == text) Result.VERIFIED
            else {
                // Retry within this tap, while we still have focus. Never clear the previous clip.
                put()
                if (read()?.toString() == text) Result.VERIFIED else Result.FAILED
            }
        } catch (_: Exception) {
            // Includes binder transaction failures for exceptionally large transcripts.
            Result.FAILED
        }
    }
}
