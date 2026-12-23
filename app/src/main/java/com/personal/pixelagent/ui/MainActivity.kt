package com.personal.pixelagent.ui

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.BuildConfig
import com.personal.pixelagent.network.PAIR_CONFIRM
import com.personal.pixelagent.data.local.*
import com.personal.pixelagent.ui.components.*
import com.personal.pixelagent.ui.theme.JoanTheme
import com.personal.pixelagent.voice.JoanWakeService
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest

class MainActivity : ComponentActivity() {
    private val model: MainViewModel by viewModels()
    private val client get() = (application as PixelAgentApp).container.joan
    private var focusKeyboard by mutableIntStateOf(0)
    private var openDigest by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleExtras(intent)
        val foreground = ForegroundRefresh(this) {
            model.picks.invalidateOnUnlock()
            (application as PixelAgentApp).container.updates.resumePendingCheck()
        }
        setJoanContent {
            JoanTheme {
                val state by model.uiState.collectAsStateWithLifecycle()
                val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                    model.refreshPermissions()
                }
                val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                    model.refreshPermissions()
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                        JoanWakeService.setEnabled(this, true)
                    }
                }
                LaunchedEffect(state.settings.isPaired) {
                    if (state.settings.isPaired) foreground.poll(10_000) {
                        model.picks.requestSync()
                        model.refreshChat()
                    }
                }
                SensitiveContent(state.settings.privateModeActive || state.isPairing || state.connection.startsWith(PAIR_CONFIRM))
                JoanScreen(
                    state, model, foreground, focusKeyboard, openDigest,
                    request = { permissions.launch(arrayOf(it)) },
                    setWake = { enabled ->
                        if (enabled && (!state.permissions.micGranted || !state.permissions.notificationsGranted)) {
                            microphone.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
                        } else JoanWakeService.setEnabled(this, enabled)
                    },
                    launchVoice = {
                        client.textSessions.prepareHandoff()
                        startActivity(Intent(this, VoiceOverlayActivity::class.java))
                    }
                )
                ConfirmPhoneAction()
            }
        }
    }

    override fun onPause() {
        client.textSessions.chatForeground(false)
        super.onPause()
    }

    override fun onStop() {
        if (!isChangingConfigurations) model.clearTemporary()
        super.onStop()
    }

    // An authorized ADB installer may deliver a short-lived invitation to this
    // debug build's private directory. The ordinary pin and phone challenge
    // still apply. No exported intents, clipboard or shared storage carry it.
    override fun onResume() {
        super.onResume()
        client.textSessions.chatForeground(true)
        model.refreshPermissions()
        (application as PixelAgentApp).container.updates.resumePendingCheck()
        if (BuildConfig.DEBUG && !getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            val file = noBackupFilesDir.resolve("joan-invitation.json")
            if (file.isFile) {
                val invite = runCatching { if (file.length() in 1L..2048L) file.readText() else "" }.getOrNull()
                if (file.delete() && !invite.isNullOrBlank()) model.pair(invite)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleExtras(intent)
    }

    private fun handleExtras(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_FOCUS_KEYBOARD, false)) {
            intent.removeExtra(EXTRA_FOCUS_KEYBOARD)
            focusKeyboard++
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_DIGEST, false)) {
            intent.removeExtra(EXTRA_OPEN_DIGEST)
            openDigest++
        }
    }

    companion object {
        const val EXTRA_FOCUS_KEYBOARD = "extra_focus_keyboard"
        const val EXTRA_OPEN_DIGEST = "extra_open_digest"
    }
}

private enum class Sheet { SETTINGS, RULES }

