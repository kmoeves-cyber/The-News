package com.kyle.thenews

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Remembers, on this phone, when each story first showed up and which ones you've opened.
 * A story counts as NEW for its first 2 hours (one batch), or until you open it.
 */
object StoryState {
    private const val PREFS = "story_state"
    private const val KEY_FIRST_SEEN = "first_seen"
    private const val KEY_OPENED = "opened"
    const val NEW_FOR_MILLIS = 2 * 60 * 60 * 1000L

    fun id(item: NewsItem): String = item.url.ifEmpty { item.title }

    /** A cheap, read-only copy for drawing one screen of stories. */
    class Snapshot(private val firstSeen: Map<String, Long>, private val opened: Set<String>) {
        fun isNew(item: NewsItem, now: Long = System.currentTimeMillis()): Boolean {
            val id = id(item)
            val seen = firstSeen[id] ?: return false
            return id !in opened && now - seen < NEW_FOR_MILLIS
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun snapshot(context: Context): Snapshot {
        val prefs = prefs(context)
        return Snapshot(readMap(prefs.getString(KEY_FIRST_SEEN, null)), readSet(prefs.getString(KEY_OPENED, null)))
    }

    /** Called when a fresh batch is saved: stamps new stories and forgets ones that left the feed. */
    @Synchronized
    fun recordBatch(context: Context, items: List<NewsItem>, now: Long = System.currentTimeMillis()) {
        val prefs = prefs(context)
        val oldSeen = readMap(prefs.getString(KEY_FIRST_SEEN, null))
        val ids = items.map(::id).toSet()
        val seen = JSONObject()
        ids.forEach { seen.put(it, oldSeen[it] ?: now) }
        val opened = JSONArray()
        readSet(prefs.getString(KEY_OPENED, null)).filter { it in ids }.forEach { opened.put(it) }
        prefs.edit()
            .putString(KEY_FIRST_SEEN, seen.toString())
            .putString(KEY_OPENED, opened.toString())
            .apply()
    }

    @Synchronized
    fun markOpened(context: Context, storyId: String) {
        val prefs = prefs(context)
        val opened = readSet(prefs.getString(KEY_OPENED, null)) + storyId
        val array = JSONArray()
        opened.forEach { array.put(it) }
        prefs.edit().putString(KEY_OPENED, array.toString()).apply()
    }

    private fun readMap(json: String?): Map<String, Long> =
        try {
            val o = JSONObject(json ?: "{}")
            o.keys().asSequence().associateWith { o.getLong(it) }
        } catch (e: Exception) {
            emptyMap()
        }

    private fun readSet(json: String?): Set<String> =
        try {
            val a = JSONArray(json ?: "[]")
            (0 until a.length()).map { a.getString(it) }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
}
