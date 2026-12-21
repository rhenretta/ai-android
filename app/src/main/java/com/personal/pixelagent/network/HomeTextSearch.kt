package com.personal.pixelagent.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.PowerManager
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import android.provider.Telephony.Mms
import android.provider.Telephony.Sms
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import com.personal.pixelagent.data.local.AgentDao
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject

/** Read-only, on-demand. Provider rows and phone identifiers never leave the phone. */
internal class HomeTextSearch(private val context: Context, private val dao: AgentDao) {
    suspend fun search(request: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val query = TextQuery.parse(request, ZoneId.systemDefault())
            ?: return@withContext textFailure("unavailable")
        // Don't suspend halfway through a verified lookup after the network
        // wakeup ends. Never light the display or hold a lock between requests.
        val wake = context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Joan:HomeTextLookup")
        wake?.acquire(5_000L)
        try {
            lookup(query)
        } finally {
            if (wake?.isHeld == true) wake.release()
        }
    }

    private suspend fun lookup(query: TextQuery): JsonObject {
        val region = runCatching { context.getSystemService(TelephonyManager::class.java)?.networkCountryIso }
            .getOrNull()?.ifBlank { null } ?: Locale.getDefault().country
        val numbers = TextNumbers { number ->
            PhoneNumberUtils.formatNumberToE164(number, region.uppercase(Locale.ROOT))
        }
        val sources = object : TextSources {
            override suspend fun contacts() = provider(Manifest.permission.READ_CONTACTS) { signal ->
                readContacts(numbers, query.sender.isNotEmpty() && query.ref.isEmpty(), signal)
            }

            override suspend fun sms() = provider(Manifest.permission.READ_SMS) { signal ->
                val result = mutableListOf<ReceivedText>()
                rows(Sms.Inbox.CONTENT_URI, arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.READ), signal,
                    "${Sms.DATE} >= ? AND ${Sms.DATE} < ? AND ${Sms.TYPE} = ?",
                    arrayOf(query.start.toString(), query.end.toString(), Sms.MESSAGE_TYPE_INBOX.toString()),
                    "${Sms.DATE} DESC, ${Sms._ID} DESC", limit = TEXT_SCAN_LIMIT + 1) {
                    val address = getString(0) ?: return@rows
                    val body = getString(1)?.takeIf(String::isNotBlank) ?: return@rows
                    result.add(ReceivedText(address, body, getLong(2), getInt(3) == 0))
                }
                result
            }

            override suspend fun mms() = provider(Manifest.permission.READ_SMS) { signal ->
                readMms(query, signal)
            }

            override suspend fun alerts() = dao.savedTextAlerts(query.start, query.end, TEXT_SCAN_LIMIT + 1)
        }
        return query.runSearch(sources, numbers)
    }

    private fun readContacts(
        numbers: TextNumbers, includeAliases: Boolean, signal: CancellationSignal
    ): List<TextContact> {
        // Fetch the requested name fields and numbers together. The same aggregate
        // contact can have multiple raw names, nicknames and phone numbers.
        val kinds = if (includeAliases) arrayOf(Phone.CONTENT_ITEM_TYPE, Nickname.CONTENT_ITEM_TYPE,
            StructuredName.CONTENT_ITEM_TYPE) else arrayOf(Phone.CONTENT_ITEM_TYPE)
        val people = mutableMapOf<Long, TextContact>()
        rows(Data.CONTENT_URI, arrayOf(Data.CONTACT_ID, Data.LOOKUP_KEY, Data.DISPLAY_NAME,
            Data.MIMETYPE, Data.DATA1, Data.DATA4), signal,
            "${Data.MIMETYPE} IN (${kinds.joinToString { "?" }})", kinds) {
            val key = getString(1) ?: return@rows
            val name = getString(2)?.trim()?.takeIf { it.isNotEmpty() } ?: return@rows
            val person = people.getOrPut(getLong(0)) { TextContact(key, name) }
            // DATA1 holds Phone.NUMBER, Nickname.NAME or StructuredName.DISPLAY_NAME.
            // Only a phone row has a normalized number in DATA4.
            when (getString(3)) {
                Phone.CONTENT_ITEM_TYPE -> {
                    val address = getString(5)?.takeIf { it.startsWith('+') } ?:
                        numbers.phone(getString(4).orEmpty()) ?: return@rows
                    person.phones.add(address)
                }
                Nickname.CONTENT_ITEM_TYPE, StructuredName.CONTENT_ITEM_TYPE ->
                    getString(4)?.takeIf(String::isNotBlank)?.let { person.aliases.add(it) }
            }
        }
        return people.values.filter { it.phones.isNotEmpty() }
    }

    // Address type 137 is the MMS PDU's FROM header. Other addresses may be fellow recipients.
    private fun readMms(query: TextQuery, signal: CancellationSignal): List<ReceivedText> {
        val messages = linkedMapOf<String, Pair<Long, Boolean>>()
        rows(Mms.Inbox.CONTENT_URI, arrayOf(Mms._ID, Mms.DATE, Mms.READ), signal,
            "${Mms.DATE} >= ? AND ${Mms.DATE} < ? AND ${Mms.MESSAGE_BOX} = ?",
            arrayOf((query.start / 1000).toString(), (query.end / 1000).toString(),
                Mms.MESSAGE_BOX_INBOX.toString()), "${Mms.DATE} DESC, ${Mms._ID} DESC") {
            messages[getString(0)] = getLong(1) * 1000L to (getInt(2) == 0)
        }
        val result = mutableListOf<ReceivedText>()
        for (ids in messages.keys.chunked(200)) {
            // Batch the text parts. Never open media or load attachments.
            val bodies = mutableMapOf<String, MutableList<String>>()
            rows(Mms.Part.CONTENT_URI, arrayOf(Mms.Part.MSG_ID, Mms.Part.TEXT), signal,
                "${Mms.Part.MSG_ID} IN (${ids.joinToString { "?" }}) AND ${Mms.Part.CONTENT_TYPE} = ?",
                (ids + "text/plain").toTypedArray(), "${Mms.Part.SEQ} ASC") {
                val text = getString(1)?.takeIf(String::isNotBlank) ?: return@rows
                bodies.getOrPut(getString(0)) { mutableListOf() }.add(text)
            }
            for (id in ids) {
                val body = bodies[id]?.joinToString("\n") ?: continue
                val from = mutableSetOf<String>()
                rows(Mms.Addr.getAddrUriForMessage(id), arrayOf(Mms.Addr.ADDRESS, Mms.Addr.TYPE), signal) {
                    if (getInt(1) == 137) getString(0)?.let { from.add(it) }
                }
                val sender = from.singleOrNull()?.substringBefore("/TYPE=")
                    ?.takeUnless { it.isBlank() || it == "insert-address-token" } ?: continue
                val (time, unread) = messages.getValue(id)
                result.add(ReceivedText(sender, body, time, unread))
            }
        }
        return result
    }

    private fun rows(
        uri: Uri, columns: Array<String>, signal: CancellationSignal, selection: String? = null,
        args: Array<String>? = null, order: String? = null, limit: Int = Int.MAX_VALUE, read: Cursor.() -> Unit
    ) {
        signal.throwIfCanceled()
        checkNotNull(context.contentResolver.query(uri, columns, selection, args, order, signal)).use {
            while (it.moveToNext() && it.position < limit) {
                signal.throwIfCanceled()
                it.read()
            }
        }
    }

    // A blocking Binder call can outlive coroutine cancellation. Cancel the actual query too,
    // and bound worker occupancy even on a provider which ignores its CancellationSignal.
    private suspend fun <T> provider(permission: String, read: (CancellationSignal) -> T): T {
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException()
        }
        return suspendCancellableCoroutine { reply ->
            val signal = CancellationSignal()
            reply.invokeOnCancellation { signal.cancel() }
            workers.dispatch(reply.context) {
                if (reply.isActive) reply.resumeWith(runCatching { read(signal) })
            }
        }
    }

    companion object {
        private val workers = Dispatchers.IO.limitedParallelism(4)
    }
}
