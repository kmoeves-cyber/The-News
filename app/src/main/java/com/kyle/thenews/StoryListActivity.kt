package com.kyle.thenews

import android.content.SharedPreferences
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Full-screen list of every story in the latest batch. Opens from the widget's "See all" row. */
class StoryListActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { NewsTheme { StoryListScreen(onClose = { finish() }) } }
    }
}

@Composable
private fun StoryListScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    var feed by remember { mutableStateOf(NewsStore.feed(context)) }
    var storyState by remember { mutableStateOf(StoryState.snapshot(context)) }

    // Picks up a new batch if one lands while the list is open
    DisposableEffect(Unit) {
        val prefs = NewsStore.prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            feed = NewsStore.feed(context)
            storyState = StoryState.snapshot(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val stories = feed?.items.orEmpty()
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "All stories",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        val updated = feed?.updatedMillis?.let { timeAgo(it) }.orEmpty()
                        Text(
                            listOf("${stories.size} stories", updated.takeIf { it.isNotEmpty() }?.let { "updated $it" })
                                .filterNotNull()
                                .joinToString(" · "),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = onClose) { Text("Close") }
                }
            }
            if (stories.isEmpty()) {
                item {
                    Text(
                        "No stories yet. Open the app and tap Refresh.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            itemsIndexed(stories, key = { _, story -> story.url + story.title }) { index, story ->
                Column {
                    when (index) {
                        0 -> SectionLabel("ON YOUR WIDGET")
                        WIDGET_STORIES -> SectionLabel("MORE STORIES")
                    }
                    StoryCard(story, isNew = storyState.isNew(story)) {
                        OpenStoryActivity.markOpenedAndRedraw(context, StoryState.id(story))
                        storyState = StoryState.snapshot(context)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        color = Color(Palette.CYAN),
        modifier = Modifier.padding(bottom = 8.dp, top = 4.dp),
    )
}
