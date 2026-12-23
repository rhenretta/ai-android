package com.personal.pixelagent.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony.Sms
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

/** Read-only operator probe. Never select a recipient, request access or submit a message. */
internal fun receiptDiagnostic(context: Context, ledger: PersonalTextLedger): JsonObject {
    var platformSplit = "unchecked"
    val setup = smsPreflight(context) { platformSplit = it }
    val attempt = try {
        ledger.latest()
    } catch (_: Exception) {
        return siteStatus("ok") {
            put("setup", setup)
            put("platform_split", platformSplit)
            put("attempt", "storage_unavailable")
        }
    }
    return siteStatus("ok") {
        put("setup", setup)
        put("platform_split", platformSplit)
        put("attempt", attempt?.status ?: "none")
        if (attempt == null) return@siteStatus
        put("handoff", attempt.handoff)
        put("parts", attempt.parts)
        put("sent_parts", attempt.sent.size)
        put("delivered_parts", attempt.delivered.size)
        put("failed_parts", attempt.failedCount ?: -1)
        attempt.createdAt?.let { put("created_at", it) }
        // Old journals have no failure code or timestamp. If SMS read access
        // already exists, look for Android's separate failure report for this
        // package only. Never infer that it belongs to a particular request.
        if (attempt.createdAt == null && attempt.parts > 0 && attempt.status == "unknown") {
            recentOwnFailure(context)?.let { (time, code) ->
                put("previous_failure_at", time)
                put("previous_error_code", code)
            }
        }
    }
}

private fun recentOwnFailure(context: Context): Pair<Long, Int>? {
    if (context.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return null
    val cutoff = System.currentTimeMillis() - 2 * 60 * 60_000L
    return runCatching {
        context.contentResolver.query(
            Sms.CONTENT_URI, arrayOf(Sms.CREATOR, Sms.DATE, Sms.ERROR_CODE),
            "${Sms.CREATOR}=? AND ${Sms.TYPE}=? AND ${Sms.DATE}>=?",
            arrayOf(context.packageName, Sms.MESSAGE_TYPE_FAILED.toString(), cutoff.toString()), "${Sms.DATE} DESC"
        )?.use { rows ->
            if (rows.moveToFirst() && rows.getString(0) == context.packageName && rows.getLong(1) >= cutoff)
                rows.getLong(1) to rows.getInt(2) else null
        }
    }.getOrNull()
}
