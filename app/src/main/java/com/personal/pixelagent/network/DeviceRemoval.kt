package com.personal.pixelagent.network

import com.personal.pixelagent.data.settings.SecureSettingsStore
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

@Serializable
private data class CleanupReceipt(
    val host: String, val port: Int, val pin: String, val device: String, val receipt: String
)

/** Process restart can happen between any two steps. A new pairing must never be
 * subject to an old cleanup request. Only receipt delivery can overlap a new pairing. */
internal class DeviceRemoval(
    private val settings: SecureSettingsStore,
    private val connect: (MobileIdentity, WebSocketListener) -> WebSocket,
    private val scope: CoroutineScope
) {
    private val lock = Mutex()
    @Volatile var purge: (suspend () -> Unit)? = null

    fun begin(identity: MobileIdentity, msg: JsonObject): Boolean {
        if (identity.code.isNotEmpty() || identity.token.isBlank() || identity.device.isBlank() ||
            msg["op"] != JsonPrimitive("cleanup") || msg["device"] != JsonPrimitive(identity.device)) return false
        val receipt = (msg["receipt"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
        if (receipt.isBlank() || receipt.length > 2048) return false
        val ticket = CleanupReceipt(identity.host, identity.port, identity.pin, identity.device, receipt)
        return settings.beginRemoval(Json.encodeToString(identity), identity.device, Json.encodeToString(ticket))
    }

    fun resume() {
        scope.launch(Dispatchers.IO) {
            lock.withLock {
                var retry = false
                try {
                    if (settings.cleanupRequired()) {
                        checkNotNull(purge).invoke()
                        settings.finishRemoval()
                    }
                    for (ticket in settings.cleanupReceipts()) {
                        val receipt = Json.decodeFromString<CleanupReceipt>(ticket)
                        if (deliver(receipt)) settings.acknowledgeCleanup(receipt.device, ticket)
                        else retry = true
                    }
                } catch (_: Exception) {
                    retry = true
                }
                if (retry && isActive) scope.launch { delay(30_000); resume() }
            }
        }
    }

    // This socket can only send a single idempotent receipt to its original
    // certificate-pinned endpoint. Never forward new credentials or enable tools.
    private suspend fun deliver(receipt: CleanupReceipt): Boolean {
        val result = CompletableDeferred<Boolean>()
        val endpoint = MobileIdentity(receipt.host, receipt.port, receipt.pin)
        val socket = connect(endpoint, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val frame = buildJsonObject {
                    put("op", "cleaned")
                    put("device", receipt.device)
                    put("receipt", receipt.receipt)
                }
                if (!webSocket.send(frame.toString())) result.complete(false)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                result.complete(runCatching {
                    val msg = Json.parseToJsonElement(text).jsonObject
                    msg["op"] == JsonPrimitive("cleaned") && msg["ok"] == JsonPrimitive(true)
                }.getOrDefault(false))
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                result.complete(false)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                result.complete(false)
            }
        })
        return try {
            withTimeoutOrNull(10_000) { result.await() } == true
        } finally {
            socket.cancel()
        }
    }
}
