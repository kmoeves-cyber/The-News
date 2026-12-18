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
            val json = withContext(Dispatchers.IO) {
                NewsSource.download(NewsStore.token(context))
            }
            val feed = NewsSource.parse(json) // make sure it's valid before keeping it
            StoryState.recordBatch(context, feed.items)
            NewsStore.saveFeed(context, json)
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

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
        }
    }
}
