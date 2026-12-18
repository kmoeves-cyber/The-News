package com.kyle.thenews

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * GitHub's own schedule often starts hours late or skips runs, but a "run now" request
 * starts right away. So when the news on this phone is over 2 hours old, the app sends
 * that request itself, using the token from "GitHub access" (Actions permission only).
 */
object RunTrigger {
    private const val DISPATCH_URL =
        "https://api.github.com/repos/kmoeves-cyber/The-News/actions/workflows/news.yml/dispatches"

    const val STALE_AFTER_MILLIS = 2 * 60 * 60 * 1000L
    /** After asking (or failing to), wait this long before asking again. */
    const val COOLDOWN_MILLIS = 45 * 60 * 1000L

    const val KEY_LAST_TRIGGER = "last_trigger"
    const val KEY_TRIGGER_PROBLEM = "trigger_problem"

    fun lastTrigger(context: Context): Long = NewsStore.prefs(context).getLong(KEY_LAST_TRIGGER, 0L)

    /** Something the user has to fix (expired or wrong token), or null. */
    fun problem(context: Context): String? = NewsStore.prefs(context).getString(KEY_TRIGGER_PROBLEM, null)

    /**
     * Quick test right after saving a token: can it see the news workflow?
     * Returns null if it works, or what's wrong. Call off the main thread.
     */
    fun testToken(token: String): String? {
        if (token.isBlank()) return "Paste a token first."
        val conn = URL(DISPATCH_URL.removeSuffix("/dispatches")).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Authorization", "Bearer ${token.trim()}")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            when (val code = conn.responseCode) {
                200 -> null
                401 -> "GitHub didn't accept that token. Check you copied all of it."
                403, 404 -> "That token can't see The-News Actions. Give it Actions: Read and write on The-News."
                else -> "GitHub answered HTTP $code. Try again in a minute."
            }
        } catch (e: IOException) {
            "Couldn't reach GitHub. Are you online?"
        } finally {
            conn.disconnect()
        }
    }

    /** Asks GitHub for a fresh batch if the news is stale. Returns true if it asked. Call off the main thread. */
    fun maybeTrigger(context: Context, feed: NewsFeed?, now: Long = System.currentTimeMillis()): Boolean {
        val token = NewsStore.token(context).trim()
        if (token.isEmpty()) return false
        val updated = feed?.updatedMillis ?: 0L
        if (updated > 0L && now - updated < STALE_AFTER_MILLIS) return false
        val prefs = NewsStore.prefs(context)
        if (now - prefs.getLong(KEY_LAST_TRIGGER, 0L) < COOLDOWN_MILLIS) return false

        val conn = URL(DISPATCH_URL).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write("""{"ref":"main"}""".toByteArray()) }
            val code = conn.responseCode

            val editor = prefs.edit().putLong(KEY_LAST_TRIGGER, now)
            if (code == 204 || code == 200) {
                editor.remove(KEY_TRIGGER_PROBLEM).apply()
                return true
            }
            val problem = when (code) {
                401 -> "GitHub rejected the token in GitHub access. It may have expired. Paste a new one."
                403, 404 -> "The token in GitHub access can't start runs. It needs Actions: Read and write on The-News."
                else -> null // a GitHub hiccup; the next check tries again
            }
            if (problem != null) editor.putString(KEY_TRIGGER_PROBLEM, problem)
            editor.apply()
            return false
        } catch (e: IOException) {
            return false // offline; the next check tries again
        } finally {
            conn.disconnect()
        }
    }
}
