package com.example.slimapp.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

class LiveRepository(context: Context) {

    companion object {
        const val GROUP_FAVORITES = "★ 我的收藏"
        const val ASPECT_FILL = 0
        const val ASPECT_FIT = 1
        const val DEFAULT_USER_AGENT = "Lavf/58.76.100"

        private const val PREFS_NAME = "live_tv_prefs"
        private const val KEY_LAST_CHANNEL_ID = "last_channel_id"
        private const val KEY_ASPECT_MODE = "aspect_mode"
        private const val KEY_USER_AGENT = "user_agent"
        private const val KEY_SUBSCRIPTION_URL = "subscription_url"
        private const val KEY_SOURCE_LABEL = "source_label"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val dbHelper = LiveDbHelper(context)

    fun getLastChannelId(): Long = prefs.getLong(KEY_LAST_CHANNEL_ID, -1L)
    fun saveLastChannelId(id: Long) = prefs.edit().putLong(KEY_LAST_CHANNEL_ID, id).apply()

    fun getAspectRatioMode(): Int = prefs.getInt(KEY_ASPECT_MODE, ASPECT_FILL)
    fun saveAspectRatioMode(mode: Int) = prefs.edit().putInt(KEY_ASPECT_MODE, mode).apply()

    fun getUserAgent(): String = prefs.getString(KEY_USER_AGENT, DEFAULT_USER_AGENT) ?: DEFAULT_USER_AGENT
    fun saveUserAgent(ua: String) = prefs.edit().putString(KEY_USER_AGENT, ua).apply()

    fun getSubscriptionUrl(): String = prefs.getString(KEY_SUBSCRIPTION_URL, "") ?: ""

    fun replaceChannelsPreservingFavorites(
        newChannels: List<ChannelItem>,
        sourceLabel: String,
        subscriptionUrl: String?
    ) {
        val db = dbHelper.writableDatabase
        val existingFavNames = HashSet<String>()
        db.rawQuery("SELECT name FROM channels WHERE is_favorite = 1", null).use { cursor ->
            while (cursor.moveToNext()) {
                existingFavNames.add(cursor.getString(0))
            }
        }

        db.beginTransaction()
        try {
            db.delete("channels", null, null)
            newChannels.forEachIndexed { index, ch ->
                val urlsJson = JSONArray().apply {
                    ch.urls.forEach { put(it) }
                }.toString()
                val cv = ContentValues().apply {
                    put("sort_order", index)
                    put("group_name", ch.group)
                    put("name", ch.name)
                    put("urls_json", urlsJson)
                    put("is_favorite", if (existingFavNames.contains(ch.name)) 1 else 0)
                }
                db.insert("channels", null, cv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        val editor = prefs.edit().putString(KEY_SOURCE_LABEL, sourceLabel)
        if (!subscriptionUrl.isNullOrBlank()) {
            editor.putString(KEY_SUBSCRIPTION_URL, subscriptionUrl)
        }
        editor.apply()
    }

    fun clearAllSources() {
        dbHelper.writableDatabase.delete("channels", null, null)
        prefs.edit().remove(KEY_LAST_CHANNEL_ID).apply()
    }

    fun toggleFavorite(channelId: Long): Boolean {
        val db = dbHelper.writableDatabase
        var currentFav = false
        db.rawQuery("SELECT is_favorite FROM channels WHERE id = ?", arrayOf(channelId.toString())).use { c ->
            if (c.moveToFirst()) {
                currentFav = c.getInt(0) == 1
            }
        }
        val nextFav = !currentFav
        val cv = ContentValues().apply { put("is_favorite", if (nextFav) 1 else 0) }
        db.update("channels", cv, "id = ?", arrayOf(channelId.toString()))
        return nextFav
    }

    fun getAllChannels(): List<ChannelItem> {
        val list = ArrayList<ChannelItem>()
        val db = dbHelper.readableDatabase
        db.rawQuery(
            "SELECT id, group_name, name, urls_json, is_favorite FROM channels ORDER BY is_favorite DESC, sort_order ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(readRow(cursor))
            }
        }
        return list
    }

    fun getGroups(): List<String> {
        val result = ArrayList<String>()
        val db = dbHelper.readableDatabase
        var hasFavorites = false
        db.rawQuery("SELECT COUNT(1) FROM channels WHERE is_favorite = 1", null).use { c ->
            if (c.moveToFirst() && c.getInt(0) > 0) {
                hasFavorites = true
            }
        }
        if (hasFavorites) {
            result.add(GROUP_FAVORITES)
        }
        db.rawQuery("SELECT group_name FROM channels GROUP BY group_name ORDER BY MIN(sort_order) ASC", null).use { c ->
            while (c.moveToNext()) {
                result.add(c.getString(0))
            }
        }
        return result
    }

    fun getChannelsByGroup(group: String): List<ChannelItem> {
        val list = ArrayList<ChannelItem>()
        val db = dbHelper.readableDatabase
        val cursor = if (group == GROUP_FAVORITES) {
            db.rawQuery(
                "SELECT id, group_name, name, urls_json, is_favorite FROM channels WHERE is_favorite = 1 ORDER BY sort_order ASC",
                null
            )
        } else {
            db.rawQuery(
                "SELECT id, group_name, name, urls_json, is_favorite FROM channels WHERE group_name = ? ORDER BY is_favorite DESC, sort_order ASC",
                arrayOf(group)
            )
        }
        cursor.use {
            while (it.moveToNext()) {
                list.add(readRow(it))
            }
        }
        return list
    }

    private fun readRow(cursor: android.database.Cursor): ChannelItem {
        val id = cursor.getLong(0)
        val group = cursor.getString(1)
        val name = cursor.getString(2)
        val json = cursor.getString(3)
        val fav = cursor.getInt(4) == 1
        val urls = ArrayList<String>()
        val arr = JSONArray(json)
        for (i in 0 until arr.length()) {
            val u = arr.optString(i)
            if (u.isNotEmpty()) urls.add(u)
        }
        return ChannelItem(id = id, group = group, name = name, urls = urls, isFavorite = fav)
    }

    private class LiveDbHelper(context: Context) : SQLiteOpenHelper(context, "slim_live.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE channels (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    sort_order INTEGER NOT NULL,
                    group_name TEXT NOT NULL,
                    name TEXT NOT NULL,
                    urls_json TEXT NOT NULL,
                    is_favorite INTEGER NOT NULL DEFAULT 0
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
