package com.kafkasl.phonewhisper

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.sqrt

/**
 * Speaker labels on files shared to the app (Isaac, 2026-12-16): "the same speaker labels on the app, but only when
 * it goes through the share sheet", an option shown only with Yiddish picked. The Yiddish model server marks each
 * word with its speaker and sends each speaker's voice centre (256 numbers it already works out to tell voices apart,
 * so nothing more is computed for them). The app then:
 *  - joins the speakers of a long file's 5-minute pieces (and of several files shared together) when their voices
 *    are at least [JOIN] alike, so "Speaker 1" stays one person through the whole share;
 *  - names a speaker with a name given earlier in History when the voice is at least [MATCH] alike to the named
 *    one ("only if it was given a name ... with pretty high confidence that it's the same voice").
 * Named voices stay on this phone ([FILE]); nothing about them is sent anywhere.
 */
object Speakers {
    const val PREF = "share_speakers"
    private const val FILE = "voices.json"

    /**
     * Voice likeness (cosine of two voice centres) from which two pieces' speakers are one person. Measured
     * 2026-12-16 on the speaker-label test recordings (15 files, 9 hours, 306 speaker centres of 5-minute pieces;
     * yiddish-stt E:/yiddish-stt/scratch/diar/xfile): at 0.8 no two voices of one file were joined (0 of 2,739
     * pairs; 1 at 0.75) and one voice was found again in another piece of its file 94.4% of the time.
     */
    const val JOIN = 0.8f

    /**
     * Voice likeness from which a speaker gets a name given earlier ("pretty high confidence", Isaac). Same test: at
     * 0.9, 12 of 41,137 pairs of different people from different recordings matched, all of them one pair of
     * speakers that may be one person under two names (0 at 0.93), and one voice was found again 82.9% of the time.
     */
    const val MATCH = 0.9f

    fun enabled(p: SharedPreferences) = YiddishServer.enabled(p) && p.getBoolean(PREF, false)

    /** One piece's answer: its words in turns (speaker number in the piece, text), and each speaker's voice centre. */
    class Piece(val turns: List<Pair<Int, String>>, val prints: List<FloatArray>)

