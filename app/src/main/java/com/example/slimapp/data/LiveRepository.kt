package com.example.slimapp.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class LiveRepository(context: Context) {

    companion object {
        const val DEFAULT_USER_AGENT = "IPTVPlayer/1.0 (Android)"
        const val ASPECT_ORIGINAL = 0
        const val ASPECT_16_9 = 1
        const val ASPECT_4_3 = 2
        const val ASPECT_21_9 = 3
        const val ASPECT_FILL = 4
        const val GROUP_FAVORITES = "我的收藏"

        const val DECODE_AUTO = 0
        const val DECODE_PREFER_SW = 1

        private const val PREFS_NAME = "slim_iptv_prefs"
        private const val KEY_LAST_CHANNEL_ID = "last_channel_id"
        private const val KEY_PREV_CHANNEL_ID = "prev_channel_id"
        private const val KEY_ASPECT_RATIO = "aspect_ratio_mode"
        private const val KEY_DECODE_MODE = "decode_mode"
        private const val KEY_USER_AGENT = "user_agent"
        private const val KEY_SUB_URL = "subscription_url"
        private const val KEY_SOURCE_LABEL = "source_label"
        private const val KEY_BUILTIN_INITIALIZED = "builtin_initialized"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val dbHelper = LiveDbHelper(context)

    fun getAllChannels(): List<ChannelItem> {
        val db = dbHelper.readableDatabase
        val cursor = db.rawQuery(
            """
            SELECT id, group_name, name, urls_joined, is_favorite
            FROM channels
            ORDER BY is_favorite DESC, sort_order ASC, id ASC
            """.trimIndent(),
            null
        )
        val result = ArrayList<ChannelItem>()
        cursor.use {
            while (it.moveToNext()) {
                val urls = it.getString(3).orEmpty()
                    .split("\n")
                    .map { u -> u.trim() }
                    .filter { u -> u.isNotEmpty() }
                if (urls.isNotEmpty()) {
                    result.add(
                        ChannelItem(
                            id = it.getLong(0),
                            group = it.getString(1).orEmpty().ifBlank { "默认分组" },
                            name = it.getString(2).orEmpty(),
                            urls = urls,
                            isFavorite = it.getInt(4) == 1
                        )
                    )
                }
            }
        }
        return result
    }

    fun getGroups(): List<String> {
        val all = getAllChannels()
        if (all.isEmpty()) return emptyList()

        val orderedGroups = LinkedHashSet<String>()
        if (all.any { it.isFavorite }) {
            orderedGroups.add(GROUP_FAVORITES)
        }
        for (ch in all) {
            orderedGroups.add(ch.group)
        }
        return orderedGroups.toList()
    }

    fun getChannelsByGroup(groupName: String): List<ChannelItem> {
        val all = getAllChannels()
        val filtered = if (groupName == GROUP_FAVORITES) {
            all.filter { it.isFavorite }
        } else {
            all.filter { it.group == groupName }
        }
        return filtered.sortedWith(
            compareByDescending<ChannelItem> { it.isFavorite }
                .thenBy { it.id }
        )
    }

    fun toggleFavorite(channelId: Long): Boolean {
        val db = dbHelper.writableDatabase
        val cursor = db.rawQuery("SELECT is_favorite FROM channels WHERE id = ?", arrayOf(channelId.toString()))
        var nextFav = false
        cursor.use {
            if (it.moveToFirst()) {
                nextFav = it.getInt(0) != 1
            }
        }
        db.execSQL(
            "UPDATE channels SET is_favorite = ? WHERE id = ?",
            arrayOf(if (nextFav) 1 else 0, channelId)
        )
        return nextFav
    }

    fun replaceChannelsPreservingFavorites(
        parsed: List<ChannelItem>,
        sourceLabel: String,
        subscriptionUrl: String?
    ) {
        val oldFavNames = getAllChannels()
            .filter { it.isFavorite }
            .map { it.name }
            .toSet()

        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM channels")
            parsed.forEachIndexed { index, item ->
                val isFav = if (oldFavNames.contains(item.name)) 1 else 0
                val urlsJoined = item.urls.joinToString("\n")
                db.execSQL(
                    "INSERT INTO channels(group_name, name, urls_joined, is_favorite, sort_order) VALUES(?, ?, ?, ?, ?)",
                    arrayOf(item.group.ifBlank { "默认分组" }, item.name, urlsJoined, isFav, index)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        prefs.edit()
            .putString(KEY_SOURCE_LABEL, sourceLabel)
            .putString(KEY_SUB_URL, subscriptionUrl ?: "")
            .apply()
    }

    fun clearAllSources() {
        val db = dbHelper.writableDatabase
        db.execSQL("DELETE FROM channels")
        prefs.edit()
            .remove(KEY_LAST_CHANNEL_ID)
            .remove(KEY_PREV_CHANNEL_ID)
            .remove(KEY_SUB_URL)
            .remove(KEY_SOURCE_LABEL)
            .apply()
    }

    fun saveLastChannelId(channelId: Long) {
        val currentLast = prefs.getLong(KEY_LAST_CHANNEL_ID, -1L)
        val editor = prefs.edit()
        if (currentLast > 0L && currentLast != channelId) {
            editor.putLong(KEY_PREV_CHANNEL_ID, currentLast)
        }
        editor.putLong(KEY_LAST_CHANNEL_ID, channelId).apply()
    }

    fun getLastChannelId(): Long = prefs.getLong(KEY_LAST_CHANNEL_ID, -1L)

    fun getPreviousChannelId(): Long = prefs.getLong(KEY_PREV_CHANNEL_ID, -1L)

    fun saveAspectRatioMode(mode: Int) {
        prefs.edit().putInt(KEY_ASPECT_RATIO, mode).apply()
    }

    fun getAspectRatioMode(): Int = prefs.getInt(KEY_ASPECT_RATIO, ASPECT_ORIGINAL)

    fun saveDecodeMode(mode: Int) {
        val normalized = if (mode == DECODE_PREFER_SW) DECODE_PREFER_SW else DECODE_AUTO
        prefs.edit().putInt(KEY_DECODE_MODE, normalized).apply()
    }

    fun getDecodeMode(): Int = prefs.getInt(KEY_DECODE_MODE, DECODE_AUTO)

    fun saveUserAgent(ua: String) {
        prefs.edit().putString(KEY_USER_AGENT, ua).apply()
    }

    fun getUserAgent(): String = prefs.getString(KEY_USER_AGENT, DEFAULT_USER_AGENT)
        .orEmpty()
        .ifBlank { DEFAULT_USER_AGENT }

    fun getSubscriptionUrl(): String = prefs.getString(KEY_SUB_URL, "").orEmpty()

    fun isBuiltinInitialized(): Boolean = prefs.getBoolean(KEY_BUILTIN_INITIALIZED, false)

    fun markBuiltinInitialized() {
        prefs.edit().putBoolean(KEY_BUILTIN_INITIALIZED, true).apply()
    }

    private class LiveDbHelper(context: Context) : SQLiteOpenHelper(
        context,
        "slim_iptv.db",
        null,
        1
    ) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE channels(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    group_name TEXT NOT NULL,
                    name TEXT NOT NULL,
                    urls_joined TEXT NOT NULL,
                    is_favorite INTEGER NOT NULL DEFAULT 0,
                    sort_order INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS channels")
            onCreate(db)
        }
    }
}