@Composable
private fun JoanScreen(
    state: MainUiState, model: MainViewModel, foreground: ForegroundRefresh, focusKeyboard: Int, openDigest: Int,
    request: (String) -> Unit, setWake: (Boolean) -> Unit, launchVoice: () -> Unit
) {
    val texting = (LocalContext.current.applicationContext as PixelAgentApp).container.joan.textSessions
    var page by rememberSaveable { mutableStateOf(Page.TODAY) }
    var sheet by rememberSaveable { mutableStateOf<Sheet?>(null) }
    var selected by rememberSaveable { mutableStateOf<Long?>(null) }
    val draft by model.draft.collectAsStateWithLifecycle()
    val focus = remember { FocusRequester() }
    val ime = LocalSoftwareKeyboardController.current
    val manager = LocalFocusManager.current
    val day = rememberNotificationDay()
    val todayList = rememberLazyListState()
    val spamList = rememberLazyListState()
    val heldList = rememberLazyListState()
    val history = remember(page) { HistoryState() }
    val canBrowse = state.settings.isPaired && !state.settings.privateModeActive
    var beforePicks by rememberSaveable { mutableStateOf(Page.TODAY) }
    val picksState = rememberSaveableStateHolder()
    val undo = remember { SnackbarHostState() }
    LaunchedEffect(model) {
        model.dismissed.collectLatest { record ->
            if (undo.showSnackbar(
                    message = "Notification dismissed", actionLabel = "Undo",
                    duration = SnackbarDuration.Short
                ) == SnackbarResult.ActionPerformed
            ) model.undoDismissal(record)
        }
    }
    fun navigate(next: Page, typing: Boolean = false) {
        if (next == Page.FOR_YOU && page != Page.FOR_YOU) beforePicks = page
        if (page == Page.CHAT && next != Page.CHAT) {
            texting.endChat()
            model.clearTemporary()
        }
        if (!typing) manager.clearFocus()
        selected = null
        sheet = null
        page = next
    }

    LaunchedEffect(focusKeyboard) {
        if (focusKeyboard > 0) {
            navigate(Page.CHAT, typing = true)
            focus.requestFocus()
            ime?.show()
        }
    }
    LaunchedEffect(openDigest) {
        if (openDigest > 0) {
            navigate(Page.HELD)
            heldList.scrollToItem(0)
        }
    }
    LaunchedEffect(page, state.connected, state.timeline.lastOrNull()?.id) {
        if (!state.connected || page != Page.CHAT) model.clearTemporary()
    }
    LaunchedEffect(canBrowse) {
        if (!canBrowse) {
            picksState.removeState(Page.FOR_YOU)
            if (page == Page.FOR_YOU) navigate(Page.TODAY)
        }
    }
    BackHandler(sheet == null && (selected != null || page != Page.TODAY)) {
        navigate(when {
            selected != null -> page
            page == Page.FOR_YOU -> beforePicks
            else -> Page.TODAY
        })
    }
    JoanLayout(
        status = if (state.isPairing || state.connection.startsWith(PAIR_CONFIRM)) "Pairing" else state.connection,
        connected = state.connected, page = page, canBrowse = canBrowse,
        controls = { manager.clearFocus(); sheet = Sheet.SETTINGS },
        navigate = { next -> if (page != next || selected != null) navigate(next) }
    ) {
        ScreenNotices(state, model::togglePrivateMode, model::cancelPairing,
            model::toggleGatekeeper, model::dismissBannerError)

        Box(Modifier.weight(1f).fillMaxWidth()) {
            val recordId = selected
            when {
                recordId != null -> NotificationDetails(
                    recordId, state, model, back = { selected = null }
                )
                page == Page.CHAT -> Chat(state, model::undoActionReceipt)
                page == Page.FOR_YOU -> if (canBrowse) picksState.SaveableStateProvider(Page.FOR_YOU) {
                    ForYou(
                        model, foreground, state.connected, undo,
                        ask = { pick ->
                            if (model.draftQuestion(pick)) {
                                navigate(Page.CHAT, typing = true)
                                focus.requestFocus()
                                ime?.show()
                            }
                        }
                    )
                }
                page == Page.HISTORY -> NotificationHistory(
                    day, history, model,
                    onOpen = { manager.clearFocus(); selected = it },
                    onBack = { navigate(Page.TODAY) }
                )
                else -> NotificationInbox(
                    state, day,
                    list = when (page) {
                        Page.SPAM -> spamList
                        Page.HELD -> heldList
                        else -> todayList
                    },
                    spam = page == Page.SPAM, heldOnly = page == Page.HELD,
                    onOpen = { manager.clearFocus(); selected = it },
                    onHistory = { navigate(Page.HISTORY) },
                    onDismiss = model::dismissNotification,
                    onSpam = { navigate(Page.SPAM) }, onBack = { navigate(Page.TODAY) },
                    onClear = model::clearDigest, onPurge = model::purgeAllSpam,
                    onRules = { manager.clearFocus(); sheet = Sheet.RULES },
                    onAllow = { request(Manifest.permission.POST_NOTIFICATIONS) }, onPair = model::pair
                )
            }
            SnackbarHost(undo, Modifier.align(Alignment.BottomCenter))
        }
        Composer(
            draft, model::editDraft, state, focus,
            send = { if (model.sendDraft()) navigate(Page.CHAT, typing = true) },
            voice = { manager.clearFocus(); launchVoice() }
        )
    }
    when (sheet) {
        Sheet.RULES -> MemorySheet(
            state.activeMemories, model::createMemoryFromUi, model::updateMemoryFromUi,
            model::deactivateMemory, onDismiss = { sheet = null }
        )
        Sheet.SETTINGS -> SettingsTraceSheet(
            state, model, request, setWake,
            onOpenRules = { sheet = Sheet.RULES },
            onOpenSpamVault = { navigate(Page.SPAM) },
            onDismiss = { sheet = null }
        )
        null -> Unit
    }
    if (state.isPairing && state.connection.startsWith(PAIR_CONFIRM)) {
        AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false),
            onDismissRequest = model::cancelPairing,
            title = { Text("Confirm pairing") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(
                        state.connection.removePrefix(PAIR_CONFIRM),
                        style = MaterialTheme.typography.headlineLarge.copy(
                            fontFamily = FontFamily.Monospace, letterSpacing = 3.sp
                        ),
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text("On the Jetson or administrator device that showed the QR code, check this phone’s name and enter these six digits. If you started in a terminal, enter them there.")
                }
            },
            confirmButton = { TextButton(onClick = model::cancelPairing) { Text("Cancel pairing") } }
        )
    }
}

