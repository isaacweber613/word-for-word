package com.kafkasl.phonewhisper

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log

/** A successful setPrimaryClip call alone doesn't tell us what can be pasted. */
internal object TranscriptClipboard {
    /**
     * [LOCKED]: Android saved the copy but still thinks the phone is locked, so it returns nothing to every app that
     * pastes. Seen on Isaac's Pixel 10 Pro XL (Android 17) on 2026-12-24 with the phone open: ClipboardService allows
     * the read and then returns null while KeyguardManager.isDeviceLocked. Locking and unlocking makes Android look again.
     */
    enum class Result { VERIFIED, UNVERIFIED, LOCKED, FAILED }

    fun copy(context: Context, text: String, focused: Boolean): Result {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val result = write(text, focused,
            put = { clipboard.setPrimaryClip(ClipData.newPlainText("Word for Word", text)) },
            read = { clipboard.primaryClip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text },
            locked = { context.getSystemService(KeyguardManager::class.java).isDeviceLocked })
        if (result == Result.LOCKED || result == Result.FAILED) Log.w("PhoneWhisper", "Copy not confirmed: $result")
        return result
    }

    internal fun write(text: String, focused: Boolean, put: () -> Unit, locked: () -> Boolean = { false },
                       read: () -> CharSequence?): Result {
        return try {
            put()
            // Unfocused apps can't read the clipboard on Android 10+. Never retry later over
            // something the person may have copied in another app.
            if (!focused) Result.UNVERIFIED
            else if (read()?.toString() == text) Result.VERIFIED
            else if (locked()) Result.LOCKED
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
