package com.kyle.thenews

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.kyle.thenews.widget.NewsWidget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Downloads the latest news.json, saves it, and redraws every widget. */
class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        try {
            val json = withContext(Dispatchers.IO) { NewsSource.download() }
            val feed = NewsSource.parse(json) // make sure it's valid before keeping it
            StoryState.recordBatch(context, feed.items)
            NewsStore.saveFeed(context, json)
            // News over 2 hours old? Ask GitHub to make more, then look again once it's had time
            val asked = withContext(Dispatchers.IO) { RunTrigger.maybeTrigger(context, feed) }
            val now = System.currentTimeMillis()
            val askedAt = RunTrigger.lastTrigger(context)
            when {
                asked -> fetchLater(context, minutes = 9)
                // Still waiting on a batch we asked for: look again in a few minutes (for up to 40)
                askedAt > feed.updatedMillis && now - askedAt < 40 * 60_000L &&
                    RunTrigger.problem(context) == null -> fetchLater(context, minutes = 4)
                // Otherwise check right when this batch turns 2 hours old, so the ask isn't late
                NewsStore.token(context).isNotBlank() -> {
                    val due = feed.updatedMillis + RunTrigger.STALE_AFTER_MILLIS + 60_000L
                    if (due > now) fetchLater(context, minutes = (due - now + 59_999L) / 60_000L)
                }
            }
        } catch (e: Exception) {
            NewsStore.saveError(context, e.message ?: "Couldn't reach GitHub")
        }
        NewsWidget.redrawAll(context, refreshing = false)
        // Even on failure: the next scheduled run will simply try again
        return Result.success()
    }

    companion object {
        private const val PERIODIC = "news-refresh"
        private const val NOW = "news-refresh-now"
        private const val SOON = "news-refresh-soon"
        private const val AFTER_RUN = "news-refresh-after-run"

        /** Every 30 minutes, whenever there's internet. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<RefreshWorker>(30, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** Right now, e.g. when the refresh button is tapped. */
        fun runNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<RefreshWorker>().build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, request)
        }

        /** One more fetch after a delay, to pick up a batch we just asked GitHub for. */
        fun fetchLater(context: Context, minutes: Long) {
            val request = OneTimeWorkRequestBuilder<RefreshWorker>()
                .setInitialDelay(minutes, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(AFTER_RUN, ExistingWorkPolicy.REPLACE, request)
        }

        /** A fetch soon, unless one is already waiting. Used by the widget's own 30-minute tick. */
        fun runSoon(context: Context) {
            val request = OneTimeWorkRequestBuilder<RefreshWorker>()
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(SOON, ExistingWorkPolicy.KEEP, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
        }
    }
}
