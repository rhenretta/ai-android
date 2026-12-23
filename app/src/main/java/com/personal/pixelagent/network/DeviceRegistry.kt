package com.personal.pixelagent.network

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.personal.pixelagent.data.settings.SecureSettingsStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal fun androidPhoneName(context: Context): String = phoneLabel(
    runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull(),
    Build.MODEL
)

internal fun phoneLabel(settingsName: String?, model: String?): String =
    sequenceOf(settingsName, model, "Android phone").filterNotNull().map { raw ->
        val printable = raw.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
            .trim().take(50)
        if (printable.lastOrNull()?.isHighSurrogate() == true) printable.dropLast(1) else printable
    }.first { it.isNotBlank() }

@Serializable
internal data class JoanDevice(
    val device: String,
    val name: String,
    val kind: String,
    val admin: Boolean = false,
    val primary: Boolean = false,
    val online: Boolean = false,
    val version: String = "",
    val last_seen: Double = 0.0,
    val work: String = "",
    val update: String = "",
    val cleanup: String = "",
    val removed: Boolean = false
) {
    val manageable get() = !removed && kind in setOf("mac", "phone")
}

internal data class DeviceDirectory(
    val administrator: Boolean, val devices: List<JoanDevice>, val invite: MobileIdentity?, val joining: String
)

internal data class DeviceChange(
    val action: String, val target: JoanDevice? = null, val kind: String = "",
    val code: String = "", val digits: String = ""
) {
    val key get() = target?.device ?: "invitation"
    fun body() = buildJsonObject {
        put("action", action)
        when (action) {
            "invite" -> {
                require(kind == "mac" || kind == "phone")
                put("kind", kind)
            }
            "confirm", "cancel" -> {
                require(code.isNotBlank())
                put("code", code)
                if (action == "confirm") {
                    require(digits.matches(Regex("[0-9]{6}")))
                    put("digits", digits)
                }
            }
            "remove", "admin", "primary" -> {
                require(target != null && target.manageable)
                put("target", target.device)
                if (action == "primary") require(target.kind == "phone" && !target.primary)
                if (action == "admin") put("enabled", !target.admin)
            }
            else -> error("Unsupported device action")
        }
        put("confirmed", true)
    }
}

/** This interface belongs only to the unlocked Devices activity. Never expose it
 * through notification replies, assistant tools, voice commands or background jobs. */
internal class DeviceRegistry(
    private val settings: SecureSettingsStore, private val client: JoanTransport
) {
    private val pairing = checkNotNull(settings.pairing)
    private val owner = Json.decodeFromString<MobileIdentity>(pairing)
    private val reader = Json { ignoreUnknownKeys = true }
    val localId get() = owner.device

    suspend fun list() = request(buildJsonObject { put("action", "list") })

    suspend fun rename(androidName: String, nickname: String?) = request(buildJsonObject {
        require(androidName.isNotBlank())
        require(nickname == null || (nickname.isNotBlank() && nickname.length <= 50))
        put("action", "rename_phone")
        put("target", localId)
        put("confirmed", true)
        put("android_name", androidName)
        put("nickname", nickname?.trim())
    })

    suspend fun poll(code: String) = request(buildJsonObject {
        put("action", "status")
        put("code", code)
    })

    suspend fun authorized(change: DeviceChange): DeviceDirectory = request(change.body())

    private suspend fun request(body: JsonObject): DeviceDirectory {
        check(settings.pairing == pairing)
        val result = client.requestForPairing(pairing, "devices", body)
        check(settings.pairing == pairing)
        if (result["ok"] != JsonPrimitive(true)) throw JoanRejected(
            result.string("error").take(180).ifBlank { "Joan declined the change." })
        val admin = result["admin"] == JsonPrimitive(true)
        val devices = result["devices"]?.jsonArray?.map { reader.decodeFromJsonElement<JoanDevice>(it) }.orEmpty()
        require(devices.map { it.device }.distinct().size == devices.size && devices.all { it.device.isNotBlank() })
        val invitation = result["invite"]?.takeIf { admin && body.string("action") == "invite" }?.let {
            val data = reader.decodeFromJsonElement<MobileIdentity>(it)
            require(data.code.isNotBlank() && data.token.isEmpty() && data.device.isEmpty() &&
                data.interactive.isEmpty() && data.host == owner.host && data.port == owner.port && data.pin == owner.pin)
            data
        }
        return DeviceDirectory(admin, devices, invitation, result.string("joining").take(120))
    }
}
