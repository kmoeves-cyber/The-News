package com.kyle.thenews.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.kyle.thenews.MainActivity
import com.kyle.thenews.NewsFeed
import com.kyle.thenews.NewsItem
import com.kyle.thenews.NewsStore
import com.kyle.thenews.R
import com.kyle.thenews.RefreshWorker
import com.kyle.thenews.timeAgo

class NewsWidget : GlanceAppWidget() {

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            GlanceTheme {
                // Reading these makes the widget redraw whenever redrawAll() bumps them
                val version = currentState(VERSION) ?: 0L
                val refreshing = currentState(REFRESHING) ?: false
                WidgetBody(
                    feed = NewsStore.feed(context),
                    error = NewsStore.error(context),
                    refreshing = refreshing,
                    version = version,
                )
            }
        }
    }

    companion object {
        val VERSION = longPreferencesKey("version")
        val REFRESHING = booleanPreferencesKey("refreshing")

        /** Tells every placed widget to redraw from the saved news. */
        suspend fun redrawAll(context: Context, refreshing: Boolean) {
            val ids = GlanceAppWidgetManager(context).getGlanceIds(NewsWidget::class.java)
            ids.forEach { id ->
                updateAppWidgetState(context, id) { prefs ->
                    prefs[VERSION] = System.currentTimeMillis()
                    prefs[REFRESHING] = refreshing
                }
                NewsWidget().update(context, id)
            }
        }
    }
}

@Composable
private fun WidgetBody(feed: NewsFeed?, error: String?, refreshing: Boolean, @Suppress("UNUSED_PARAMETER") version: Long) {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .cornerRadius(20.dp)
            .background(GlanceTheme.colors.widgetBackground)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Header(feed, refreshing)
        Spacer(GlanceModifier.height(6.dp))
        val stories = feed?.items.orEmpty()
        if (stories.isEmpty()) {
            Text(
                text = error ?: if (feed == null) "Loading the latest AI news…"
                else "No stories yet. The first batch shows up after the next update.",
                style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 13.sp),
            )
        } else {
            LazyColumn(modifier = GlanceModifier.fillMaxSize()) {
                items(stories, itemId = { it.url.hashCode().toLong() + it.title.hashCode() }) { item ->
                    StoryRow(item)
                }
            }
        }
    }
}

@Composable
private fun Header(feed: NewsFeed?, refreshing: Boolean) {
    Row(
        modifier = GlanceModifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = GlanceModifier.defaultWeight().clickable(actionStartActivity<MainActivity>())
        ) {
            Text(
                text = "AI Today",
                style = TextStyle(
                    color = GlanceTheme.colors.onSurface,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                ),
            )
            val updated = feed?.updatedMillis?.let { timeAgo(it) }.orEmpty()
            Text(
                text = when {
                    refreshing -> "Refreshing…"
                    updated.isNotEmpty() -> "What it means for you · $updated"
                    else -> "What it means for you"
                },
                style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 11.sp),
                maxLines = 1,
            )
        }
        Image(
            provider = ImageProvider(R.drawable.ic_refresh),
            contentDescription = "Refresh",
            colorFilter = ColorFilter.tint(GlanceTheme.colors.primary),
            modifier = GlanceModifier
                .size(36.dp)
                .padding(6.dp)
                .clickable(actionRunCallback<RefreshCallback>()),
        )
    }
}

@Composable
private fun StoryRow(item: NewsItem) {
    val open = if (item.url.isNotEmpty()) {
        GlanceModifier.clickable(actionStartActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.url))))
    } else {
        GlanceModifier
    }
    Column(modifier = GlanceModifier.fillMaxWidth().padding(vertical = 6.dp).then(open)) {
        Text(
            text = listOf(item.tag.uppercase(), item.source).filter { it.isNotEmpty() }.joinToString("  ·  "),
            style = TextStyle(
                color = GlanceTheme.colors.primary,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
        )
        Text(
            text = item.title,
            style = TextStyle(
                color = GlanceTheme.colors.onSurface,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 2,
        )
        if (item.blurb.isNotEmpty() && item.blurb != item.title) {
            Text(
                text = item.blurb,
                style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 12.sp),
                maxLines = 3,
            )
        }
        Spacer(GlanceModifier.height(6.dp))
        Box(
            modifier = GlanceModifier
                .fillMaxWidth()
                .height(1.dp)
                .background(GlanceTheme.colors.outline),
        ) {}
    }
}

/** The refresh button on the widget. */
class RefreshCallback : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        NewsWidget.redrawAll(context, refreshing = true)
        RefreshWorker.runNow(context)
    }
}

class NewsWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = NewsWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        RefreshWorker.schedule(context)
        RefreshWorker.runNow(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        RefreshWorker.cancel(context)
    }
}