    /** The speakers in a finished job's answer, or null when it has none (labels off, or they failed). */
    fun parse(job: JSONObject?): Piece? {
        val words = job?.optJSONArray("words") ?: return null
        val prints = job.optJSONObject("speakers")?.optJSONArray("prints") ?: return null
        val centres = List(prints.length()) { i -> unit(prints.getJSONArray(i).let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }) }
        if (centres.isEmpty()) return null
        val turns = mutableListOf<Pair<Int, StringBuilder>>()
        for (i in 0 until words.length()) {
            val w = words.getJSONObject(i)
            val k = w.optInt("spk", 0).coerceIn(0, centres.size - 1)
            val t = w.optString("w").trim()
            if (t.isEmpty()) continue
            if (turns.isNotEmpty() && turns.last().first == k) turns.last().second.append(' ').append(t)
            else turns += k to StringBuilder(t)
        }
        return Piece(turns.map { it.first to it.second.toString() }, centres)
    }

    private fun unit(v: FloatArray): FloatArray {
        val n = sqrt(v.fold(0f) { s, x -> s + x * x })
        return if (n > 0f) FloatArray(v.size) { v[it] / n } else v
    }

    fun alike(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in 0 until minOf(a.size, b.size)) s += a[i] * b[i]
        return s
    }

    /**
     * Each speaker of [found] gets one of [known] (one each at most), the most alike pairs first, when they are at
     * least [least] alike; null for the others.
     */
    fun pair(found: List<FloatArray>, known: List<FloatArray>, least: Float): List<Int?> {
        val pairs = found.indices.flatMap { i -> known.indices.map { j -> Triple(i, j, alike(found[i], known[j])) } }
            .filter { it.third >= least }.sortedByDescending { it.third }
        val out = MutableList<Int?>(found.size) { null }
        val taken = mutableSetOf<Int>()
        for ((i, j, _) in pairs) if (out[i] == null && j !in taken) { out[i] = j; taken += j }
        return out
    }

    /** One share's speakers, across its pieces and files: each one's voice centre, the sum of its pieces' centres. */
    class Share {
        private val sums = mutableListOf<FloatArray>()
        val prints: List<FloatArray> get() = sums.map { unit(it) }

        /** [piece]'s turns with this share's speaker numbers. */
        fun add(piece: Piece): List<Pair<Int, String>> {
            val known = prints
            val got = pair(piece.prints, known, JOIN)
            val ids = piece.prints.indices.map { i ->
                val j = got[i] ?: sums.size.also { sums += FloatArray(piece.prints[i].size) }
                val s = sums[j]
                for (d in s.indices) s[d] += piece.prints[i][d]
                j
            }
            return piece.turns.map { (k, t) -> ids[k] to t }
        }
    }

    /** A named voice kept on this phone. */
    class Voice(val name: String, val print: FloatArray)

    private val lock = Any()

    fun voices(ctx: Context): List<Voice> = synchronized(lock) {
        try {
            val arr = JSONArray(File(ctx.filesDir, FILE).takeIf { it.exists() }?.readText() ?: "[]")
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val p = o.getJSONArray("print")
                Voice(o.getString("name"), FloatArray(p.length()) { p.getDouble(it).toFloat() })
            }
        } catch (_: Exception) { emptyList() }
    }

    /** Keeps [print] under [name]; a voice already kept under that name takes the mean of the two. */
    fun remember(ctx: Context, name: String, print: FloatArray) = synchronized(lock) {
        val all = voices(ctx).toMutableList()
        val i = all.indexOfFirst { it.name == name }
        if (i >= 0) {
            val old = all[i].print
            all[i] = Voice(name, unit(FloatArray(print.size) { old.getOrElse(it) { 0f } + print[it] }))
        } else all += Voice(name, unit(print))
        val arr = JSONArray()
        for (v in all) arr.put(JSONObject().put("name", v.name).put("print", JSONArray(v.print.map { it.toDouble() })))
        val tmp = File(ctx.filesDir, "$FILE.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(File(ctx.filesDir, FILE))
    }

    /** Names given earlier for [prints] (null: none alike enough). */
    fun names(ctx: Context, prints: List<FloatArray>): List<String?> {
        val kept = voices(ctx)
        return pair(prints, kept.map { it.print }, MATCH).map { j -> j?.let { kept[it].name } }
    }

    /**
     * A transcription with speakers, as History keeps it: its files' turns (speaker number, text; -1 for a piece typed
     * without speakers), each speaker's voice centre, and the names given.
     */
    class Labels(val files: List<List<Pair<Int, String>>>, val prints: List<FloatArray>, val names: List<String?>) {
        /** Labels only when two or more people speak, or a named voice does. */
        private val shown = prints.size >= 2 || names.any { it != null }

        fun label(k: Int) = names.getOrNull(k)?.takeIf { it.isNotBlank() } ?: "Speaker ${k + 1}"

        fun text(): String = files.filter { it.isNotEmpty() }.joinToString("\n\n") { turns ->
            val merged = mutableListOf<Pair<Int, StringBuilder>>()
            for ((k, t) in turns) {
                if (merged.isNotEmpty() && (merged.last().first == k || k < 0)) merged.last().second.append(' ').append(t)
                else merged += k to StringBuilder(t)
            }
            if (!shown) merged.joinToString(" ") { it.second }
            else merged.joinToString("\n") { (k, t) -> if (k < 0) t.toString() else "${label(k)}: $t" }
        }

        /** The first words each speaker says, to tell them apart when naming them. */
        fun sample(k: Int): String =
            files.flatten().firstOrNull { it.first == k }?.second?.split(' ')?.take(8)?.joinToString(" ").orEmpty()

        fun withNames(names: List<String?>) = Labels(files, prints, names)

        fun toJson(): JSONObject = JSONObject()
            .put("files", JSONArray(files.map { f -> JSONArray(f.map { (k, t) -> JSONObject().put("k", k).put("t", t) }) }))
            .put("prints", JSONArray(prints.map { p -> JSONArray(p.map { it.toDouble() }) }))
            .put("names", JSONArray(names.map { it ?: JSONObject.NULL }))

        companion object {
            fun fromJson(o: JSONObject): Labels? = try {
                val f = o.getJSONArray("files")
                val p = o.getJSONArray("prints")
                val n = o.getJSONArray("names")
                Labels(
                    List(f.length()) { i -> f.getJSONArray(i).let { a -> List(a.length()) { j -> a.getJSONObject(j).let { it.getInt("k") to it.getString("t") } } } },
                    List(p.length()) { i -> p.getJSONArray(i).let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } } },
                    List(n.length()) { i -> if (n.isNull(i)) null else n.getString(i) })
            } catch (_: Exception) { null }
        }
    }
}
