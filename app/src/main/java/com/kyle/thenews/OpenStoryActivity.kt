package com.kyle.thenews

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.kyle.thenews.widget.NewsWidget

/**
 * Invisible stop between a widget tap and the browser: marks the story as opened
 * (so its NEW badge goes away), then opens the article.
 */
class OpenStoryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.data?.toString().orEmpty()
        val storyId = intent.getStringExtra(EXTRA_STORY_ID) ?: url
        if (storyId.isNotEmpty()) markOpenedAndRedraw(this, storyId)
        if (url.isNotEmpty()) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                // No browser to open it with; nothing else to do
            }
        }
        finish()
    }

    companion object {
        const val EXTRA_STORY_ID = "story_id"

        fun intentFor(context: Context, item: NewsItem): Intent =
            Intent(context, OpenStoryActivity::class.java)
                .setData(Uri.parse(item.url))
                .putExtra(EXTRA_STORY_ID, StoryState.id(item))

        /** Used by the app screen too, so opening there clears the widget's badge. */
        fun markOpenedAndRedraw(context: Context, storyId: String) {
            StoryState.markOpened(context, storyId)
            WorkManager.getInstance(context).enqueue(OneTimeWorkRequestBuilder<RedrawWorker>().build())
        }
    }
}

/** Redraws the widgets from what's already saved; no download. */
class RedrawWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        NewsWidget.redrawAll(applicationContext, refreshing = false)
        return Result.success()
    }
}
