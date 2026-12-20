package com.personal.pixelagent.ui.components

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.personal.pixelagent.ui.Pick
import com.personal.pixelagent.ui.PicksState
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun PicksPage(
    state: PicksState,
    onRefresh: () -> Unit,
    onSave: (Pick) -> Unit,
    onHide: (Pick) -> Unit,
    onAsk: (Pick) -> Unit,
    onOpened: (Pick) -> Unit
) {
    var saved by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = saved) { saved = false }
    val feedList = rememberLazyListState()
    val savedList = rememberLazyListState()
    val savedIds = remember(state.saved) { state.saved.mapTo(mutableSetOf()) { it.id } }
    val rows = if (saved) state.saved else state.items
    val colors = MaterialTheme.colorScheme
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth < (245 * scale).dp
        val scrollTools = maxHeight < 340.dp
        val tools = @Composable {
            FeedTools(
                saved, compact, state.loading, state.refreshing,
                onSaved = { saved = !saved }, onRefresh = onRefresh
            )
        }
        Column {
            if (!scrollTools) tools()
            LazyColumn(
                modifier = Modifier.fillMaxSize(), state = if (saved) savedList else feedList,
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                if (scrollTools) item(key = "tools") { tools() }
                if (rows.isEmpty()) item(key = "empty") {
                    Text(
                        emptyMessage(saved, state),
                        Modifier.padding(top = 24.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant
                    )
                } else if (!saved && state.status in setOf("offline", "error")) item(key = "status") {
                    Text(
                        if (state.status == "offline") "Offline · Showing earlier stories."
                        else "Couldn’t refresh. Showing earlier stories.",
                        Modifier.padding(top = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant
                    )
                }
                itemsIndexed(rows, key = { _, pick -> pick.id }) { index, pick ->
                    if (index > 0) HorizontalDivider()
                    Story(pick, compact, saved, pick.id in savedIds, onSave, onHide, onAsk, onOpened)
                }
            }
        }
    }
}

private fun emptyMessage(saved: Boolean, state: PicksState): String = when {
    saved -> "Tap the bookmark on a story to save it here."
    state.loading || state.refreshing -> "Looking for stories that match your interests…"
    state.status == "offline" -> "Joan is offline. You can still read your saved summaries."
    state.status == "error" -> "Couldn’t refresh your feed. Try again in a moment."
    state.status == "unavailable" -> "Joan’s news research is unavailable right now."
    state.status == "paused" -> "News recommendations are paused."
    state.status == "learning" -> "Tell Joan in Chat which topics you’d like to follow."
    state.status in setOf("researching", "delayed") -> "Joan is still checking for stories. Try again later."
    state.status == "hidden" -> "You’ve hidden these stories. New matches will appear here."
    else -> "No new stories match your interests right now."
}

@Composable
private fun FeedTools(
    saved: Boolean, compact: Boolean, loading: Boolean, refreshing: Boolean,
    onSaved: () -> Unit, onRefresh: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (saved) {
            TextButton(
                onClick = onSaved, contentPadding = PaddingValues(end = 12.dp),
                modifier = Modifier.semantics { onClick(label = "Back to feed", action = null) }
            ) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, Modifier.size(20.dp))
                Spacer(Modifier.width(5.dp))
                Text("Feed")
            }
        }
        Text(
            if (saved) "Saved" else "For You", Modifier.weight(1f).semantics { heading() },
            style = if (compact) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineLarge
        )
        if (!saved) {
            IconButton(onClick = onRefresh, enabled = !loading, modifier = Modifier.size(48.dp)) {
                if (loading || refreshing) {
                    CircularProgressIndicator(
                        Modifier.size(20.dp).semantics { contentDescription = "Refreshing stories" },
                        strokeWidth = 2.dp
                    )
                } else Icon(Icons.Outlined.Refresh, "Refresh stories", tint = colors.onSurfaceVariant)
            }
            if (compact) {
                FilledTonalIconButton(onClick = onSaved, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Outlined.BookmarkBorder, "Saved articles")
                }
            } else {
                FilledTonalButton(
                    onClick = onSaved,
                    contentPadding = PaddingValues(horizontal = 14.dp)
                ) {
                    Icon(Icons.Outlined.BookmarkBorder, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Saved")
                }
            }
        }
    }
}

