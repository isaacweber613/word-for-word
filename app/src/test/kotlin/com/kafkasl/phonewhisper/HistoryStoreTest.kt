package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** A History file that can't be read is never replaced by an empty one. */
class HistoryStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val app by lazy { FakeContext(folder.root) }
    private val file by lazy { File(folder.root, "history.json") }

    private fun texts() = HistoryStore.all(app).map { it.text }
    private fun aside() = folder.root.listFiles()!!.filter { it.name.startsWith("history-unreadable-") }

    @Test fun aDamagedFileIsKeptAndNewEntriesStillSave() {
        HistoryStore.add(app, "old", "m")
        val damaged = file.readText().dropLast(5)
        file.writeText(damaged)
        assertEquals(emptyList<String>(), texts())
        HistoryStore.add(app, "new", "m")
        assertEquals(listOf("new"), texts())
        assertEquals(listOf(damaged), aside().map { it.readText() })
    }

    @Test fun aSecondDamagedFileDoesNotReplaceTheFirst() {
        for (text in listOf("first", "second")) { file.writeText(text); texts() }
        assertEquals(setOf("first", "second"), aside().map { it.readText() }.toSet())
    }

    @Test fun aFileTheStorageCannotReadNowIsNotReplaced() {
        file.mkdir() // reading it throws an IOException
        assertEquals(emptyList<String>(), texts())
        assertThrows(IOException::class.java) { HistoryStore.add(app, "new", "m") }
        assertTrue(file.isDirectory)
        file.delete()
        HistoryStore.add(app, "new", "m")
        assertEquals(listOf("new"), texts())
    }

    @Test fun aKeptFileGoesWhenItsEntriesWouldHave() {
        val old = System.currentTimeMillis() - 25L * 60 * 60 * 1000
        fun damaged() { file.writeText("damaged"); file.setLastModified(old); texts() }
        val prefs = app.getSharedPreferences("phonewhisper", 0)
        prefs.edit().putBoolean("keep_history_forever", true).apply()
        damaged()
        val audio = File(HistoryStore.audioDir(app).apply { mkdirs() }, "1.ogg").apply { writeText("sound"); setLastModified(old) }
        HistoryStore.add(app, "new", "m")
        assertEquals(1, aside().size)
        assertTrue(audio.exists())
        prefs.edit().putBoolean("keep_history_forever", false).apply()
        texts()
        assertEquals("entries go after 24 hours", 0, aside().size)
        assertFalse(audio.exists())
        assertEquals(listOf("new"), texts())
    }

    @Test fun clearingHistoryDeletesAKeptFileToo() {
        file.writeText("damaged")
        texts()
        assertEquals(1, aside().size)
        HistoryStore.clear(app)
        assertEquals(0, folder.root.list()!!.size)
    }
}
