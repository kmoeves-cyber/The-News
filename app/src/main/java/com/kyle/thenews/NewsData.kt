package com.kyle.thenews

import android.content.Context
import android.content.SharedPreferences
import android.text.format.DateFormat
import android.text.format.DateUtils
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.util.Date

data class NewsItem(
    val title: String,
    val blurb: String,
    val tag: String,
    val source: String,
    val url: String,
    val publishedMillis: Long,
    /** 1-5: how much Gemma thinks this changes everyday life. */
    val impact: Int,
)

data class NewsFeed(
    val updatedMillis: Long,
    /** When the next GitHub run is scheduled to start (0 if unknown). It can start late, never early. */
    val nextUpdateMillis: Long,
    val items: List<NewsItem>,
)

/** Where the GitHub Action saves the news. */
object NewsSource {
    private const val OWNER = "kmoeves-cyber"
    private const val REPO = "The-News"
    private const val PATH = "data/news.json"

    private const val PUBLIC_URL = "https://raw.githubusercontent.com/$OWNER/$REPO/main/$PATH"
    private const val PRIVATE_URL = "https://api.github.com/repos/$OWNER/$REPO/contents/$PATH?ref=main"

    /** Downloads news.json. Uses the token only if one is saved (needed while the repo is private). */
    fun download(token: String): String {
        val useToken = token.isNotBlank()
        val conn = URL(if (useToken) PRIVATE_URL else PUBLIC_URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.useCaches = false
            conn.setRequestProperty("Cache-Control", "no-cache")
            if (useToken) {
                conn.setRequestProperty("Authorization", "Bearer ${token.trim()}")
                conn.setRequestProperty("Accept", "application/vnd.github.raw+json")
                conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            }
            when (val code = conn.responseCode) {
                200 -> return conn.inputStream.bufferedReader().use { it.readText() }
                401 -> throw IOException("GitHub didn't accept the token. Check it in the app.")
                403, 404 -> throw IOException(
                    if (useToken) "The token can't read The-News repo (HTTP $code)."
                    else "Can't see the news file. The repo is private, so add a token in the app."
                )
                else -> throw IOException("GitHub answered HTTP $code")
            }
        } finally {
            conn.disconnect()
        }
    }

    fun parse(json: String): NewsFeed {
        val root = JSONObject(json)
        val array = root.optJSONArray("items")
        val items = buildList {
            if (array != null) {
                for (i in 0 until array.length()) {
                    val o = array.optJSONObject(i) ?: continue
                    val title = o.optString("title").trim()
                    if (title.isEmpty()) continue
                    add(
                        NewsItem(
                            title = title,
                            blurb = o.optString("blurb").trim(),
                            tag = o.optString("tag").trim(),
                            source = o.optString("source").trim(),
                            url = o.optString("url").trim(),
                            publishedMillis = parseTime(o.optString("published")),
                            impact = o.optInt("impact", 0).coerceIn(0, 5),
                        )
                    )
                }
            }
        }
        return NewsFeed(
            updatedMillis = parseTime(root.optString("updated")),
            nextUpdateMillis = parseTime(root.optString("next_update")),
            items = items,
        )
    }

    private fun parseTime(iso: String): Long =
        try {
            // Python writes "+00:00"; Instant wants "Z"
            Instant.parse(iso.replace("+00:00", "Z")).toEpochMilli()
        } catch (e: Exception) {
            0L
        }
}

/** Small on-device store for the latest news, the token and the last error. */
object NewsStore {
    private const val PREFS = "news_store"
    const val KEY_JSON = "json"
    const val KEY_FETCHED_AT = "fetched_at"
    const val KEY_ERROR = "error"
    const val KEY_TOKEN = "token"

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun feed(context: Context): NewsFeed? {
        val json = prefs(context).getString(KEY_JSON, null) ?: return null
        return try {
            NewsSource.parse(json)
        } catch (e: Exception) {
            null
        }
    }

    fun saveFeed(context: Context, json: String) {
        prefs(context).edit()
            .putString(KEY_JSON, json)
            .putLong(KEY_FETCHED_AT, System.currentTimeMillis())
            .remove(KEY_ERROR)
            .apply()
    }

    fun error(context: Context): String? = prefs(context).getString(KEY_ERROR, null)

    fun saveError(context: Context, message: String) {
        prefs(context).edit().putString(KEY_ERROR, message).apply()
    }

    fun token(context: Context): String = prefs(context).getString(KEY_TOKEN, "") ?: ""

    fun saveToken(context: Context, token: String) {
        prefs(context).edit().putString(KEY_TOKEN, token.trim()).apply()
    }
}

/** "2 hours ago", or "" if we don't know. */
fun timeAgo(millis: Long): String =
    if (millis <= 0L) ""
    else DateUtils.getRelativeTimeSpanString(
        millis,
        System.currentTimeMillis(),
        DateUtils.MINUTE_IN_MILLIS,
        DateUtils.FORMAT_ABBREV_RELATIVE,
    ).toString()

/**
 * The header line about the next batch, e.g. "NEXT BATCH AFTER 6:17 PM".
 * GitHub can start scheduled runs hours late, so it says "after", and admits it when overdue.
 */
fun nextBatchLabel(context: Context, feed: NewsFeed?, now: Long = System.currentTimeMillis()): String? {
    val next = feed?.nextUpdateMillis ?: 0L
    if (next <= 0L) return null
    if (next <= now) return "NEXT BATCH RUNNING LATE"
    val zone = ZoneId.systemDefault()
    val nextDay = Instant.ofEpochMilli(next).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val time = DateFormat.getTimeFormat(context).format(Date(next)).uppercase()
    val day = when (nextDay) {
        today -> ""
        today.plusDays(1) -> "TMRW "
        else -> ""
    }
    return "NEXT BATCH AFTER $day$time"
}
