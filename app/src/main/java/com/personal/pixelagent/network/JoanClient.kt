package com.personal.pixelagent.network

import com.personal.pixelagent.data.settings.SecureSettingsStore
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

    fun hello() = buildJsonObject {
        if (code.isNotBlank()) {
            put("op", "pair")
            put("code", code)
            put("name", "Pixel")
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
    toolsFactory: () -> PhoneTools
) : JoanTransport {
    private val tools by lazy(toolsFactory)
    private val connectionLock = Mutex()
    private val _status = MutableStateFlow(if (settings.isPaired) "Offline" else "Not paired")
    val status: StateFlow<String> get() = _status
    val replyDraft get() = tools.replyDraft
    fun confirmReply(id: String, approved: Boolean) = tools.confirmReply(id, approved)

    @Volatile private var current: Link? = null
    @Volatile var listenerReady = false
    private var reconnect: Job? = null
    private var failures = 0

    suspend fun endPrivateSession() {
        val link = current ?: return
        // A closed socket also releases all private context on the Jetson.
        try { request("private_end") } catch (_: Exception) { link.disconnect() }
    }

    fun ensureConnected() {
        if (settings.isPaired && current == null) scope.launch {
            runCatching { connected() }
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
        connectionLock.withLock {
            check(unlocked()) { "Unlock the phone to disconnect Joan." }
            settings.savePairing(null, null)
            settings.uncertainRequest = null
            current?.disconnect()
            reconnect?.cancel()
            _status.value = "Not paired"
        }
    }

    private suspend fun connected(): Link = withContext(Dispatchers.IO) {
        connectionLock.withLock {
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
            withTimeoutOrNull(if (pairing) 120_000L else 8_000L) { link.ready.await() }
                ?: throw IOException(if (pairing) "Pairing expired." else "Joan is unavailable.")
            check(current === link) { "Joan disconnected." }
            if (pairing) {
                check(unlocked()) { "Unlock the phone and pair again." }
                settings.savePairing("${target.host}:${target.port}", Json.encodeToString(link.identity))
                settings.uncertainRequest = null
            }
            failures = 0
            _status.value = "Connected"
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
        val interactive = op != "triage" && op != "locked_voice"
        val allowTools = op in setOf("chat", "voice") && body["private"] == JsonPrimitive(false)
        val link = connected()
        if (interactive && !unlocked()) throw DeviceLockedException()
        val outgoing = frame(op, id) {
            body.forEach { (key, value) -> put(key, value) }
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
            val short = op in setOf("history", "status", "private_end", "recommendations", "recommendation_feedback")
            return withTimeoutOrNull(if (short) 8_000L else 120_000L) {
                pending.result.await()
            } ?: throw IOException("Joan has not confirmed this request.")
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
        val pending = ConcurrentHashMap<String, Pending>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (current !== this || !webSocket.send(identity.hello().toString())) disconnect()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (current !== this) return
            try {
                val msg = Json.parseToJsonElement(text).jsonObject
                val id = msg.string("id")
                val op = msg.string("op")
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
                    ready.complete(Unit)
                    return
                }
                if (id.isBlank()) {
                    if (op == "error") disconnect()
                    return
                }
                when (op) {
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
                    "result" -> pending[id]?.result?.complete(msg.getValue("result").jsonObject)
                    "error" -> pending.remove(id)?.result?.completeExceptionally(
                        JoanRejected(msg.string("error").take(200).ifBlank { "Joan declined the request." })
                    )
                    "delta", "transcript", "audio" -> pending[id]?.onEvent?.invoke(msg)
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
            socket?.cancel()
            val failure = IOException("Joan disconnected. Check your internet connection and the Jetson.")
            ready.completeExceptionally(failure)
            pending.values.forEach { it.result.completeExceptionally(failure) }
            pending.clear()
            tools.dismiss()
            _status.value = if (settings.isPaired) "Offline" else "Not paired"
            if (settings.isPaired && reconnect?.isActive != true) {
                reconnect = scope.launch {
                    while (isActive && settings.isPaired && current == null) {
                        delay((1000L shl failures.coerceAtMost(6)))
                        failures++
                        runCatching { connected() }
                    }
                }
            }
        }
    }
}

class JoanRejected(message: String) : IOException(message)
