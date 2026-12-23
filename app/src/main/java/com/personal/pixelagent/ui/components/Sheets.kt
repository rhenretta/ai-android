package com.personal.pixelagent.ui.components

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.pixelagent.data.local.MemoryCategory
import com.personal.pixelagent.data.local.MemoryEntity
import com.personal.pixelagent.gatekeeper.SenderAlerts
import com.personal.pixelagent.ui.MainUiState
import com.personal.pixelagent.ui.MainViewModel
import com.personal.pixelagent.ui.SensitiveContent
import com.personal.pixelagent.voice.JoanWakeService
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MemorySheet(
    memories: List<MemoryEntity>,
    onCreateMemory: (MemoryCategory, String) -> Unit,
    onUpdateMemory: (Long, MemoryCategory, String) -> Unit,
    onDeleteMemory: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val grouped = remember(memories) { memories.groupBy { it.category } }

    var isCreatingNew by rememberSaveable { mutableStateOf(false) }
    var newRuleText by rememberSaveable { mutableStateOf("") }
    var newRuleCategory by rememberSaveable { mutableStateOf(MemoryCategory.PREFERENCE) }

    var editingId by rememberSaveable { mutableStateOf<Long?>(null) }
    var editingText by rememberSaveable { mutableStateOf("") }
    var editingCategory by rememberSaveable { mutableStateOf(MemoryCategory.PREFERENCE) }

    val categoryLabels = remember {
        listOf(
            MemoryCategory.STANDING_DIRECTIVE to "Standing Rule",
            MemoryCategory.PREFERENCE to "Preference",
            MemoryCategory.RELATIONSHIP to "Relationship",
            MemoryCategory.ACTIVE_EXPECTATION to "Expectation"
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Phone rules",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                AssistChip(
                    onClick = {
                        isCreatingNew = !isCreatingNew
                        editingId = null
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Add,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = { Text(if (isCreatingNew) "Close" else "New rule") }
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Joan checks these rules when screening notifications. You can ask her in Chat to alert you when someone messages you across apps.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))

            AnimatedVisibility(visible = isCreatingNew) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 14.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = newRuleText,
                            onValueChange = { newRuleText = it },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            placeholder = { Text("Hold messages from 'Weekend ride' in 'Messages'.") },
                            minLines = 2,
                            maxLines = 4
                        )
                        val senderRule = SenderAlerts.parse(newRuleText.trim()) != null
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            categoryLabels.forEach { (cat, label) ->
                                val selected = (if (senderRule) MemoryCategory.STANDING_DIRECTIVE else newRuleCategory) == cat
                                FilterChip(
                                    selected = selected,
                                    enabled = !senderRule || selected,
                                    onClick = { newRuleCategory = cat },
                                    label = { Text(label) }
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = {
                                    isCreatingNew = false
                                    newRuleText = ""
                                }
                            ) {
                                Text("Cancel")
                            }
                            Spacer(Modifier.width(8.dp))
                            Button(
                                onClick = {
                                    val clean = newRuleText.trim()
                                    if (clean.isNotEmpty()) {
                                        onCreateMemory(if (senderRule) MemoryCategory.STANDING_DIRECTIVE else newRuleCategory, clean)
                                        newRuleText = ""
                                        isCreatingNew = false
                                    }
                                },
                                enabled = newRuleText.isNotBlank()
                            ) {
                                Text("Save Rule")
                            }
                        }
                    }
                }
            }

            if (memories.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 28.dp)
                ) {
                    Text(
                        text = "Add a rule here or open a notification to choose what happens next time.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(18.dp)
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .padding(bottom = 24.dp)
                ) {
                    MemoryCategory.entries.forEach { cat ->
                        val itemsForCat = grouped[cat].orEmpty()
                        if (itemsForCat.isNotEmpty()) {
                            item(key = "header_${cat.name}") {
                                Text(
                                    text = when (cat) {
                                        MemoryCategory.STANDING_DIRECTIVE -> "Standing Directives"
                                        MemoryCategory.RELATIONSHIP -> "People & Relationships"
                                        MemoryCategory.PREFERENCE -> "Notification Preferences"
                                        MemoryCategory.ACTIVE_EXPECTATION -> "Active Expectations"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                            items(itemsForCat, key = { it.id }) { mem ->
                                val isEditing = editingId == mem.id
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = if (isEditing) {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    if (isEditing) {
                                        Column(
                                            modifier = Modifier.padding(14.dp),
                                            verticalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Text(
                                                text = "Editing Rule #${mem.id}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            OutlinedTextField(
                                                value = editingText,
                                                onValueChange = { editingText = it },
                                                modifier = Modifier.fillMaxWidth(),
                                                shape = RoundedCornerShape(14.dp),
                                                minLines = 2,
                                                maxLines = 5
                                            )
                                            val senderRule = SenderAlerts.parse(editingText.trim()) != null
                                            val category = if (senderRule) MemoryCategory.STANDING_DIRECTIVE else editingCategory
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                categoryLabels.forEach { (c, label) ->
                                                    FilterChip(
                                                        selected = category == c,
                                                        enabled = !senderRule || category == c,
                                                        onClick = { editingCategory = c },
                                                        label = { Text(label) }
                                                    )
                                                }
                                            }
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.End,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                TextButton(onClick = { editingId = null }) {
                                                    Text("Cancel")
                                                }
                                                Spacer(Modifier.width(8.dp))
                                                Button(
                                                    onClick = {
                                                        val clean = editingText.trim()
                                                        if (clean.isNotEmpty()) {
                                                            onUpdateMemory(mem.id, category, clean)
                                                            editingId = null
                                                        }
                                                    },
                                                    enabled = editingText.isNotBlank()
                                                ) {
                                                    Text("Save Changes")
                                                }
                                            }
                                        }
                                    } else {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = mem.content,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                Spacer(Modifier.height(3.dp))
                                                Text(
                                                    text = "#${mem.id} · ${mem.sourceSummary}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            IconButton(
                                                onClick = {
                                                    isCreatingNew = false
                                                    editingId = mem.id
                                                    editingText = mem.content
                                                    editingCategory = mem.category
                                                }
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Outlined.Edit,
                                                    contentDescription = "Edit rule",
                                                    tint = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                            IconButton(onClick = { onDeleteMemory(mem.id) }) {
                                                Icon(
                                                    imageVector = Icons.Outlined.DeleteOutline,
                                                    contentDescription = "Delete rule",
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String, body: String, checked: Boolean, enabled: Boolean = true, onToggle: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onToggle, enabled = enabled,
            modifier = Modifier.semantics { contentDescription = title })
    }
}

@Composable
internal fun HomeTextHistoryControls(
    paired: Boolean, enabled: Boolean, onToggle: (Boolean) -> Unit, checkAccess: suspend () -> String
) {
    SwitchRow(
        "Home text history",
        "After a voice match at home, Joan can check contacts, received texts and saved notifications, " +
            "even while locked or in Private Mode. Questions about a conversation can include your sent texts. " +
            "OpenAI processes matching excerpts for answers and speech. Joan can send OpenAI a resized " +
            "photo when relevant to your question about a conversation. Photo rules can follow a renamed contact. " +
            "A recording could match your voice.",
        enabled, enabled = paired, onToggle = onToggle
    )
    if (enabled) {
        val scope = rememberCoroutineScope()
        var checking by remember { mutableStateOf(false) }
        var summary by remember { mutableStateOf<String?>(null) }
        TextButton(enabled = !checking, onClick = {
            checking = true
            summary = null
            scope.launch {
                try { summary = checkAccess() } finally { checking = false }
            }
        }) {
            Text(if (checking) "Checking this phone…" else "Check access")
        }
        summary?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsTraceSheet(
    state: MainUiState, model: MainViewModel,
    request: (String) -> Unit, setWake: (Boolean) -> Unit, onOpenRules: () -> Unit,
    onOpenSpamVault: () -> Unit, onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val settings = state.settings
    val permissions = state.permissions
    val wake by JoanWakeService.enabled.collectAsStateWithLifecycle()
    val wakeError by JoanWakeService.error.collectAsStateWithLifecycle()
    var showAudit by rememberSaveable { mutableStateOf(false) }
    var unpair by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val busy = state.isSendingText || state.voiceSession.isActive
    val sensitive = settings.privateModeActive || showAudit || unpair
    SensitiveContent(sensitive)
    ModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        properties = ModalBottomSheetProperties(
            securePolicy = if (sensitive) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
        ),
        containerColor = colors.surface
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Text("Settings", style = MaterialTheme.typography.headlineLarge)
                Spacer(Modifier.height(16.dp))
                SectionLabel("Conversation")
                SwitchRow(
                    "Private Mode",
                    if (busy) "Finish this turn before switching modes."
                    else "Keep this conversation out of shared history. Private messages clear when you exit.",
                    settings.privateModeActive, enabled = !busy
                ) { model.togglePrivateMode() }
                SwitchRow(
                    "Listen for “Hey Joan”",
                    "This phone listens locally, even when locked. A notification shows when the mic is on. Unlock to hear private details or take action.",
                    wake, enabled = settings.isPaired || wake, onToggle = setWake
                )
                wakeError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }
                if (settings.primaryPhone == false) Text("Readouts, texting and website requests use the primary phone. An administrator can change it in Devices.",
                    style = MaterialTheme.typography.bodySmall)
                if (settings.primaryPhone == true) {
                    Text("Personal texts", style = MaterialTheme.typography.titleSmall)
                    Text("Joan sends texts to approved contacts by voice or in Chat. She asks for spoken " +
                        "confirmation for sensitive messages and changes to contact permissions. " +
                        "Joan doesn’t check who’s speaking. Anyone the home speaker or this unlocked phone " +
                        "can hear could send or approve a text or change who Joan can text. " +
                        "Allow Contacts and Send SMS for new texts. Carrier charges may apply.",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                HomeTextHistoryControls(settings.isPaired && settings.primaryPhone != false, settings.homeTextHistory,
                    model::setHomeTextHistory, model::checkHomeTextAccess)
                if (settings.primaryPhone == true) {
                    OutlinedButton(enabled = !busy && !settings.privateModeActive, onClick = {
                        context.startActivity(Intent(context, com.personal.pixelagent.ui.VoiceTrialActivity::class.java))
                    }) { Text("Optional voice practice") }
                }
                SwitchRow(
                    "Website requests",
                    "Joan reviews linked conversations on the Jetson, remembers website history and sends replies. " +
                        "Approve each site on this phone. Linked alerts stay in the original app. Turning this off clears phone links and requests a pause.",
                    settings.websiteRequests, enabled = settings.isPaired && settings.primaryPhone != false, onToggle = model::setWebsiteRequests
                )
                if (settings.websiteRequests) {
                    TextButton(onClick = {
                        context.startActivity(Intent(context, com.personal.pixelagent.ui.WebsiteActivity::class.java))
                    }) { Text("Link a conversation or review approvals") }
                    Text("Allow Contacts under Optional access. Texts adds available SMS history. " +
                        "Send SMS lets Joan text completion updates if the original app cannot send them.",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    if (settings.homeTextHistory) {
                        Text("For home readouts, this phone saves encrypted Google Messages previews during " +
                            "setup and in linked chats. Turning off Home text history clears those copies.",
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 14.dp))
                SectionLabel("Notifications")
                SwitchRow(
                    "Review notifications", "Sort alerts, hold routine updates and block spam. Android controls notification sounds.",
                    settings.gatekeeperEnabled
                ) { model.toggleGatekeeper() }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = onOpenRules) { Text("Phone rules") }
                    TextButton(onClick = onOpenSpamVault) { Text("Review spam") }
                }
                HorizontalDivider(Modifier.padding(vertical = 14.dp))
                SectionLabel("Connection")
                if (settings.isPaired) {
                    Text(
                        "${state.connection} · ${settings.joanEndpoint}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    OutlinedButton(onClick = {
                        context.startActivity(Intent(context, com.personal.pixelagent.ui.DevicesActivity::class.java))
                    }) { Text("Devices") }
                    TextButton(onClick = { unpair = true }, enabled = !busy && !settings.privateModeActive) {
                        Text("Unpair this phone", color = colors.error)
                    }
                }
                if (state.showSetupCard) OnboardingCard(
                    state, onRequestNotifications = { request(Manifest.permission.POST_NOTIFICATIONS) }, onPair = model::pair
                )
                if (state.isPairing) TextButton(onClick = model::cancelPairing) { Text("Cancel pairing") }
                if (state.bannerError != null) Text(state.bannerError, color = colors.error)
                HorizontalDivider(Modifier.padding(vertical = 14.dp))
                SectionLabel("Optional access")
                Text(
                    "Use contact and activity signals to help filter messages. Conversation detection clears matching alerts when you open a thread.",
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant
                )
                val grants = listOf(
                    Triple("Contacts", Manifest.permission.READ_CONTACTS, permissions.contactsGranted),
                    Triple("Texts", Manifest.permission.READ_SMS, permissions.smsGranted),
                    Triple("Send SMS", Manifest.permission.SEND_SMS, permissions.sendSmsGranted),
                    Triple("Call history", Manifest.permission.READ_CALL_LOG, permissions.callLogGranted),
                    Triple("Calendar", Manifest.permission.READ_CALENDAR, permissions.calendarGranted)
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    grants.forEach { (name, permission, granted) ->
                        AssistChip(
                            onClick = {
                                if (granted) context.startActivity(
                                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                                ) else request(permission)
                            },
                            label = { Text(name) },
                            leadingIcon = {
                                Icon(if (granted) Icons.Outlined.Check else Icons.Outlined.Add, null, Modifier.size(16.dp))
                            }
                        )
                    }
                }
                TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                    Text("Conversation detection · ${if (permissions.accessibilityEnabled) "On" else "Off"}")
                }
                TextButton(onClick = {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                }) { Text("Android app settings") }
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { showAudit = !showAudit },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Recent decisions", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Icon(if (showAudit) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                }
            }
            if (showAudit) {
                if (state.recentTraces.isEmpty()) item { Text("No recent decisions.") }
                items(state.recentTraces, key = { it.id }) { trace ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("${trace.subsystem} · ${trace.eventType} · ${clockLabel(trace.timestamp)}",
                            style = MaterialTheme.typography.labelMedium, color = colors.primary)
                        Text(trace.reasoningRationale, style = MaterialTheme.typography.bodySmall)
                        Text(trace.decisionPayload, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = colors.onSurfaceVariant)
                        trace.errorStack?.let { Text(it.take(260), style = MaterialTheme.typography.bodySmall, color = colors.error) }
                        HorizontalDivider(Modifier.padding(top = 10.dp))
                    }
                }
            }
        }
    }
    if (unpair) AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { unpair = false },
        title = { Text("Unpair this phone?") },
        text = { Text("Joan will disconnect and stop listening for the wake phrase. Your rules and notification history stay on this phone.") },
        confirmButton = {
            Button(onClick = {
                if (wake) setWake(false)
                model.unpair()
                unpair = false
                onDismiss()
            }) { Text("Unpair") }
        },
        dismissButton = { TextButton(onClick = { unpair = false }) { Text("Cancel") } }
    )
}
