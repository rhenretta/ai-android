package com.personal.pixelagent.ui.components

import android.app.Notification
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.personal.pixelagent.ui.SensitiveContent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.pixelagent.data.local.ConversationTurnEntity
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.local.UndoActionType
import com.personal.pixelagent.ui.MainUiState
import com.personal.pixelagent.ui.MainViewModel
import com.personal.pixelagent.ui.NotificationDay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date
import java.util.UUID

@Composable
fun clockLabel(timestamp: Long): String {
    val context = LocalContext.current
    return if (DateUtils.isToday(timestamp)) DateFormat.getTimeFormat(context).format(Date(timestamp))
    else DateUtils.formatDateTime(context, timestamp, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
}

@Composable
fun SectionLabel(label: String) {
    Text(
        label.uppercase(), Modifier.padding(bottom = 6.dp).semantics { heading() },
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun BackLink(onBack: () -> Unit) {
    TextButton(onClick = onBack, contentPadding = PaddingValues(end = 10.dp)) {
        Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text("Back")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NotificationInbox(
    state: MainUiState, day: NotificationDay, list: LazyListState, spam: Boolean, heldOnly: Boolean,
    onHistory: () -> Unit,
    onDismiss: suspend (NotificationRecordEntity) -> Boolean,
    onOpen: (Long) -> Unit, onSpam: () -> Unit, onBack: () -> Unit,
    onClear: (Map<Long, Long>) -> Unit, onPurge: () -> Unit,
    onRules: () -> Unit, onAllow: () -> Unit, onPair: (String) -> Unit
) {
    var purge by remember { mutableStateOf(false) }
    var clear by remember(day, heldOnly, spam) { mutableStateOf<Map<Long, Long>?>(null) }
    val alerts = remember(state.alerts, day, heldOnly) {
        if (heldOnly) emptyList() else day.today(state.alerts)
    }
    val held = remember(state.digestItems, day, heldOnly) {
        if (heldOnly) state.digestItems else day.today(state.digestItems)
    }
    LazyColumn(
        Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(top = 14.dp, bottom = 20.dp)
    ) {
        if (spam || heldOnly) item { BackLink(onBack) }
        item {
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    when {
                        spam -> "Spam"
                        heldOnly -> "All held"
                        else -> "Today"
                    },
                    Modifier.align(Alignment.CenterVertically).padding(end = 12.dp).semantics { heading() },
                    style = MaterialTheme.typography.headlineLarge
                )
                Row(Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically) {
                    if (!spam) {
                        TextButton(onClick = onHistory) { Text("History") }
                        if (!heldOnly) {
                            VerticalDivider(Modifier.padding(horizontal = 4.dp).height(18.dp))
                            TextButton(onClick = onRules) { Text("Rules") }
                        }
                    } else if (state.spamRecords.isNotEmpty()) {
                        TextButton(onClick = { purge = true }) { Text("Delete all", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
        if (spam) {
            if (state.spamRecords.isEmpty()) item { QuietNote("Nothing in spam.") }
            entries(state.spamRecords, onOpen)
        } else {
            if (!heldOnly && state.showSetupCard) item {
                OnboardingCard(state, onAllow, onPair)
                HorizontalDivider()
            }
            if (alerts.isEmpty() && held.isEmpty()) {
                item {
                    QuietNote(
                        when {
                            heldOnly -> "No held notifications."
                            state.showSetupCard -> "Today’s alerts and held notifications will appear here."
                            else -> "No alerts or held notifications today."
                        }
                    )
                }
            }
            if (alerts.isNotEmpty()) {
                item { Spacer(Modifier.height(19.dp)); SectionLabel("Alerted") }
                entries(alerts, onOpen, onDismiss)
            }
            if (held.isNotEmpty()) {
                item {
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f).padding(top = 6.dp)) {
                            SectionLabel("Held quietly · ${held.size}")
                        }
                        TextButton(onClick = { clear = held.associate { it.id to it.postedAt } }) {
                            Text("Clear")
                        }
                    }
                }
                entries(held, onOpen, onDismiss)
            }
            if (!heldOnly) item {
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().clickable(onClick = onSpam).heightIn(min = 56.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val count = remember(state.spamRecords, day) { day.today(state.spamRecords).size }
                    Text(
                        if (count == 0) "Review spam" else "Review spam · $count${if (count == 200) "+" else ""} today",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    val versions = clear
    if (purge || versions != null) {
        SensitiveContent()
        AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            onDismissRequest = { purge = false; clear = null },
            title = { Text(when {
                purge -> "Delete all spam?"
                heldOnly -> "Clear held notifications from all days?"
                else -> "Clear today’s held notifications?"
            }) },
            text = { Text(if (purge) "All spam records will be deleted from this phone. This can’t be undone."
                else "New messages that arrive while you review will stay in the list.") },
            confirmButton = {
                TextButton(onClick = {
                    if (purge) onPurge() else if (versions != null) onClear(versions)
                    purge = false
                    clear = null
                }) { Text(if (purge) "Delete" else "Clear") }
            },
            dismissButton = { TextButton(onClick = { purge = false; clear = null }) { Text("Cancel") } }
        )
    }
}

private const val HISTORY_PAGE_SIZE = 50

// Keep the search and scroll position while inspecting an item, only in memory.
internal class HistoryState {
    var query by mutableStateOf("")
    var limit by mutableIntStateOf(HISTORY_PAGE_SIZE)
    val list = LazyListState()
}

@Composable
internal fun NotificationHistory(
    day: NotificationDay, history: HistoryState, model: MainViewModel,
    onOpen: (Long) -> Unit, onBack: () -> Unit
) {
    val query = history.query.trim()
    val limit = history.limit
    val results = remember(day.start, query, limit) { model.history(day.start, query, limit + 1) }
    val rows = key(day, query) { results.collectAsStateWithLifecycle(initialValue = null).value }
    val dateFormat = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG) }
    val scope = rememberCoroutineScope()
    fun search(text: String) {
        history.query = text
        history.limit = HISTORY_PAGE_SIZE
        scope.launch { history.list.scrollToItem(0) }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BackLink(onBack)
            Text("History", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineLarge)
        }
        OutlinedTextField(
            value = history.query, onValueChange = ::search, singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            label = { Text("Search earlier notifications") },
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            trailingIcon = {
                if (history.query.isNotEmpty()) IconButton(onClick = { search("") }) {
                    Icon(Icons.Outlined.Close, "Clear search")
                }
            }
        )
        when {
            rows == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            rows.isEmpty() -> QuietNote(
                if (query.isEmpty()) "No earlier notifications." else "No matching notifications."
            )
            else -> LazyColumn(
                Modifier.fillMaxSize(), state = history.list, contentPadding = PaddingValues(bottom = 20.dp)
            ) {
                itemsIndexed(rows.take(limit), key = { _, item -> item.id }) { index, record ->
                    val date = day.dateOf(record.postedAt)
                    if (index == 0 || date != day.dateOf(rows[index - 1].postedAt)) {
                        Spacer(Modifier.height(14.dp))
                        SectionLabel(if (date == day.date.minusDays(1)) "Yesterday" else dateFormat.format(date))
                    } else HorizontalDivider()
                    NotificationRow(record, history = true) { onOpen(record.id) }
                }
                if (rows.size > limit) item {
                    TextButton(onClick = { history.limit += HISTORY_PAGE_SIZE }, modifier = Modifier.fillMaxWidth()) {
                        Text("Show older notifications")
                    }
                }
            }
        }
    }
}

private fun LazyListScope.entries(
    records: List<NotificationRecordEntity>, onOpen: (Long) -> Unit,
    onDismiss: (suspend (NotificationRecordEntity) -> Boolean)? = null
) {
    itemsIndexed(records, key = { _, item -> item.id }) { index, record ->
        Column(Modifier.animateItem(fadeOutSpec = null)) {
            if (index > 0) HorizontalDivider()
            if (onDismiss == null) NotificationRow(record) { onOpen(record.id) }
            else SwipeNotificationRow(record, onOpen, onDismiss)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SwipeNotificationRow(
    record: NotificationRecordEntity, onOpen: (Long) -> Unit,
    onDismiss: suspend (NotificationRecordEntity) -> Boolean
) = key(record) {
    // An in-flight swipe belongs only to this version. Never restore a
    // dismissed gesture from saved state after rotation or an update.
    val density = LocalDensity.current
    val swipe = remember(density) {
        SwipeToDismissBoxState(
            initialValue = SwipeToDismissBoxValue.Settled, density = density,
            positionalThreshold = { width -> width * 0.35f }
        )
    }
    val scope = rememberCoroutineScope()
    LaunchedEffect(swipe, swipe.currentValue) {
        if (swipe.currentValue != SwipeToDismissBoxValue.Settled && !onDismiss(record)) swipe.reset()
    }
    SwipeToDismissBox(
        state = swipe,
        backgroundContent = {
            val direction = swipe.dismissDirection
            if (direction != SwipeToDismissBoxValue.Settled) {
                val towardEnd = direction == SwipeToDismissBoxValue.StartToEnd
                val colors = MaterialTheme.colorScheme
                Row(
                    Modifier.fillMaxSize().background(colors.primaryContainer, RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, if (towardEnd) Alignment.Start else Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (towardEnd) Icon(Icons.Outlined.Done, null, tint = colors.onPrimaryContainer)
                    Text("Dismiss", color = colors.onPrimaryContainer, style = MaterialTheme.typography.labelLarge)
                    if (!towardEnd) Icon(Icons.Outlined.Done, null, tint = colors.onPrimaryContainer)
                }
            }
        }
    ) {
        NotificationRow(
            record,
            modifier = Modifier.background(MaterialTheme.colorScheme.surface).semantics {
                dismiss {
                    scope.launch { swipe.dismiss(SwipeToDismissBoxValue.EndToStart) }
                    true
                }
            }
        ) { onOpen(record.id) }
    }
}

@Composable
private fun QuietNote(message: String) {
    Text(message, Modifier.padding(vertical = 22.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private val NotificationRecordEntity.displayName: String
    get() = sender.ifBlank { title }.ifBlank { appName }

private val NotificationRecordEntity.alerted: Boolean
    get() = tier == TriageTier.URGENT || tier == TriageTier.PASSTHROUGH_ERROR

@Composable
private fun NotificationRow(
    record: NotificationRecordEntity, modifier: Modifier = Modifier, history: Boolean = false, onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val isMessage = record.category == Notification.CATEGORY_MESSAGE || record.shortcutId != null
    SensitiveContent(isMessage || record.category == Notification.CATEGORY_EMAIL || record.threadMessagesJson != "[]")
    val (fill, ink) = when {
        record.alerted -> colors.primary to colors.onPrimary
        isMessage -> colors.primaryContainer to colors.primary
        else -> colors.tertiaryContainer to colors.onTertiaryContainer
    }
    Row(
        modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 64.dp).padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(Modifier.size(38.dp).background(fill, CircleShape), contentAlignment = Alignment.Center) {
            val icon = when (record.category) {
                Notification.CATEGORY_EMAIL -> Icons.Outlined.Email
                Notification.CATEGORY_TRANSPORT -> Icons.Outlined.MusicNote
                Notification.CATEGORY_EVENT -> Icons.Outlined.CalendarToday
                Notification.CATEGORY_SOCIAL -> Icons.Outlined.People
                else -> null
            }
            if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = ink)
            else Text(
                record.displayName.trim().take(1).uppercase(),
                fontFamily = FontFamily.Serif, color = ink, fontSize = 19.sp
            )
        }
        Column(Modifier.weight(1f)) {
            if (history) Text(
                "${record.appName} · ${if (record.alerted) "Alerted" else "Held"}",
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(record.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                record.body.ifBlank { record.summaryLine ?: record.title },
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            if (history) DateFormat.getTimeFormat(LocalContext.current).format(Date(record.postedAt))
            else clockLabel(record.postedAt),
            Modifier.align(Alignment.Top).padding(top = 2.dp),
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant
        )
    }
}

@Composable
fun Receipt(turn: ConversationTurnEntity, undo: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(16.dp))
            .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(turn.receiptTitle ?: "Updated", style = MaterialTheme.typography.titleSmall)
            Text(
                turn.receiptSubtitle ?: turn.text, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (turn.undoActionType != UndoActionType.NONE && turn.undoActionType != UndoActionType.RESTORE_VOICE) {
            TextButton(onClick = undo, enabled = !turn.undone) { Text(if (turn.undone) "Undone" else "Undo") }
        }
    }
}

internal fun notificationRule(record: NotificationRecordEntity, action: String): String =
    "$action notifications from '${record.displayName}' in '${record.appName}'."

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NotificationDetails(id: Long, state: MainUiState, model: MainViewModel, back: () -> Unit) {
    SensitiveContent()
    val details = remember(id, model) { model.notification(id) }
    val rows: List<NotificationRecordEntity>? = key(id) { details.collectAsStateWithLifecycle(initialValue = null).value }
    val record = rows?.singleOrNull()
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var receipt by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var pending by remember(id) { mutableStateOf(false) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    var reply by remember(id) { mutableStateOf<NotificationRecordEntity?>(null) }
    var rule by remember(id) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        BackLink(back)
        if (record == null) {
            if (rows == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else QuietNote("This notification is unavailable.")
            return@Column
        }
        fun change(tier: TriageTier? = null, statement: String? = null) {
            if (pending) return
            pending = true
            error = null
            val sessionId = UUID.randomUUID().toString()
            scope.launch {
                try {
                    model.changeNotification(record, tier, statement, sessionId)
                    receipt = sessionId
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.message ?: "Couldn’t update this item."
                } finally {
                    pending = false
                }
            }
        }
        val (kind, why) = when {
            record.alerted -> "Alerted" to "Why it alerted"
            record.tier == TriageTier.SPAM -> "Spam" to "Why it was blocked"
            else -> "Held" to "Why it was held"
        }
        Spacer(Modifier.height(14.dp))
        SectionLabel("$kind · ${record.appName} · ${clockLabel(record.postedAt)}")
        Text(record.displayName, style = MaterialTheme.typography.headlineLarge)
        if (record.title.isNotBlank() && record.title != record.displayName && record.title != record.appName) {
            Text(record.title, Modifier.padding(top = 10.dp), style = MaterialTheme.typography.titleMedium)
        }
        Text(record.body, Modifier.padding(vertical = 14.dp), style = MaterialTheme.typography.bodyLarge)
        Column(
            Modifier.fillMaxWidth().background(colors.surfaceContainerLow, RoundedCornerShape(14.dp)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(why, style = MaterialTheme.typography.titleSmall)
            Text(record.reasoningRationale, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        Spacer(Modifier.height(12.dp))
        if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error != null) Text(error.orEmpty(), color = colors.error)
        state.timeline.lastOrNull { it.sessionId == receipt }?.let { turn ->
            Receipt(turn) { model.undoActionReceipt(turn) }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = { model.openNotificationItem(record) }) { Text("Open ${record.appName}") }
            if (!record.clearedFromDigest && model.canReply(record)) TextButton(onClick = { reply = record }) { Text("Reply") }
        }
        HorizontalDivider()
        if (!record.clearedFromDigest || record.tier == TriageTier.SPAM) {
            Spacer(Modifier.height(16.dp))
            SectionLabel("Move this item")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!record.alerted) OutlinedButton(onClick = { change(TriageTier.URGENT) }, enabled = !pending) { Text("Alert") }
                if (record.tier != TriageTier.SUMMARY) {
                    OutlinedButton(onClick = { change(TriageTier.SUMMARY) }, enabled = !pending) { Text("Move to held") }
                }
                if (record.tier != TriageTier.SPAM) {
                    OutlinedButton(onClick = { change(TriageTier.SPAM) }, enabled = !pending) { Text("Mark spam") }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        SectionLabel("Future notifications")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Alert", "Hold", "Block").forEach { action ->
                TextButton(enabled = !pending, onClick = { rule = notificationRule(record, action) }) { Text(action) }
            }
        }
        Spacer(Modifier.height(12.dp))
        if (rule != null) {
            AlertDialog(
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                onDismissRequest = { rule = null }, title = { Text("Save a rule") },
                text = {
                    Column {
                        OutlinedTextField(rule.orEmpty(), { rule = it }, label = { Text("Rule") })
                        if (state.settings.privateModeActive) Text("This rule clears when you exit Private Mode.")
                    }
                },
                confirmButton = {
                    Button(onClick = { change(statement = rule); rule = null }, enabled = !rule.isNullOrBlank()) { Text("Save") }
                },
                dismissButton = { TextButton(onClick = { rule = null }) { Text("Cancel") } }
            )
        }
        reply?.let { original ->
            QuickReply(original, model, dismiss = { reply = null })
        }
    }
}

@Composable
private fun QuickReply(record: NotificationRecordEntity, model: MainViewModel, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    var text by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) dismiss() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = dismiss, title = { Text("Reply to ${record.displayName}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(record.appName, style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(text, { text = it }, enabled = !submitting, label = { Text("Reply") })
                if (error != null) Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (!submitting && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        submitting = true
                        scope.launch {
                            try {
                                model.sendConfirmedReply(record, text)
                                dismiss()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                error = "Couldn’t confirm the reply. Check ${record.appName} before sending again."
                            }
                        }
                    }
                }, enabled = text.isNotBlank() && !submitting
            ) { Text(if (submitting && error == null) "Sending…" else "Send") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(if (error == null) "Cancel" else "Close") } }
    )
}