@Composable
private fun ForYou(
    model: MainViewModel, foreground: ForegroundRefresh, connected: Boolean,
    undo: SnackbarHostState, ask: (Pick) -> Unit
) {
    val feed = model.picks
    val picks by feed.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var handledRefresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(foreground, connected, refresh) {
        foreground.poll(300_000) {
            val force = handledRefresh != refresh
            handledRefresh = refresh
            feed.refresh(connected || force, force)
            feed.pollRefresh()
        }
    }
    PicksPage(
        state = picks,
        onRefresh = { refresh++ },
        onOpened = feed::opened,
        onSave = feed::toggleSave,
        onHide = { pick ->
            feed.hide(pick)
            scope.launch {
                undo.currentSnackbarData?.dismiss()
                if (undo.showSnackbar("Article hidden", "Undo", duration = SnackbarDuration.Short) ==
                    SnackbarResult.ActionPerformed) feed.unhide(pick)
            }
        },
        onAsk = ask
    )
}

@Composable
internal fun ScreenNotices(
    state: MainUiState, exitPrivate: () -> Unit, cancelPairing: () -> Unit,
    resumeFiltering: () -> Unit, dismissError: () -> Unit
) {
    when {
        state.settings.privateModeActive -> Notice("Private conversation", "Exit", exitPrivate)
        state.isPairing -> Notice("Pairing with Joan…", "Cancel", cancelPairing)
        state.settings.isPaired && !state.connected ->
            Notice("Using phone rules. You can review alerts and draft a message while Joan is offline.")
        !state.settings.gatekeeperEnabled ->
            Notice("Notification filtering is paused.", "Resume", resumeFiltering)
        state.notice != null -> Notice(state.notice)
    }
    if (state.bannerError != null) Notice(state.bannerError, "Dismiss", dismissError, error = true)
}

@Composable
private fun Notice(
    message: String, action: String? = null, onAction: () -> Unit = {}, error: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp)
            .background(if (error) colors.errorContainer else colors.tertiaryContainer, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            message, Modifier.weight(1f).padding(vertical = 9.dp), style = MaterialTheme.typography.bodySmall,
            color = if (error) colors.onErrorContainer else colors.onTertiaryContainer,
            maxLines = 4, overflow = TextOverflow.Ellipsis
        )
        if (action != null) TextButton(onClick = onAction) { Text(action) }
    }
}

