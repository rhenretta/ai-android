package com.personal.pixelagent.network

import com.personal.pixelagent.BuildConfig
import com.personal.pixelagent.data.local.AppDatabase
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.gatekeeper.PhoneRuleCopy
import java.io.IOException
import java.net.Proxy
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.*

internal const val PAIR_CONFIRM = "Confirm on Jetson · "
private val READOUT_ID = Regex("[a-zA-Z0-9_-]{1,128}")
private val TEXT_SEARCH_FIELDS = setOf(
    "op", "id", "sender", "contact_ref", "day", "offset", "count_only", "unread", "resolve_only"
)
private val OPTIONAL_TEXT_FIELDS = setOf(
    "thread", "summary", "image_context", "image_input", "image_candidates", "image_ref"
)

/** Raised only before a protected request has been sent. */
internal class DeviceLockedException : IllegalStateException()

internal fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun frame(op: String, id: String, fields: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("op", op)
    put("id", id)
    fields()
}

@Serializable
internal class MobileIdentity(
    val host: String,
    val port: Int,
    val pin: String,
    val code: String = "",
    val device: String = "",
    val token: String = "",
    val interactive: String = ""
) {
    init {
        require(host == "joan.ciclops.io" && port == 443 && pin.matches(Regex("[0-9a-f]{64}"))) {
            "Invalid Joan pairing details."
        }
    }

    fun paired(response: JsonObject): MobileIdentity {
        val credentials = listOf("device", "token", "interactive").map { response.string(it) }
        require(credentials.all { it.isNotBlank() }) { "Incomplete pairing response." }
        return MobileIdentity(host, port, pin, device = credentials[0], token = credentials[1],
            interactive = credentials[2])
    }

    fun hello(androidName: String = "Android phone", wakePush: Boolean = false) = buildJsonObject {
        put("version", BuildConfig.VERSION_NAME)
        if (wakePush) put("wake_push_v1", 1)
        put("text_search", 1)
        put("text_probe", 1)
        put("text_image_context", 1)
        put("text_image_input", 1)
        put("text_image_candidates", 1)
        put("text_thread", 1)
        put("websites", 1)
        put("personal_text_v1", 1)
        put("personal_receipt_v1", 1)
        put("phone_rule_copy", 1)
        put("android_name", androidName)
        if (code.isNotBlank()) {
            put("op", "pair")
            put("code", code)
            put("name", androidName)
        } else {
            put("op", "auth")
            put("device", device)
            put("token", token)
        }
    }

    // The pairing challenge authenticates the exact self-signed Jetson leaf.
    // There is no browser CA fallback, proxy, redirect or plain HTTP path.
    fun connect(client: OkHttpClient, listener: WebSocketListener): WebSocket {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<out X509Certificate>, auth: String) {
                throw CertificateException("Client certificates are not supported.")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>, auth: String) {
                val leaf = chain.firstOrNull() ?: throw CertificateException("Missing certificate")
                leaf.checkValidity()
                val digest = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                if (digest.joinToString("") { "%02x".format(it) } != pin) {
                    throw CertificateException("Joan's certificate changed. Pair again at home.")
                }
            }
        }
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return client.newBuilder().sslSocketFactory(tls.socketFactory, trust)
            .hostnameVerifier { name, session ->
                name == host && runCatching {
                    val cert = session.peerCertificates.first() as X509Certificate
                    trust.checkServerTrusted(arrayOf(cert), cert.publicKey.algorithm)
                }.isSuccess
            }.proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(6, TimeUnit.SECONDS)
            .pingInterval(25, TimeUnit.SECONDS).build()
            .newWebSocket(Request.Builder().url("wss://$host:$port/mobile").build(), listener)
    }
}

interface JoanTransport {
    suspend fun request(
        op: String,
        body: JsonObject = JsonObject(emptyMap()),
        id: String = UUID.randomUUID().toString(),
        onEvent: (JsonObject) -> Unit = {}
    ): JsonObject

    // An offline batch belongs to the pairing that created it, even if connection
    // setup suspends while the phone disconnects and pairs with another Jetson.
    suspend fun requestForPairing(pairing: String, op: String, body: JsonObject): JsonObject =
        request(op, body)
}