@Composable
private fun Story(
    pick: Pick, compact: Boolean, inLibrary: Boolean, bookmarked: Boolean,
    onSave: (Pick) -> Unit, onHide: (Pick) -> Unit, onAsk: (Pick) -> Unit, onOpened: (Pick) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val context = LocalContext.current
    val date = remember(pick.published) {
        runCatching {
            LocalDate.parse(pick.published).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
        }.getOrDefault(pick.published)
    }
    var openFailed by remember(pick.url) { mutableStateOf(false) }
    fun read() {
        openFailed = try {
            val target = Uri.parse(pick.url)
            require(target.scheme == "https" && !target.host.isNullOrBlank())
            context.startActivity(Intent(Intent.ACTION_VIEW, target).addCategory(Intent.CATEGORY_BROWSABLE))
            false
        } catch (_: RuntimeException) {
            true
        }
        if (!openFailed) onOpened(pick)
    }
    val readLabel = "Read ${pick.title} at ${pick.source}"
    Column(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 12.dp)) {
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = colors.primary, fontWeight = FontWeight.SemiBold)) { append(pick.source) }
                append(if (compact) "\n" else "  ·  ")
                append(date.replace(' ', '\u00A0'))
            },
            style = type.bodySmall, color = colors.onSurfaceVariant
        )
        Text(
            pick.title, Modifier.fillMaxWidth().semantics { heading() }
                .clickable(role = Role.Button, onClickLabel = readLabel, onClick = ::read)
                .heightIn(min = 48.dp).padding(top = 6.dp, bottom = 8.dp),
            style = type.headlineSmall.copy(
                fontSize = if (compact) 21.sp else 23.sp, lineHeight = if (compact) 27.sp else 29.sp
            )
        )
        Text(pick.summary, style = type.bodyLarge)
        // Saved stories can outlive the context and relative dates in the original reason.
        val why = listOf(pick.topic, if (inLibrary) "" else pick.reason)
            .filter(String::isNotBlank).distinct().joinToString("  ·  ")
        if (why.isNotBlank()) {
            Text(
                why, Modifier.padding(top = 10.dp),
                style = type.bodySmall, color = colors.onSurfaceVariant
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            if (compact) {
                IconButton(onClick = ::read, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.OpenInNew, readLabel, tint = colors.primary)
                }
            } else {
                TextButton(
                    onClick = ::read,
                    modifier = Modifier.semantics { onClick(label = readLabel, action = null) },
                    contentPadding = PaddingValues(end = 14.dp)
                ) {
                    Text("Read")
                    Spacer(Modifier.width(5.dp))
                    Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, Modifier.size(17.dp))
                }
            }
            Box(Modifier.weight(1f)) {
                TextButton(
                    onClick = { onAsk(pick) },
                    modifier = Modifier.semantics {
                        onClick(label = "Draft a question about ${pick.title}", action = null)
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("Ask Joan") }
            }
            IconButton(onClick = { onSave(pick) }, modifier = Modifier.size(48.dp)) {
                if (bookmarked) {
                    Icon(Icons.Filled.Bookmark, "Remove ${pick.title} from Saved", tint = colors.primary)
                } else {
                    Icon(Icons.Outlined.BookmarkBorder, "Save ${pick.title}", tint = colors.onSurfaceVariant)
                }
            }
            if (!bookmarked) IconButton(onClick = { onHide(pick) }, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Outlined.VisibilityOff, "Hide ${pick.title}", tint = colors.onSurfaceVariant)
            }
        }
        if (openFailed) {
            Text(
                "Couldn’t open this link. Check that a browser is available.",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = type.bodySmall, color = colors.error
            )
        }
    }
}
