package com.kafkasl.phonewhisper

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import java.io.File

/** The app's Context for unit tests: settings in memory, and files in [files]. */
internal class FakeContext(private val files: File? = null) : Application() {
    private val prefs = mutableMapOf<String, MemoryPrefs>()
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = synchronized(prefs) { prefs.getOrPut(name) { MemoryPrefs() } }
    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = files!!
}

/** SharedPreferences in memory; commits on apply(). */
internal class MemoryPrefs(val values: MutableMap<String, Any?> = mutableMapOf()) : SharedPreferences {
    override fun getAll(): MutableMap<String, *> = values.toMutableMap()
    override fun getString(key: String, defValue: String?) = values[key] as String? ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?) = values[key] as MutableSet<String>? ?: defValues
    override fun getInt(key: String, defValue: Int) = values[key] as Int? ?: defValue
    override fun getLong(key: String, defValue: Long) = values[key] as Long? ?: defValue
    override fun getFloat(key: String, defValue: Float) = values[key] as Float? ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = values[key] as Boolean? ?: defValue
    override fun contains(key: String) = key in values
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        val puts = mutableMapOf<String, Any?>()
        val removes = mutableSetOf<String>()
        var clear = false
        override fun putString(key: String, value: String?) = also { puts[key] = value }
        override fun putStringSet(key: String, value: MutableSet<String>?) = also { puts[key] = value }
        override fun putInt(key: String, value: Int) = also { puts[key] = value }
        override fun putLong(key: String, value: Long) = also { puts[key] = value }
        override fun putFloat(key: String, value: Float) = also { puts[key] = value }
        override fun putBoolean(key: String, value: Boolean) = also { puts[key] = value }
        override fun remove(key: String) = also { removes += key }
        override fun clear() = also { clear = true }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            if (clear) values.clear()
            removes.forEach { values.remove(it) }
            values.putAll(puts)
        }
    }
}