@Composable
internal fun Chat(state: MainUiState, undo: (ConversationTurnEntity) -> Unit) {
    val scroll = rememberLazyListState()
    val turns = state.timeline
    val last = turns.lastOrNull()
    LaunchedEffect(last?.id, last?.text, state.isSendingText) {
        if (scroll.firstVisibleItemIndex <= 1 || last?.role == TurnRole.USER) scroll.scrollToItem(0)
    }
    LazyColumn(
        // Keep a gap outside the scrolling viewport. Lazy content padding
        // alone scrolls away when the keyboard or a notice reduces its height.
        Modifier.fillMaxSize().padding(vertical = 8.dp).clipToBounds(), state = scroll, reverseLayout = true,
        contentPadding = PaddingValues(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.Bottom)
    ) {
        if (state.isSendingText) item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text("Joan is responding…", style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (turns.isEmpty() && !state.isSendingText) item {
            Text(
                when {
                    !state.settings.isPaired -> "Pair with Joan on Today to start chatting."
                    state.settings.privateModeActive -> "This private conversation clears when you exit."
                    else -> "Type a message or tap the microphone to talk to Joan."
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        items(turns.asReversed(), key = { "${it.sessionId}:${it.id}:${it.role}" }) { turn ->
            SensitiveContent(turn.sessionId == "private" || turn.sessionId == "temporary" || turn.role == TurnRole.ACTION_RECEIPT)
            if (turn.role == TurnRole.ACTION_RECEIPT) {
                Receipt(turn) { undo(turn) }
            } else {
                val user = turn.role == TurnRole.USER
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (user) Alignment.End else Alignment.Start) {
                    val origin = when (turn.sessionId) {
                        "home" -> "At home"
                        "private" -> "Private"
                        "temporary" -> if (state.isSendingText) "On this phone" else "Temporary review"
                        "joan" -> "Shared"
                        else -> "On this phone"
                    }
                    SectionLabel("${if (user) "You" else "Joan"} · $origin · ${clockLabel(turn.timestamp)}")
                    if (user) {
                        Text(
                            turn.text, Modifier.widthIn(max = 340.dp)
                                .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp))
                                .padding(horizontal = 16.dp, vertical = 11.dp),
                            style = MaterialTheme.typography.bodyLarge
                        )
                    } else Text(turn.text, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

@Composable
internal fun Composer(
    draft: String, edit: (String) -> Unit, state: MainUiState, focus: FocusRequester, send: () -> Unit, voice: () -> Unit
) {
    val typing = draft.isNotBlank()
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(30.dp)
    var focused by remember { mutableStateOf(false) }
    val enabled = if (typing) state.connected && !state.isSendingText else state.connected || state.voiceSession.isActive
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp).background(colors.primaryContainer, shape)
            .then(if (focused) Modifier.border(1.dp, colors.primary, shape) else Modifier)
            .padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        BasicTextField(
            value = draft, onValueChange = edit,
            modifier = Modifier.weight(1f).focusRequester(focus).onFocusChanged { focused = it.isFocused },
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onPrimaryContainer),
            cursorBrush = SolidColor(colors.primary), maxLines = 5,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { if (typing && enabled) send() }),
            decorationBox = { field ->
                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                    if (draft.isEmpty()) Text(
                        if (state.settings.privateModeActive) "Message privately" else "Message Joan",
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    field()
                }
            }
        )
        FilledIconButton(onClick = if (typing) send else voice, enabled = enabled, modifier = Modifier.size(48.dp)) {
            when {
                typing -> Icon(Icons.Outlined.ArrowUpward, "Send message")
                state.voiceSession.isActive -> Icon(Icons.Outlined.GraphicEq, "Return to voice")
                else -> Icon(Icons.Outlined.Mic, "Talk to Joan")
            }
        }
    }
}

@Composable
internal fun ConfirmPhoneAction() {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val client = (context.applicationContext as PixelAgentApp).container.joan
    val pending by client.replyDraft.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
    val draft = pending ?: return
    SensitiveContent()
    fun answer(approved: Boolean) {
        val unlocked = !context.getSystemService(KeyguardManager::class.java).isDeviceLocked
        client.confirmReply(draft.id, approved && unlocked && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(owner, draft.id) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) answer(false)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    key(draft.id) {
        AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            onDismissRequest = { answer(false) },
            title = { Text(if (draft.isReply) "Send reply?" else draft.recipient) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (draft.isReply) Text("${draft.recipient} · ${draft.app}", style = MaterialTheme.typography.titleMedium)
                    Text(draft.text)
                }
            },
            confirmButton = { Button(onClick = { answer(true) }) { Text(if (draft.isReply) "Send" else "Confirm") } },
            dismissButton = { TextButton(onClick = { answer(false) }) { Text("Cancel") } }
        )
    }
}
