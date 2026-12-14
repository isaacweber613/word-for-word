package com.kafkasl.phonewhisper

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * Isaac (2026-12-06): while shared files are transcribed he wants to use the phone and see how long
 * it has taken so far. [ShareActivity] goes behind the app he came from and this notification shows
 * a timer counting up, how far along it is, and Stop. Tapping it brings the progress back.
 */
object ShareNotice {
    private const val WORKING = "share_working"
    private const val RESULTS = "share_results"
    private const val PROGRESS_ID = 4101
    private const val PROBLEM_ID = 4102
    private const val DONE_ID = 4103

    fun allowed(context: Context) = NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** [startedAt] is wall-clock time; the notification's timer counts up from it. */
    fun progress(context: Context, startedAt: Long, label: String, percent: Int?) {
        if (!channels(context)) return
        val n = NotificationCompat.Builder(context, WORKING)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(label)
            .setWhen(startedAt)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(100, percent ?: 0, percent == null)
            .setContentIntent(open(context, null))
            .addAction(0, "Stop", open(context, ShareActivity.ACTION_STOP))
            .build()
        post(context, PROGRESS_ID, n)
    }

    /** Something needs an answer (out of minutes, a failed piece). Tapping shows it. */
    fun problem(context: Context, message: String) {
        cancelProgress(context)
        if (!channels(context)) return
        val n = NotificationCompat.Builder(context, RESULTS)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Transcribing stopped")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(open(context, null))
            .setAutoCancel(true)
            .build()
        post(context, PROBLEM_ID, n)
    }

    /** Background writes cannot be verified. Offer a focused copy of this exact entry. */
    fun done(context: Context, text: String, took: String, entry: Long?, failed: Boolean) {
        cancelProgress(context)
        if (!channels(context)) return
        val history = PendingIntent.getActivity(context, 0, Intent(context, HistoryActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, RESULTS)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(if (failed) "Transcribed in $took. Couldn’t copy" else "Transcribed in $took")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(1000)))
            .setContentIntent(history)
            .apply {
                if (entry != null) {
                    val copy = Intent(context, HistoryActivity::class.java)
                        .putExtra(HistoryActivity.COPY_ENTRY, entry)
                    addAction(0, "Copy", PendingIntent.getActivity(context, 1, copy,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                }
            }
            .setAutoCancel(true)
            .build()
        post(context, DONE_ID, n)
    }

    fun cancelProgress(context: Context) {
        val m = NotificationManagerCompat.from(context)
        m.cancel(PROGRESS_ID)
        m.cancel(PROBLEM_ID)
    }

    private fun open(context: Context, action: String?): PendingIntent {
        val intent = Intent(context, ShareActivity::class.java).setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(context, if (action == null) 1 else 2, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun post(context: Context, id: Int, n: android.app.Notification) {
        try { NotificationManagerCompat.from(context).notify(id, n) } catch (_: SecurityException) {}
    }

    /** False when notifications are off for the app. */
    private fun channels(context: Context): Boolean {
        if (!allowed(context)) return false
        if (Build.VERSION.SDK_INT >= 26) {
            val m = context.getSystemService(NotificationManager::class.java)
            m.createNotificationChannel(NotificationChannel(WORKING, "Transcribing shared files", NotificationManager.IMPORTANCE_LOW))
            m.createNotificationChannel(NotificationChannel(RESULTS, "Shared file results", NotificationManager.IMPORTANCE_DEFAULT))
        }
        return true
    }
}
