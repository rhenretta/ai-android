package com.personal.pixelagent.ui

import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.network.*
import com.personal.pixelagent.ui.theme.JoanTheme
import kotlinx.coroutines.*

/** Private review of a public reply. No credentials, recipient or grant come from the intent. */
class WebsiteActivity : ComponentActivity() {
    private val bridge get() = (application as PixelAgentApp).container.websites
    private var challenge: CancellationSignal? = null
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf("")
    private var selected by mutableStateOf("")

    private fun authenticate(label: String, action: suspend () -> String) {
        if (busy || challenge != null) return
        busy = true
        message = "Waiting for device confirmation…"
        val signal = CancellationSignal().also { challenge = it }
        val prompt = BiometricPrompt.Builder(this)
            .setTitle(label)
            .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
            .setConfirmationRequired(true)
            .build()
        prompt.authenticate(signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (signal != challenge) return
                challenge = null
                message = errString.toString()
                busy = false
            }
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (signal != challenge || isFinishing || isDestroyed) return
                challenge = null
                message = "Checking with Joan…"
                lifecycleScope.launch {
                    message = try {
                        action()
                    } catch (_: Exception) {
                        "Couldn’t confirm this action. Check the website request."
                    } finally {
                        busy = false
                    }
                }
            }
        })
    }

    override fun onDestroy() {
        challenge?.cancel()
        challenge = null
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selected = intent.getStringExtra("decision").orEmpty()
        setJoanContent {
            JoanTheme {
                val journal by bridge.store.journal.collectAsStateWithLifecycle()
                val question = journal.questions[selected]
                val route = journal.routes[question?.route]
                val enabled by (application as PixelAgentApp).container.settingsStore.state.collectAsStateWithLifecycle()
                SensitiveContent(enabled.privateModeActive || busy ||
                    (enabled.websiteRequests && (question != null || (selected.isBlank() && journal.questions.isNotEmpty()))))
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxWidth().systemBarsPadding().imePadding()
                        .verticalScroll(rememberScrollState()).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("Website requests", style = MaterialTheme.typography.headlineLarge)
                        if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.primary)
                        when {
                            !enabled.websiteRequests -> Text("Website requests are off in Settings.")
                            question != null && route != null -> key(question) { Review(question, route) }
                            selected.isNotBlank() -> {
                                if (message.isEmpty()) Text("This decision is no longer pending.")
                                TextButton(onClick = { selected = "" }) { Text("All website requests") }
                            }
                            else -> {
                                journal.questions.forEach { (id, q) ->
                                    OutlinedButton(enabled = !busy, onClick = { message = ""; selected = id }) {
                                        Text(q.summary)
                                    }
                                }
                                Links(journal)
                            }
                        }
                        TextButton(onClick = { finish() }) { Text("Close") }
                    }
                }
            }
        }
    }

    @Composable
    private fun Review(question: SiteQuestion, route: WebsiteRoute) {
        var already by remember { mutableStateOf(question.checkThread) }
        var text by remember { mutableStateOf("") }
        var choice by remember { mutableStateOf("") }
        val grant = bridge.store.active ?: return
        Text(route.person + " · " + route.app, style = MaterialTheme.typography.titleLarge)
        Text(route.packageName + " · number ending in " + route.phone.takeLast(4),
            style = MaterialTheme.typography.bodySmall)
        Text(question.summary, style = MaterialTheme.typography.titleMedium)
        Text("In the conversation", color = MaterialTheme.colorScheme.primary)
        Text(question.question)
        if (question.checkThread) Text("Check the original conversation first. If you haven’t answered, reply there now.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!question.checkThread) FilterChip(!already, { already = false; text = "" },
                label = { Text("Reply here") }, enabled = !busy)
            FilterChip(already, { already = true; text = "" }, label = { Text("I already replied") }, enabled = !busy)
        }
        Text(if (already) "Confirm the decision you sent in the conversation. No message will be sent."
            else "Your reply goes to " + route.person + " in " + route.app + " exactly as typed.")
        OutlinedTextField(text, { if (it.length <= 900) text = it }, modifier = Modifier.fillMaxWidth(),
            label = { Text(if (!already) "Your reply" else if (choice == "revise") "Correction sent" else "Your reply (optional)") },
            minLines = 2, enabled = !busy)
        Text("Your decision", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((id, label) in listOf("approve" to "Approve", "deny" to "Decline", "revise" to "Revise"))
                FilterChip(choice == id, { choice = id }, label = { Text(label) }, enabled = !busy)
        }
        val mode = if (already) "already" else "reply"
        val verb = when (choice) { "approve" -> "Approve"; "deny" -> "Decline"; "revise" -> "Revise"; else -> "Decide" }
        val title = if (already) "$verb without sending" else "$verb and send reply"
        Button(onClick = {
            val decision = choice
            val words = text
            authenticate(title) { bridge.decide(grant, question, decision, words, mode).await() }
        }, enabled = !busy && validSiteAnswer(choice, text, mode), modifier = Modifier.fillMaxWidth()) {
            Text(title)
        }
    }

    @Composable
    private fun Links(journal: SiteJournal) {
        val active by bridge.inbox.active.collectAsStateWithLifecycle()
        val grant = bridge.store.active ?: return
        var target by remember { mutableStateOf<SiteCandidate?>(null) }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val candidate = target
            val uri = result.data?.data
            if (result.resultCode == RESULT_OK && candidate != null && uri != null) {
                authenticate("Link " + candidate.sender.take(60) + " to the chosen contact") {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val link = bridge.pairCandidate(grant, candidate, uri)
                            "Linked " + link.person + ". Tell Joan which site this person may request changes to."
                        }.getOrElse {
                            "Check Contacts permission and choose a unique contact matching this conversation."
                        }
                    }
                }
            }
        }
        Text("Linked conversations", style = MaterialTheme.typography.titleMedium)
        if (journal.routes.isEmpty()) Text("No conversations linked yet.")
        journal.routes.values.forEach { link ->
            Text(link.person + " · " + link.app + " · number ending in " + link.phone.takeLast(4))
            Text(if (link.sites.isEmpty()) "No active websites" else link.sites.keys.joinToString(),
                style = MaterialTheme.typography.bodySmall)
            if (link.sites.isEmpty() && journal.questions.values.none { it.route == link.id }) {
                TextButton(enabled = !busy, onClick = {
                    authenticate("Forget link with " + link.person.take(60)) {
                        withContext(Dispatchers.IO) { bridge.forgetInactiveLink(grant, link.id) }
                        "Conversation unlinked. You can now choose a different app."
                    }
                }) { Text("Forget inactive link") }
            }
        }
        HorizontalDivider()
        Text("Link a conversation", style = MaterialTheme.typography.titleMedium)
        Text("Allow alerts, notification access and Contacts. Tell Joan who may request changes and which website they use. " +
            "You can review her questions by tapping a notification or returning here.")
        Text("If Joan can’t verify the original conversation, choose its direct message and then the contact’s number. " +
            "You’ll approve each website separately. During discovery, direct message alerts stay in the original app for two minutes.")
        FilledTonalButton(enabled = !busy, onClick = {
            bridge.inbox.discover()
            bridge.inbox.refresh()
            message = "Looking for direct messages. Leave the original alert open."
        }) { Text("Find conversations") }
        active.values.filter { candidate -> journal.routes.values.none { it.thread == candidate.thread } }
            .sortedByDescending { it.posted }.forEach { candidate ->
                SensitiveContent()
                OutlinedButton(enabled = !busy, onClick = {
                    target = candidate
                    runCatching { picker.launch(Intent(Intent.ACTION_PICK, Phone.CONTENT_URI)) }
                        .onFailure { message = "No contacts picker available." }
                }, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth()) {
                        Text(candidate.sender)
                        Text(candidate.packageName, style = MaterialTheme.typography.bodySmall)
                        Text(candidate.preview, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
    }
}
