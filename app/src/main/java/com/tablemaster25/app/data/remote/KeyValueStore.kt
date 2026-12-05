package com.tablemaster25.app.data.remote

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap

interface KeyValueStore {
    fun getString(key: String, default: String = ""): String
    fun putString(key: String, value: String)
    fun getLong(key: String, default: Long = 0L): Long
    fun putLong(key: String, value: Long)
    fun clear()
}

class SharedPreferencesKeyValueStore(
    context: Context,
    prefsName: String
) : KeyValueStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun getString(key: String, default: String): String =
        prefs.getString(key, default).orEmpty()

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getLong(key: String, default: Long): Long =
        prefs.getLong(key, default)

    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }
}

class InMemoryKeyValueStore : KeyValueStore {
    private val strings = ConcurrentHashMap<String, String>()
    private val longs = ConcurrentHashMap<String, Long>()

    override fun getString(key: String, default: String): String = strings[key] ?: default
    override fun putString(key: String, value: String) { strings[key] = value }
    override fun getLong(key: String, default: Long): Long = longs[key] ?: default
    override fun putLong(key: String, value: Long) { longs[key] = value }
    override fun clear() {
        strings.clear()
        longs.clear()
    }
}
