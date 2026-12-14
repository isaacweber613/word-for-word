package com.kafkasl.phonewhisper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.text.format.DateUtils
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.materialswitch.MaterialSwitch
import java.io.File

/**
 * Saved transcriptions. Tap one to copy it; long-press to delete it. An entry that kept its
 * recording (one that couldn't be typed, or every one with "Always save audio") can be played,
 * saved or shared.
 */
class HistoryActivity : AppCompatActivity() {

    private lateinit var list: LinearLayout
    private lateinit var empty: TextView
    private var player: MediaPlayer? = null
    /** The time of the entry whose recording is playing. */
    private var playing: Long? = null
    /** The times of the entries opened to their full text. */
    private val expanded = mutableSetOf<Long>()
    /** The recording waiting for the person to pick where to save it. */
    private var saving: File? = null
    private val saveAs = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/*")) { uri ->
        val src = saving ?: return@registerForActivityResult
        saving = null
        if (uri != null) copyTo(src, uri)
    }

    private val dp get() = resources.displayMetrics.density
    private fun dp(v: Int) = (v * dp).toInt()

    private fun attrColor(attr: Int): Int {
        val tv = TypedValue(); theme.resolveAttribute(attr, tv, true)
        return if (tv.resourceId != 0) ContextCompat.getColor(this, tv.resourceId) else tv.data
    }

    private fun selectable(): android.graphics.drawable.Drawable? {
        val tv = TypedValue(); theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        return ContextCompat.getDrawable(this, tv.resourceId)
    }

    private fun prefs() = getSharedPreferences("phonewhisper", MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        root.addView(BackBar.make(this, "History") { finish() })
        root.addView(TextView(this).apply {
            text = "Tap a transcription to copy it. Long-press to delete it."
            textSize = 14f
            setTextColor(attrColor(android.R.attr.textColorSecondary))
            setPadding(dp(24), 0, dp(24), dp(16))
        })

        // Keep-forever switch
        val keepSwitch = switchRow(root, "Keep history forever", "Off: transcriptions are deleted after 24 hours",
            "keep_history_forever") { sw ->
            if (sw.isChecked && HistoryStore.all(this).isNotEmpty()) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Turn off keep forever?")
                    .setMessage("Transcriptions older than 24 hours will be deleted right away.")
                    .setPositiveButton("Turn off") { _, _ ->
                        prefs().edit().putBoolean("keep_history_forever", false).apply()
                        sw.isChecked = false
                        render()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else {
                sw.isChecked = !sw.isChecked
                prefs().edit().putBoolean("keep_history_forever", sw.isChecked).apply()
                render()
            }
        }

        // Always save audio
        switchRow(root, "Always save audio", "Off: audio is saved only when a recording couldn't be typed",
            HistoryStore.ALWAYS_SAVE_AUDIO) { sw ->
            sw.isChecked = !sw.isChecked
            prefs().edit().putBoolean(HistoryStore.ALWAYS_SAVE_AUDIO, sw.isChecked).apply()
        }

        // Clear all
        root.addView(TextView(this).apply {
            text = "Clear all history"
            textSize = 16f
            setTextColor(attrColor(com.google.android.material.R.attr.colorPrimary))
            setPadding(dp(24), dp(12), dp(24), dp(12))
            background = selectable()
            isFocusable = true
            setOnClickListener {
                android.app.AlertDialog.Builder(this@HistoryActivity)
                    .setTitle("Clear all history?")
                    .setMessage("This deletes every saved transcription and recording.")
                    .setPositiveButton("Clear") { _, _ -> stopPlaying(); HistoryStore.clear(this@HistoryActivity); render() }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        })

        empty = TextView(this).apply {
            text = "No transcriptions yet."
            textSize = 15f
            setTextColor(attrColor(android.R.attr.textColorSecondary))
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        root.addView(empty)

        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(attrColor(android.R.attr.colorBackground))
            addView(root)
            // Android 15+ draws apps under the status and navigation bars; pad so nothing hides behind them.
            clipToPadding = false
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
                val bars = insets.getInsets(
                    androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        })
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onPause() {
        super.onPause()
        if (playing != null) { stopPlaying(); render() }
    }

    /** A settings row with a switch showing [pref]; [onTap] decides what a tap does. */
    private fun switchRow(root: LinearLayout, title: String, subtitle: String, pref: String,
                          onTap: (MaterialSwitch) -> Unit): MaterialSwitch {
        val sw = MaterialSwitch(this).apply { isChecked = prefs().getBoolean(pref, false); isClickable = false }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@HistoryActivity).apply { text = title; textSize = 18f })
            addView(TextView(this@HistoryActivity).apply {
                text = subtitle
                textSize = 14f
                setTextColor(attrColor(android.R.attr.textColorSecondary))
            })
        }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(12))
            background = selectable()
            isFocusable = true
            addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(sw)
            setOnClickListener { onTap(sw) }
        })
        return sw
    }

    private fun mimeOf(f: File) = if (f.extension == "ogg") "audio/ogg" else "audio/wav"

    private fun togglePlay(e: HistoryStore.Entry, f: File) {
        val wasThis = playing == e.time
        stopPlaying()
        if (!wasThis) try {
            player = MediaPlayer().apply {
                setDataSource(f.path)
                setOnCompletionListener { stopPlaying(); render() }
                prepare()
                start()
            }
            playing = e.time
        } catch (ex: Exception) {
            stopPlaying()
            Toast.makeText(this, "Couldn't play this recording", Toast.LENGTH_SHORT).show()
        }
        render()
    }

    private fun stopPlaying() {
        player?.release()
        player = null
        playing = null
    }

    private fun share(f: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = mimeOf(f)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, null))
    }

    private fun copyTo(src: File, uri: Uri) {
        try {
            contentResolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        } catch (ex: Exception) {
            Toast.makeText(this, "Couldn't save the recording", Toast.LENGTH_SHORT).show()
        }
    }

    /** Flat text buttons under an entry: Play, Save, Share. */
    private fun audioActions(e: HistoryStore.Entry, f: File): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        fun action(label: String, onClick: () -> Unit) = addView(TextView(this@HistoryActivity).apply {
            text = label
            textSize = 15f
            setTextColor(attrColor(com.google.android.material.R.attr.colorPrimary))
            setPadding(0, dp(8), dp(24), dp(4))
            background = selectable()
            isFocusable = true
            setOnClickListener { onClick() }
        })
        action(if (playing == e.time) "Stop" else "Play") { togglePlay(e, f) }
        action("Save") {
            saving = f
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.US).format(java.util.Date(e.time))
            saveAs.launch("Word for Word $stamp.${f.extension}")
        }
        action("Share") { share(f) }
    }

    private fun render() {
        list.removeAllViews()
        val entries = HistoryStore.all(this)
        empty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        for (e in entries) {
            val whenText = DateUtils.getRelativeDateTimeString(
                this, e.time, DateUtils.MINUTE_IN_MILLIS, DateUtils.WEEK_IN_MILLIS, 0).toString()
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(12), dp(24), dp(12))
                background = selectable()
                isFocusable = true
                addView(TextView(this@HistoryActivity).apply {
                    text = whenText
                    textSize = 12f
                    setTextColor(attrColor(android.R.attr.textColorSecondary))
                })
                val copyText = {
                    if (e.text.isNotEmpty()) {
                        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                            .setPrimaryClip(ClipData.newPlainText("Transcription", e.text))
                        Toast.makeText(this@HistoryActivity, "Copied", Toast.LENGTH_SHORT).show()
                    }
                }
                val askDelete = {
                    android.app.AlertDialog.Builder(this@HistoryActivity)
                        .setMessage(if (e.text.isEmpty()) "Delete this recording?" else "Delete this transcription?")
                        .setPositiveButton("Delete") { _, _ ->
                            if (playing == e.time) stopPlaying()
                            expanded.remove(e.time)
                            HistoryStore.delete(this@HistoryActivity, e)
                            render()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                    true
                }
                val body = TextView(this@HistoryActivity).apply {
                    if (e.text.isNotEmpty()) {
                        text = e.text
                        maxLines = if (e.time in expanded) Int.MAX_VALUE else COLLAPSED_LINES
                        ellipsize = if (e.time in expanded) null else TextUtils.TruncateAt.END
                    } else {
                        text = "Not typed: ${e.error ?: "the transcription failed"}"
                        setTextColor(attrColor(android.R.attr.textColorSecondary))
                    }
                    textSize = 16f
                    setTextIsSelectable(false)
                    if (e.text.isNotEmpty()) {
                        // The fold link sits inside the text, so the text takes its own taps.
                        movementMethod = LinkMovementMethod.getInstance()
                        setOnClickListener { copyText() }
                        setOnLongClickListener { askDelete() }
                        addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> fold(v as TextView, e) }
                    }
                }
                addView(body)
                HistoryStore.audioFile(this@HistoryActivity, e)?.let { addView(audioActions(e, it)) }
                setOnClickListener { copyText() }
                setOnLongClickListener { askDelete() }
            })
        }
    }

    /**
     * Shows [e]'s text as four lines ending with a "Show more" link on the fourth line, or the
     * whole text ending with "Show less" once opened (Isaac, 2026-12-14). A text that fits in the
     * four lines is left as it is, with no link. Runs after the row is laid out, once per width.
     */
    private fun fold(body: TextView, e: HistoryStore.Entry) {
        val width = body.width - body.totalPaddingLeft - body.totalPaddingRight
        if (width <= 0 || e.text.isEmpty() || body.tag == width) return
        body.tag = width
        val text = e.text
        if (e.time in expanded) {
            body.maxLines = Int.MAX_VALUE
            body.ellipsize = null
            body.text = withLink(text, "Show less") {
                expanded.remove(e.time); body.tag = null; fold(body, e)
            }
            return
        }
        val cut = foldCut(body, width, text) ?: run {
            body.maxLines = Int.MAX_VALUE
            body.ellipsize = null
            body.text = text
            return
        }
        body.maxLines = Int.MAX_VALUE
        body.ellipsize = null
        body.text = withLink(truncated(text, cut), "Show more") {
            expanded.add(e.time); body.tag = null; fold(body, e)
        }
    }

    /** Where to cut [text] so the words, an ellipsis and "Show more" fit in [COLLAPSED_LINES] lines; null if it already fits. */
    private fun foldCut(body: TextView, width: Int, text: String): Int? {
        fun lines(s: CharSequence) = StaticLayout.Builder.obtain(s, 0, s.length, body.paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setBreakStrategy(body.breakStrategy)
            .setHyphenationFrequency(body.hyphenationFrequency)
            .setIncludePad(false)
            .build()
            .lineCount
        if (lines(text) <= COLLAPSED_LINES) return null
        var lo = 0
        var hi = text.length - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (lines(withLink(truncated(text, mid), "Show more") {}) <= COLLAPSED_LINES) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** [text] up to [cut], ending cleanly, with an ellipsis when something is left out. */
    private fun truncated(text: String, cut: Int): String {
        if (cut >= text.length) return text
        var head = text.substring(0, cut).trimEnd()
        // Don't stop in the middle of a word.
        if (cut < text.length && !text[cut].isWhitespace()) {
            val at = maxOf(head.lastIndexOf(' '), head.lastIndexOf('\n'))
            if (at > 0) head = head.substring(0, at).trimEnd()
        }
        return "$head\u2026"
    }

    /** [head] followed by a tappable [label] in the accent color. */
    private fun withLink(head: String, label: String, onTap: () -> Unit): CharSequence {
        val color = attrColor(com.google.android.material.R.attr.colorPrimary)
        val text = SpannableStringBuilder(head)
        if (head.isNotEmpty()) text.append(' ')
        val start = text.length
        text.append(label)
        text.setSpan(object : ClickableSpan() {
            override fun onClick(widget: View) = onTap()
            override fun updateDrawState(ds: TextPaint) {
                ds.color = color
                ds.isUnderlineText = false
            }
        }, start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    private companion object {
        /** How many lines a History entry shows before it is opened (Isaac, 2026-12-13). */
        const val COLLAPSED_LINES = 4
    }
}
