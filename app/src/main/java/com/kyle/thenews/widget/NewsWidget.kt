package com.kyle.thenews.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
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
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontFamily
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.kyle.thenews.MainActivity
import com.kyle.thenews.NewsFeed
import com.kyle.thenews.NewsItem
import com.kyle.thenews.NewsStore
import com.kyle.thenews.OpenStoryActivity
import com.kyle.thenews.Palette
import com.kyle.thenews.R
import com.kyle.thenews.RefreshWorker
import com.kyle.thenews.RunTrigger
import com.kyle.thenews.StoryListActivity
import com.kyle.thenews.StoryState
import com.kyle.thenews.WIDGET_STORIES
import com.kyle.thenews.nextBatchLabel
import com.kyle.thenews.timeAgo

class NewsWidget : GlanceAppWidget() {

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            // Reading these makes the widget redraw whenever redrawAll() bumps them
            val version = currentState(VERSION) ?: 0L
            val refreshing = currentState(REFRESHING) ?: false
            val feed = NewsStore.feed(context)
            WidgetBody(
                feed = feed,
                error = NewsStore.error(context),
                status = when {
                    refreshing -> "SYNCING…"
                    RunTrigger.problem(context) != null -> "GITHUB KEY NEEDS A LOOK · OPEN APP"
                    else -> nextBatchLabel(context, feed)
                        ?: feed?.updatedMillis?.let { "LIVE FEED · " + timeAgo(it).uppercase() }
                        ?: "LIVE FEED"
                },
                refreshing = refreshing,
                stories = StoryState.snapshot(context),
                version = version,
            )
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

private fun neon(argb: Long) = ColorProvider(Color(argb))

private val TEXT = neon(Palette.TEXT)
private val TEXT_DIM = neon(Palette.TEXT_DIM)
private val TEXT_FAINT = neon(Palette.TEXT_FAINT)
private val CYAN = neon(Palette.CYAN)
private val VIOLET = neon(Palette.VIOLET)
private val METER_OFF = neon(Palette.METER_OFF)
private val SPACE = neon(Palette.SPACE)

@Composable
private fun WidgetBody(
    feed: NewsFeed?,
    error: String?,
    status: String,
    refreshing: Boolean,
    stories: StoryState.Snapshot,
    @Suppress("UNUSED_PARAMETER") version: Long,
) {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .cornerRadius(24.dp)
            .background(ImageProvider(R.drawable.widget_bg))
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Header(status, refreshing)
        Spacer(GlanceModifier.height(8.dp))
        // Glowing divider
        Box(
            modifier = GlanceModifier
                .fillMaxWidth()
                .height(1.dp)
                .background(ImageProvider(R.drawable.glow_line)),
        ) {}
        Spacer(GlanceModifier.height(10.dp))

        val allItems = feed?.items.orEmpty()
        // The batch has about 20 stories; the widget shows the best few, the full list has the rest
        val items = allItems.take(WIDGET_STORIES)
        if (items.isEmpty()) {
            Text(
                text = (error ?: if (feed == null) "Connecting to the news feed…"
                else "No stories yet. The first batch lands after the next update."),
                style = TextStyle(color = TEXT_DIM, fontSize = 13.sp),
            )
        } else {
            LazyColumn(modifier = GlanceModifier.fillMaxSize()) {
                items(items, itemId = { it.url.hashCode().toLong() + it.title.hashCode() }) { item ->
                    StoryCard(item, isNew = stories.isNew(item))
                }
                if (allItems.size > items.size) {
                    item(itemId = SEE_ALL_ITEM_ID) { SeeAllButton(allItems.size) }
                }
            }
        }
    }
}