class JoanClient internal constructor(
    private val settings: SecureSettingsStore,
    private val connect: (MobileIdentity, WebSocketListener) -> WebSocket,
    private val scope: CoroutineScope,
    private val unlocked: () -> Boolean,
    private val searchTexts: suspend (JsonObject) -> JsonObject,
    private val androidName: () -> String = { "Android phone" },
    toolsFactory: () -> PhoneTools
) : JoanTransport {
    internal var websites: WebsiteBridge? = null
    internal var wakeRegistration: (suspend () -> WakeRegistration)? = null
    internal var ruleDatabase: AppDatabase? = null
    internal var personalText: (suspend (String, JsonObject, () -> Boolean) -> JsonObject)? = null
    internal val removal = DeviceRemoval(settings, connect, scope)
    internal val idle = DeviceIdleGate()
    private val tools by lazy(toolsFactory)
    private val connectionLock = Mutex()
    private val searchLock = Mutex()
    private val _status = MutableStateFlow(if (settings.isPaired) "Offline" else "Not paired")
    val status: StateFlow<String> get() = _status
    val replyDraft get() = tools.replyDraft
    fun confirmReply(id: String, approved: Boolean) = tools.confirmReply(id, approved)

    @Volatile private var current: Link? = null
    @Volatile var listenerReady = false
    @Volatile private var networkReady = true
    private var defaultNetwork: Long? = null
    private var reconnect: Job? = null
    private var failures = 0

    // Never carry a previous socket's designation into a new session.
    private fun primaryActive() = current?.primary == true && settings.state.value.run {
        isPaired && primaryPhone == true && !privateModeActive
    } && status.value == "Connected"

    internal val textSessions = TextingSessions(scope, { primaryActive() && unlocked() }, { session ->
        current?.socket?.send(frame("text_session_end", UUID.randomUUID().toString()) {
            put("text_session", session)
        }.toString())
    })

    internal fun phoneIdle(): Boolean = !searchLock.isLocked && current?.pending?.isEmpty() == true &&
        !settings.isPrivateModeActive() && settings.uncertainRequest == null && websites?.hasPendingWork() != true

    suspend fun endPrivateSession() {
        val link = current ?: return
        // A closed socket also releases all private context on the Jetson.
        try { request("private_end") } catch (_: Exception) { link.disconnect() }
    }

    internal fun setHomeTextHistory(enabled: Boolean) {
        if (enabled && !unlocked()) return
        // Serialize with the final lookup reply. An excerpt already sent may
        // still be in speech synthesis, so tell this same live link to stop it.
        synchronized(settings) {
            val link = current
            val revoke = !enabled && link != null && link.ready.isCompleted &&
                settings.homeTextGrant(Json.encodeToString(link.identity)) != null
            settings.setHomeTextHistory(enabled)
            if (revoke && current === link) {
                link?.socket?.send(frame("text_access_revoked", UUID.randomUUID().toString()).toString())
            }
        }
    }

    internal fun refreshWakeRegistration() {
        val link = current ?: return
        if (!link.wakePush || !primaryActive() || wakeRegistration == null) return
        scope.launch(Dispatchers.IO) {
            // A transient Firebase or registration failure must never block
            // the WebSocket, delay a phone command or cause an action replay.
            for (wait in listOf(0L, 5_000L, 30_000L)) {
                delay(wait)
                if (current !== link || !primaryActive() || link.registerWake() == true) break
            }
        }
    }

    internal suspend fun reconnectForWake(signal: WakeSignal) {
        withTimeoutOrNull(30_000L) {
            var confirmed = false
            while (signal.current(settings)) {
                val link = try {
                    connected()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    delay(500)
                    continue
                }
                if (!link.wakePush || !primaryActive() || !signal.current(settings)) break
                val inbound = link.lastInbound
                val acknowledged = if (confirmed) true else link.registerWake(signal)
                if (acknowledged == true) confirmed = true
                if (acknowledged == false && link.lastInbound == inbound) {
                    // Android may still believe a silent socket is live. A
                    // timed-out wake acknowledgement can retire only an idle
                    // socket with no inbound traffic or private work.
                    idle.whenIdle {
                        if (current === link && link.lastInbound == inbound && phoneIdle() &&
                            signal.current(settings)) link.disconnect()
                    }
                }
                if (current !== link) continue
                // Give the active request time to finish on a sleeping phone.
                // No actions or private inputs are stored in this worker.
                while (current === link && signal.current(settings)) delay(500)
            }
        }
    }

    fun ensureConnected() {
        if (networkReady) removal.resume()
        if (networkReady && settings.isPaired && current == null) scope.launch {
            runCatching { connected() }
        }
    }

    // Android delivers these callbacks in order on its connectivity thread.
    // The first callback can follow a successful startup connection. Only
    // replace a live socket when its route actually changes or becomes blocked.
    internal fun networkAvailable(handle: Long) {
        val previous = defaultNetwork
        if (previous == handle) return
        defaultNetwork = handle
        if (previous != null) current?.disconnect()
        networkReady = true
        resetReconnect()
        ensureConnected()
    }

    internal fun networkLost(handle: Long) {
        if (handle != defaultNetwork) return
        networkBlocked(handle, true)
        defaultNetwork = null
    }

    internal fun networkBlocked(handle: Long, blocked: Boolean) {
        if (handle != defaultNetwork || networkReady == !blocked) return
        networkReady = !blocked
        resetReconnect()
        if (blocked) current?.disconnect() else ensureConnected()
    }

    @Synchronized
    private fun resetReconnect() {
        reconnect?.cancel()
        reconnect = null
        failures = 0
    }

    @Synchronized
    private fun scheduleReconnect() {
        if (!networkReady || current != null || !settings.isPaired) return
        reconnect?.cancel()
        val wait = 1000L shl failures.coerceAtMost(3)
        failures++
        reconnect = scope.launch {
            delay(wait)
            // Reauthenticate only. Never replay an interrupted request.
            ensureConnected()
        }
    }

    suspend fun pair(pairingJson: String) = withContext(Dispatchers.IO) {
        check(unlocked()) { "Unlock the phone to pair with Joan." }
        val target = runCatching { Json.decodeFromString<MobileIdentity>(pairingJson.trim()) }
            .getOrElse { throw IllegalArgumentException("Paste the full pairing invitation from Joan.") }
        require(target.code.isNotBlank() && target.token.isEmpty() && target.interactive.isEmpty()) {
            "Use a fresh pairing invitation."
        }
        connectionLock.withLock {
            current?.disconnect()
            open(target)
            Unit
        }
    }

    suspend fun unpair() = withContext(Dispatchers.IO) {
        check(unlocked())
        textSessions.clear()
        websites?.disableForUnpair()
        connectionLock.withLock {
            check(unlocked()) { "Unlock the phone to disconnect Joan." }
            settings.savePairing(null, null)
            settings.uncertainRequest = null
            current?.disconnect()
            resetReconnect()
            _status.value = "Not paired"
        }
    }

    private suspend fun connected(): Link = withContext(Dispatchers.IO) {
        connectionLock.withLock {
            if (!networkReady) throw IOException("Network unavailable.")
            current ?: open(Json.decodeFromString<MobileIdentity>(
                checkNotNull(settings.pairing) { "Pair with Joan first." }
            ))
        }
    }

    private suspend fun open(target: MobileIdentity): Link {
        val pairing = target.code.isNotBlank()
        _status.value = if (pairing) "Pairing" else "Connecting"
        val link = Link(target)
        current = link
        try {
            link.socket = connect(target, link)
            withTimeoutOrNull(if (pairing) 310_000L else 8_000L) { link.ready.await() }
                ?: throw IOException(if (pairing) "Pairing expired." else "Joan is unavailable.")
            synchronized(link) {
                check(current === link) { "Joan disconnected." }
                if (pairing) {
                    check(unlocked()) { "Unlock the phone and pair again." }
                    settings.savePairing("${target.host}:${target.port}", Json.encodeToString(link.identity))
                    settings.uncertainRequest = null
                }
                link.primary?.let { settings.phoneRole(Json.encodeToString(link.identity), it) }
                resetReconnect()
                _status.value = "Connected"
            }
            refreshWakeRegistration()
            return link
        } catch (e: Exception) {
            link.disconnect()
            throw e
        }
    }

    private data class Pending(
        val op: String, val toolsAllowed: Boolean,
        val result: CompletableDeferred<JsonObject>, val onEvent: (JsonObject) -> Unit
    ) {
        val toolIds = ConcurrentHashMap.newKeySet<String>()
        val toolJobs = SupervisorJob()
    }

    override suspend fun requestForPairing(pairing: String, op: String, body: JsonObject): JsonObject =
        send(op, body, UUID.randomUUID().toString(), {}, pairing)

    override suspend fun request(op: String, body: JsonObject, id: String, onEvent: (JsonObject) -> Unit): JsonObject =
        send(op, body, id, onEvent, null)

    private suspend fun send(
        op: String, body: JsonObject, id: String, onEvent: (JsonObject) -> Unit, pairing: String?
    ): JsonObject {
        val backgroundUpdate = op == "device_update"
        if (!backgroundUpdate) check(idle.enter()) { "Joan is updating this phone. Please try again shortly." }
        try {
            return dispatch(op, body, id, onEvent, pairing)
        } finally {
            if (!backgroundUpdate) idle.leave()
        }
    }

    private suspend fun dispatch(
        op: String, body: JsonObject, id: String, onEvent: (JsonObject) -> Unit, pairing: String?
    ): JsonObject {
        val siteEvent = op == "site_event"
        val interactive = if (siteEvent) body.string("event") in setOf("reserve", "confirm")
            else op !in setOf("triage", "locked_voice", "device_update")
        val allowTools = op in setOf("chat", "voice") && body["private"] == JsonPrimitive(false)
        val link = connected()
        if (interactive && !unlocked()) throw DeviceLockedException()
        if (siteEvent || op == "devices" || op == "device_update" || op == "voice_trial") {
            check(pairing != null && pairing == settings.pairing && pairing == Json.encodeToString(link.identity))
            if (op == "voice_trial") check(primaryActive())
            if (siteEvent) check(body.string("event") == "disable" || settings.state.value.websiteRequests)
            if (op == "devices") check(body.string("action") in setOf("list", "status") || body["confirmed"] == JsonPrimitive(true))
        }
        val textFields = if (allowTools) textSessions.fields(op) else JsonObject(emptyMap())
        val outgoing = frame(op, id) {
            body.forEach { (key, value) ->
                if (key !in setOf("text_session", "text_handoff", "text_authenticated") &&
                    !key.startsWith("conversation_voice_")) put(key, value)
            }
            if (op == "voice_trial" || (op == "voice" && allowTools)) {
                val microphone = body.string("conversation_voice_mic")
                require(microphone == "builtin" || microphone.matches(Regex("external-[0-9]+-[0-9]+")))
                put("conversation_voice_mic", microphone)
                put("conversation_voice_v1", true)
                put("conversation_voice_app", BuildConfig.VERSION_CODE)
            }
            textFields.forEach { (key, value) -> put(key, value) }
            if (interactive) put("interactive", link.identity.interactive)
            if (allowTools) put("tools", tools.schemas)
        }
        if (op == "recommendations" || op == "recommendation_feedback") {
            check(pairing != null && pairing == settings.pairing && !settings.isPrivateModeActive() &&
                body["private"] == JsonPrimitive(false)) { "For You is unavailable." }
        }
        val pending = Pending(op, allowTools, CompletableDeferred(), onEvent)
        check(link.pending.putIfAbsent(id, pending) == null)
        try {
            currentCoroutineContext().ensureActive()
            check(current === link && link.socket?.send(outgoing.toString()) == true) { "Joan disconnected." }
            val short = siteEvent || op in setOf("devices", "device_update", "history", "status", "private_end", "recommendations", "recommendation_feedback")
            val response = withTimeoutOrNull(if (short) 8_000L else 120_000L) {
                pending.result.await()
            } ?: throw IOException("Joan has not confirmed this request.")
            if (textFields.isNotEmpty() && current === link) textSessions.result(textFields, response)
            return response
        } finally {
            pending.toolJobs.cancel()
            if (link.pending.remove(id, pending) && !pending.result.isCompleted) {
                link.socket?.send(frame("cancel", id).toString())
            }
        }
    }

    private inner class Link(@Volatile var identity: MobileIdentity) : WebSocketListener() {
        @Volatile var socket: WebSocket? = null
        val ready = CompletableDeferred<Unit>()
        private var awaitingApproval = false
        @Volatile var primary: Boolean? = null
        @Volatile var wakePush = false
        @Volatile var lastInbound: Any = Any()
        private val wakeLock = Mutex()
        @Volatile private var wakeAck: Pair<String, CompletableDeferred<Boolean>>? = null
        val pending = ConcurrentHashMap<String, Pending>()
        private val copying = Mutex()
        private var preparedCopy: String? = null

        // null means no token or authorization. Only a missing network
        // acknowledgement is evidence that a socket may have gone stale.
        suspend fun registerWake(signal: WakeSignal? = null): Boolean? = wakeLock.withLock {
            val provider = wakeRegistration ?: return null
            val pairing = Json.encodeToString(identity)
            fun valid() = current === this@Link && wakePush && primaryActive() &&
                settings.pairing == pairing && (signal == null || signal.current(settings))
            if (!valid()) return null
            val endpoint = try {
                withTimeoutOrNull(6_000L) { provider() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } ?: return null
            val binding = settings.wakeBinding(pairing) ?: return null
            if (!valid()) return null
            val id = UUID.randomUUID().toString()
            val ack = CompletableDeferred<Boolean>()
            wakeAck = id to ack
            try {
                val message = endpoint.frameFor(id, binding, signal?.nonce)
                if (socket?.send(message.toString()) != true) return false
                withTimeoutOrNull(3_000L) { ack.await() } == true && valid()
            } finally {
                wakeAck = null
            }
        }

        // Only the pinned hub can initiate an owner's queued copy. No chat tools,
        // notification history or other grants participate in this exchange.
        private fun copyRules(webSocket: WebSocket, id: String, msg: JsonObject) {
            val db = ruleDatabase ?: return
            val transfer = msg.string("transfer_id")
            val action = msg.string("action")
            if (!READOUT_ID.matches(id) || msg["id"] != JsonPrimitive(id) ||
                !transfer.matches(Regex("[a-f0-9]{32}")) || msg["transfer_id"] != JsonPrimitive(transfer) ||
                action !in setOf("export", "prepare", "import")) return
            val pairing = Json.encodeToString(identity)
            fun valid() = current === this && status.value == "Connected" && settings.pairing == pairing &&
                primary == (action == "export") && settings.state.value.primaryPhone == primary &&
                unlocked() && !settings.isPrivateModeActive()
            scope.launch(Dispatchers.IO) {
                copying.withLock {
                    val result = if (!valid() || !idle.enter()) null else try {
                        when (action) {
                            "export" -> {
                                val rules = PhoneRuleCopy.export(db.agentDao())
                                require(rules.toString().toByteArray().size <= 2_000_000)
                                buildJsonObject { put("rules", rules) }
                            }
                            "prepare" -> {
                                preparedCopy = transfer
                                buildJsonObject {}
                            }
                            else -> {
                                check(preparedCopy == transfer)
                                preparedCopy = null
                                PhoneRuleCopy.merge(db, msg.getValue("rules").jsonArray, transfer, ::valid)
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    } finally {
                        idle.leave()
                    }
                    if (current === this@Link) {
                        webSocket.send(frame("phone_rule_copy_result", id) {
                            put("transfer_id", transfer)
                            if (result != null && valid()) {
                                put("interactive", identity.interactive)
                                put("status", "ok")
                                result.forEach { (key, value) -> put(key, value) }
                            } else put("status", "busy")
                        }.toString())
                    }
                }
            }
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (current !== this) webSocket.cancel()
            else if (!webSocket.send(identity.hello(androidName(), wakeRegistration != null).toString())) disconnect()
        }

        // Verify that the same worker pool can answer while the phone is
        // locked. A probe checks the grant without opening any providers.
        private fun textProbe(webSocket: WebSocket, id: String, msg: JsonObject) {
            if (msg.size != 2 || msg["id"] != JsonPrimitive(id) || !READOUT_ID.matches(id)) return
            scope.launch(Dispatchers.IO) {
                synchronized(settings) {
                    if (current !== this@Link) return@synchronized
                    val enabled = settings.homeTextGrant(Json.encodeToString(identity)) != null
                    webSocket.send(frame("text_probe_result", id) { put("enabled", enabled) }.toString())
                }
            }
        }

        // Only the pinned, authenticated home connection can request a lookup.
        // This read-only path is independent of phone Chat and does not expose
        // any of its tools to the home speaker, even when the phone is unlocked.
        private fun textSearch(webSocket: WebSocket, id: String, msg: JsonObject) {
            if (msg["id"] != JsonPrimitive(id) || !READOUT_ID.matches(id)) return
            val owner = Json.encodeToString(identity)
            val grant = settings.homeTextGrant(owner)
            fun reply(result: JsonObject) = frame("text_search_result", id) { put("result", result) }.toString()
            val disabled = reply(buildJsonObject { put("status", "disabled") })
            if (grant == null) {
                webSocket.send(disabled)
                return
            }
            // Never silently drop an unknown filter or queue another private
            // lookup behind a stale voice request.
            val unavailable = reply(buildJsonObject { put("status", "unavailable") })
            if (msg.keys - OPTIONAL_TEXT_FIELDS != TEXT_SEARCH_FIELDS || idle.installing || !searchLock.tryLock()) {
                webSocket.send(unavailable)
                return
            }
            scope.launch(Dispatchers.IO) {
                val response = try {
                    if (current !== this@Link || settings.homeTextGrant(owner) != grant) disabled
                    else {
                        val timeout = if (msg["image_context"] == JsonPrimitive(true)) IMAGE_LOOKUP_MS else 5_000L
                        withTimeoutOrNull(timeout) { reply(searchTexts(msg)) } ?: unavailable
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    unavailable
                } finally {
                    searchLock.unlock()
                }
                synchronized(settings) {
                    if (current === this@Link) {
                        webSocket.send(if (settings.homeTextGrant(owner) == grant) response else disabled)
                    }
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (current !== this) return
            try {
                lastInbound = Any()
                val msg = Json.parseToJsonElement(text).jsonObject
                val id = msg.string("id")
                val op = msg.string("op")
                if (op == "text_session_end" && ready.isCompleted) {
                    textSessions.invalidate(msg.string("text_session"))
                    return
                }
                if (op == "cleanup") {
                    synchronized(this) {
                        if (current === this && removal.begin(identity, msg)) {
                            disconnect()
                            removal.resume()
                        }
                    }
                    return
                }
                if (!ready.isCompleted) {
                    if (identity.code.isNotEmpty() && op == "confirm" && !awaitingApproval) {
                        val digits = msg["digits"] as? JsonPrimitive
                        require(digits != null && digits.isString && digits.content.matches(Regex("[0-9]{6}")))
                        synchronized(this) {
                            if (current === this && !ready.isCompleted) {
                                awaitingApproval = true
                                _status.value = PAIR_CONFIRM + digits.content
                            }
                        }
                        return
                    }
                    if (identity.code.isNotEmpty() && awaitingApproval && op == "paired") {
                        identity = identity.paired(msg)
                    } else if (identity.code.isNotEmpty() || op != "ready") {
                        ready.completeExceptionally(IOException("Joan declined the connection. Check your pairing."))
                        disconnect()
                        return
                    }
                    primary = when (msg["primary"]) {
                        JsonPrimitive(true) -> true
                        JsonPrimitive(false) -> false
                        else -> null
                    }
                    wakePush = primary == true && msg["wake_push_v1"] == JsonPrimitive(1)
                    ready.complete(Unit)
                    return
                }
                if (id.isBlank()) {
                    if (op == "error") disconnect()
                    return
                }
                when (op) {
                    "wake_registered" -> wakeAck?.takeIf { it.first == id && msg["id"] == JsonPrimitive(id) }
                        ?.second?.complete(true)
                    "phone_rule_copy" -> copyRules(webSocket, id, msg)
                    "personal_text" -> {
                        if (!READOUT_ID.matches(id) || msg["id"] != JsonPrimitive(id)) return
                        val pairing = Json.encodeToString(identity)
                        // Only requests from the paired home speaker omit the phone session.
                        // A blank or malformed ID cannot opt out of lock checks.
                        val session = if ("text_session" in msg) {
                            (msg["text_session"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                        } else null
                        scope.launch(Dispatchers.IO) {
                            // The hub may issue its first lookup immediately after
                            // ready. Finish applying the role before checking it,
                            // without waiting on Firebase or the registration ack.
                            if (!connectionLock.withLock { current === this@Link }) return@launch
                            fun valid() = current === this@Link && primaryActive() && settings.pairing == pairing &&
                                (session == null || session.isNotEmpty() && textSessions.valid(session))
                            val reply = try {
                                when {
                                    !valid() -> siteStatus(if (!unlocked()) "locked" else "disabled")
                                    !idle.enter() -> siteStatus("blocked")
                                    else -> try {
                                        personalText?.invoke(pairing, msg, ::valid) ?: siteStatus("disabled")
                                    } finally { idle.leave() }
                                }
                            } catch (_: Exception) {
                                siteStatus("unknown")
                            }
                            if (current === this@Link && settings.pairing == pairing) {
                                webSocket.send(frame("personal_text_result", id) {
                                    val status = if (valid()) reply else siteStatus(
                                        if (reply.string("status") in setOf("locked", "disabled")) reply.string("status")
                                        else "unknown")
                                    status.forEach { (key, value) -> if (key != "id" && key != "op") put(key, value) }
                                }.toString())
                            }
                        }
                    }
                    "devices_result" -> pending[id]?.takeIf { it.op == "devices" }?.result?.complete(msg)
                    "device_update_result" -> pending[id]?.takeIf { it.op == "device_update" }?.result?.complete(msg)
                    "site_action" -> {
                        if (!READOUT_ID.matches(id) || msg["id"] != JsonPrimitive(id)) return
                        val pairing = Json.encodeToString(identity)
                        val grant = settings.websiteGrant()
                        scope.launch(Dispatchers.IO) {
                            fun valid() = current === this@Link && settings.pairing == pairing &&
                                grant != null && grant == settings.websiteGrant()
                            val result = try {
                                if (grant != null && valid()) {
                                    if (!idle.enter()) siteStatus(if (msg.string("action") == "send") "unsent" else "unknown")
                                    else try { websites?.handle(grant, msg, ::valid) } finally { idle.leave() }
                                } else null
                            } catch (_: Exception) {
                                siteStatus(if (msg.string("action") == "send") "unknown" else "unavailable")
                            }
                            if (current === this@Link) {
                                val reply = if (valid() && result != null) result else siteStatus("disabled")
                                webSocket.send(frame("site_action_result", id) {
                                    reply.forEach { (key, value) -> put(key, value) }
                                }.toString())
                            }
                        }
                    }
                    "site_result" -> pending[id]?.takeIf { it.op == "site_event" }?.result?.complete(msg)
                    "text_probe" -> textProbe(webSocket, id, msg)
                    "text_search" -> textSearch(webSocket, id, msg)
                    "review" -> scope.launch {
                        if (!listenerReady) return@launch
                        val items = runCatching { withTimeout(3500) { tools.review() } }.getOrNull() ?: return@launch
                        if (current === this@Link && listenerReady) {
                            webSocket.send(frame("review_result", id) { put("items", items) }.toString())
                        }
                    }
                    "notification_tool" -> {
                        val parent = msg.string("parent_id")
                        val turn = pending[parent] ?: return
                        if (!turn.toolsAllowed || !turn.toolIds.add(id)) return
                        scope.launch(turn.toolJobs) {
                            fun valid() = current === this@Link && pending[parent] === turn &&
                                !turn.result.isCompleted && unlocked() && !settings.isPrivateModeActive()
                            val answer = runCatching {
                                tools.handle(msg, turn.op == "voice", ::valid)
                            }.getOrElse { toolError("Phone action failed or expired.") }
                            if (current === this@Link) {
                                webSocket.send(frame("notification_result", id) {
                                    put("result", if (valid()) answer else toolError("Unlock to continue."))
                                }.toString())
                            }
                        }
                    }
                    "result" -> pending[id]?.takeUnless { it.op in setOf("device_update", "devices") }
                        ?.result?.complete(msg.getValue("result").jsonObject)
                    "error" -> pending.remove(id)?.result?.completeExceptionally(
                        JoanRejected(msg.string("error").take(200).ifBlank { "Joan declined the request." })
                    )
                    "delta", "progress", "transcript", "audio" -> pending[id]?.onEvent?.invoke(msg)
                }
            } catch (_: Exception) {
                disconnect()
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = disconnect()
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = disconnect()

        @Synchronized
        fun disconnect() {
            if (current !== this) return
            current = null
            textSessions.clear(notify = false)
            socket?.cancel()
            val failure = IOException("Joan disconnected. Check your internet connection and the Jetson.")
            ready.completeExceptionally(failure)
            wakeAck?.second?.complete(false)
            pending.values.forEach { it.result.completeExceptionally(failure) }
            pending.clear()
            tools.dismiss()
            _status.value = if (settings.isPaired) "Offline" else "Not paired"
            scheduleReconnect()
        }
    }
}

class JoanRejected(message: String) : IOException(message)
