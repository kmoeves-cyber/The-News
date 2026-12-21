package com.kyle.thenews

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kyle.thenews.widget.NewsWidgetReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        RefreshWorker.schedule(this)
        RefreshWorker.runNow(this)
        setContent { NewsTheme { HomeScreen() } }
    }
}

/** Same deep-space neon look as the widget. */
@Composable
internal fun NewsTheme(content: @Composable () -> Unit) {
    val colors = darkColorScheme(
        primary = Color(Palette.CYAN),
        onPrimary = Color(Palette.SPACE),
        primaryContainer = Color(0xFF12304A),
        onPrimaryContainer = Color(Palette.TEXT),
        secondary = Color(Palette.MAGENTA),
        tertiary = Color(Palette.VIOLET),
        background = Color(Palette.SPACE),
        onBackground = Color(Palette.TEXT),
        surface = Color(Palette.PANEL),
        onSurface = Color(Palette.TEXT),
        surfaceVariant = Color(Palette.PANEL_RAISED),
        onSurfaceVariant = Color(Palette.TEXT_DIM),
        outline = Color(0x33FFFFFF),
    )
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
private fun HomeScreen() {
    val context = LocalContext.current
    var feed by remember { mutableStateOf(NewsStore.feed(context)) }
    var error by remember { mutableStateOf(NewsStore.error(context)) }
    var refreshing by remember { mutableStateOf(false) }
    // Opens by itself when the GitHub token needs attention
    var showSettings by remember { mutableStateOf(RunTrigger.problem(context) != null) }
    var storyState by remember { mutableStateOf(StoryState.snapshot(context)) }

    // App updates
    val scope = rememberCoroutineScope()
    var update by remember { mutableStateOf<AppUpdate?>(null) }
    var updateStatus by remember { mutableStateOf<String?>(null) }
    var updateError by remember {
        mutableStateOf(NewsStore.prefs(context).getString(Updater.KEY_UPDATE_ERROR, null))
    }
    var checkMessage by remember { mutableStateOf<String?>(null) }

    fun checkForUpdate(manual: Boolean) {
        scope.launch {
            if (manual) checkMessage = "Checking…"
            val result = withContext(Dispatchers.IO) { runCatching { Updater.check() } }
            result.onSuccess { found ->
                update = found
                checkMessage = if (manual && found == null) "You're on the newest version." else null
            }.onFailure {
                checkMessage = if (manual) "Couldn't check right now: ${it.message}" else null
            }
        }
    }

    fun startUpdate(newVersion: AppUpdate) {
        if (!Updater.canInstall(context)) {
            updateStatus = "Turn on \"Allow from this source\" for The News, then come back and tap Update again."
            Updater.openInstallPermissionSettings(context)
            return
        }
        scope.launch {
            updateError = null
            updateStatus = "Downloading…"
            try {
                val apk = withContext(Dispatchers.IO) {
                    Updater.download(context, newVersion) { percent -> updateStatus = "Downloading… $percent%" }
                }
                updateStatus = "Opening Android's installer…"
                withContext(Dispatchers.IO) { Updater.install(context, apk) }
            } catch (e: Exception) {
                updateStatus = null
                updateError = "Update failed: ${e.message}"
            }
        }
    }

    LaunchedEffect(Unit) { checkForUpdate(manual = false) }

    // Redraw whenever the background refresh saves new news (or an error)
    DisposableEffect(Unit) {
        val prefs = NewsStore.prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            feed = NewsStore.feed(context)
            error = NewsStore.error(context)
            storyState = StoryState.snapshot(context)
            refreshing = false
            prefs.getString(Updater.KEY_UPDATE_ERROR, null)?.let {
                updateError = it
                updateStatus = null
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column {
                    Text("The News", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "AI news, and what it means for you",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            val pendingUpdate = update
            if (pendingUpdate != null || updateStatus != null || updateError != null) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (pendingUpdate != null) {
                                Text(
                                    "New version ready (build ${pendingUpdate.buildNumber})",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                Text(
                                    "You have build ${Updater.currentBuild}.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                            updateStatus?.let {
                                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                            updateError?.let {
                                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                            }
                            if (pendingUpdate != null) {
                                Button(
                                    onClick = { startUpdate(pendingUpdate) },
                                    enabled = updateStatus?.startsWith("Downloading") != true,
                                ) { Text("Update") }
                            }
                        }
                    }
                }
            }

            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val updated = feed?.updatedMillis?.let { timeAgo(it) }.orEmpty()
                    val next = nextBatchLabel(context, feed)
                        ?.lowercase()
                        ?.replaceFirstChar { it.uppercase() }
                        ?.replace("tmrw", "tomorrow")
                        ?.replace(" am", " AM")
                        ?.replace(" pm", " PM")
                    Text(
                        text = when {
                            refreshing -> "Refreshing…"
                            updated.isNotEmpty() && next != null -> "Updated $updated\n$next"
                            updated.isNotEmpty() -> "Updated $updated"
                            else -> "Not loaded yet"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Button(onClick = {
                        refreshing = true
                        RefreshWorker.runNow(context)
                    }) { Text("Refresh") }
                }
            }

            error?.let { message ->
                item {
                    Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }

            if (canPinWidget(context)) {
                item {
                    OutlinedButton(onClick = { pinWidget(context) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Add the widget to my home screen")
                    }
                }
            }

            val stories = feed?.items.orEmpty()
            if (stories.isEmpty() && feed != null) {
                item {
                    Text(
                        "No stories yet. The first batch arrives after the next update on GitHub.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            items(stories, key = { it.url + it.title }) { story ->
                StoryCard(story, isNew = storyState.isNew(story)) {
                    OpenStoryActivity.markOpenedAndRedraw(context, StoryState.id(story))
                    storyState = StoryState.snapshot(context)
                }
            }

            item {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Version ${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { checkForUpdate(manual = true) }) { Text("Check for updates") }
                    }
                    checkMessage?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { showSettings = !showSettings }) {
                        Text(if (showSettings) "Hide GitHub access" else "GitHub access")
                    }
                    if (showSettings) TokenSettings()
                }
            }
        }
    }
}

@Composable
internal fun StoryCard(story: NewsItem, isNew: Boolean, onOpened: () -> Unit) {
    val context = LocalContext.current
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = story.url.isNotEmpty()) {
                onOpened()
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(story.url)))
            },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        border = BorderStroke(1.dp, Color(Palette.forTag(story.tag)).copy(alpha = 0.35f)),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            if (isNew) {
                Text(
                    "NEW",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = Color(Palette.SPACE),
                    modifier = Modifier
                        .background(Color(Palette.MAGENTA), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                )
                Spacer(Modifier.height(6.dp))
            }
            Text(
                text = listOf(story.tag, story.source, timeAgo(story.publishedMillis))
                    .filter { it.isNotEmpty() }
                    .joinToString("  ›  ")
                    .uppercase(),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = Color(Palette.forTag(story.tag)),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(story.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (story.blurb.isNotEmpty() && story.blurb != story.title) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "→ ${story.blurb}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun TokenSettings() {
    val context = LocalContext.current
    var token by remember { mutableStateOf(NewsStore.token(context)) }
    var saved by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var lastAsked by remember { mutableStateOf(RunTrigger.lastTrigger(context)) }
    var problem by remember { mutableStateOf(RunTrigger.problem(context)) }

    DisposableEffect(Unit) {
        val prefs = NewsStore.prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            lastAsked = RunTrigger.lastTrigger(context)
            problem = RunTrigger.problem(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "GitHub's own schedule often runs late. With a token here, the app asks GitHub " +
                "for a fresh batch whenever the news is over 2 hours old. Make a fine-grained " +
                "token with access to only The-News and Actions: Read and write. " +
                "It stays on this phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        problem?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        if (problem == null && lastAsked > 0L && NewsStore.token(context).isNotBlank()) {
            Text(
                "Last asked GitHub for fresh news ${timeAgo(lastAsked)}.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        OutlinedTextField(
            value = token,
            onValueChange = { token = it; saved = false; testResult = null },
            label = { Text("GitHub token") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = {
                NewsStore.saveToken(context, token)
                saved = true
                testResult = "Checking the token…"
                RefreshWorker.runNow(context)
                scope.launch {
                    val problemFound = withContext(Dispatchers.IO) { RunTrigger.testToken(token) }
                    testResult = problemFound ?: (
                        if (token.isBlank()) "Token removed. The app won't ask GitHub for runs."
                        else "Token works. The app will ask GitHub for fresh news whenever it's over 2 hours old."
                    )
                }
            }) { Text("Save") }
            if (saved && testResult == null) {
                Text("  Saved", style = MaterialTheme.typography.labelLarge)
            }
        }
        testResult?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

private fun canPinWidget(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        AppWidgetManager.getInstance(context).isRequestPinAppWidgetSupported

private fun pinWidget(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        AppWidgetManager.getInstance(context).requestPinAppWidget(
            ComponentName(context, NewsWidgetReceiver::class.java),
            null,
            null,
        )
    }
}