@Composable
private fun Header(status: String, refreshing: Boolean) {
    Row(
        modifier = GlanceModifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = GlanceModifier.defaultWeight().clickable(actionStartActivity<MainActivity>())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "AI",
                    style = TextStyle(color = CYAN, fontSize = 19.sp, fontWeight = FontWeight.Bold),
                )
                Text(
                    text = " // ",
                    style = TextStyle(color = VIOLET, fontSize = 17.sp, fontFamily = FontFamily.Monospace),
                )
                Text(
                    text = "TODAY",
                    style = TextStyle(color = TEXT, fontSize = 19.sp, fontWeight = FontWeight.Bold),
                )
            }
            Spacer(GlanceModifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(
                    provider = ImageProvider(R.drawable.live_dot),
                    contentDescription = null,
                    modifier = GlanceModifier.size(10.dp),
                )
                Spacer(GlanceModifier.width(6.dp))
                Text(
                    text = status,
                    style = TextStyle(
                        color = if (refreshing) CYAN else TEXT_FAINT,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                    ),
                    maxLines = 1,
                )
            }
        }
        Box(
            modifier = GlanceModifier
                .size(36.dp)
                .background(ImageProvider(R.drawable.refresh_ring))
                .clickable(actionRunCallback<RefreshCallback>()),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                provider = ImageProvider(R.drawable.ic_refresh),
                contentDescription = "Refresh",
                colorFilter = ColorFilter.tint(CYAN),
                modifier = GlanceModifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun StoryCard(item: NewsItem, isNew: Boolean) {
    val context = LocalContext.current
    val accent = neon(Palette.forTag(item.tag))
    val open = if (item.url.isNotEmpty()) {
        // Goes through OpenStoryActivity so the NEW badge clears once you've read it
        GlanceModifier.clickable(actionStartActivity(OpenStoryActivity.intentFor(context, item)))
    } else {
        GlanceModifier
    }
    // Outer column only adds the gap between cards
    Column(modifier = GlanceModifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Row(
            modifier = GlanceModifier
                .fillMaxWidth()
                .cornerRadius(14.dp)
                .background(ImageProvider(R.drawable.card_bg))
                .then(open),
        ) {
            // Neon edge in the topic's color
            Box(
                modifier = GlanceModifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(accent),
            ) {}
            Column(
                modifier = GlanceModifier
                    .defaultWeight()
                    .padding(start = 11.dp, end = 11.dp, top = 9.dp, bottom = 10.dp),
            ) {
                Row(
                    modifier = GlanceModifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isNew) {
                        NewBadge()
                        Spacer(GlanceModifier.width(6.dp))
                    }
                    Text(
                        text = listOf(item.tag, item.source)
                            .filter { it.isNotEmpty() }
                            .joinToString("  ›  ")
                            .uppercase(),
                        style = TextStyle(
                            color = accent,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                        ),
                        maxLines = 1,
                        modifier = GlanceModifier.defaultWeight(),
                    )
                    if (item.impact > 0) ImpactMeter(item.impact, accent)
                }
                Spacer(GlanceModifier.height(4.dp))
                Text(
                    text = item.title,
                    style = TextStyle(color = TEXT, fontSize = 14.sp, fontWeight = FontWeight.Medium),
                    maxLines = 2,
                )
                if (item.blurb.isNotEmpty() && item.blurb != item.title) {
                    Spacer(GlanceModifier.height(4.dp))
                    Text(
                        text = "→ ${item.blurb}",
                        style = TextStyle(color = TEXT_DIM, fontSize = 12.sp),
                        maxLines = 3,
                    )
                }
            }
        }
    }
}

/** Far outside the range of story ids (two Int hash codes added together). */
private const val SEE_ALL_ITEM_ID = 1L shl 40

/** Last row of the widget: opens the full list of this batch's stories. */
@Composable
private fun SeeAllButton(total: Int) {
    Box(
        modifier = GlanceModifier
            .fillMaxWidth()
            .cornerRadius(14.dp)
            .background(ImageProvider(R.drawable.card_bg))
            .clickable(actionStartActivity<StoryListActivity>())
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "SEE ALL $total STORIES  →",
            style = TextStyle(
                color = CYAN,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            ),
            maxLines = 1,
        )
    }
}

/** Magenta pill shown for a story's first 2 hours on your phone, until you open it. */
@Composable
private fun NewBadge() {
    Box(
        modifier = GlanceModifier
            .background(ImageProvider(R.drawable.badge_new))
            .padding(horizontal = 5.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "NEW",
            style = TextStyle(
                color = SPACE,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            ),
            maxLines = 1,
        )
    }
}

/** Five little bars: how much this story changes everyday life. */
@Composable
private fun ImpactMeter(level: Int, accent: ColorProvider) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        for (i in 1..5) {
            Box(
                modifier = GlanceModifier
                    .size(width = 7.dp, height = 4.dp)
                    .cornerRadius(2.dp)
                    .background(if (i <= level) accent else METER_OFF),
            ) {}
            if (i < 5) Spacer(GlanceModifier.width(2.dp))
        }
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

    // Android's own 30-minute widget tick: a second path to fresh news in case
    // the phone has paused the app's background checks
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        RefreshWorker.schedule(context)
        RefreshWorker.runSoon(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        RefreshWorker.cancel(context)
    }
}
