package com.personal.pixelagent.network

import android.Manifest
import android.content.ContentUris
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
import android.provider.Telephony.Threads
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import com.personal.pixelagent.data.local.AgentDao
import java.security.SecureRandom
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.toByteString

/** Read-only, on-demand. Provider rows and phone identifiers never leave the phone. */
internal class HomeTextSearch(
    private val context: Context, private val dao: AgentDao,
    internal val linkedHistory: LinkedTextHistory? = null,
    private val jpeg: suspend (Uri) -> String = { uri -> LocalImageContext.jpeg(context, uri) },
    private val describe: suspend (Uri) -> String = { uri -> LocalImageContext.describe(context, uri) }
) {
    val activePhotos = ActiveMessagePhotos(context)

    suspend fun search(request: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val query = TextQuery.parse(request, ZoneId.systemDefault())
            ?: return@withContext textFailure("unavailable")
        // Don't suspend halfway through a verified lookup after the network
        // wakeup ends. Never light the display or hold a lock between requests.
        val wake = context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Joan:HomeTextLookup")
        wake?.acquire(if (query.imageContext) IMAGE_LOOKUP_MS else 5_000L)
        try {
            lookup(query)
        } finally {
            if (wake?.isHeld == true) wake.release()
        }
    }

    internal fun phoneNumbers(): TextNumbers {
        val region = runCatching { context.getSystemService(TelephonyManager::class.java)?.networkCountryIso }
            .getOrNull()?.ifBlank { null } ?: Locale.getDefault().country
        return TextNumbers { number ->
            PhoneNumberUtils.formatNumberToE164(number, region.uppercase(Locale.ROOT))
        }
    }

    internal suspend fun websiteContacts(): List<TextContact> = withTimeout(3500) {
        provider(Manifest.permission.READ_CONTACTS) { signal ->
            readContacts(phoneNumbers(), true, signal)
        }
    }

    private suspend fun lookup(query: TextQuery): JsonObject {
        val numbers = phoneNumbers()
        val sources = object : TextSources {
            override fun policySecret() = policySecret(context)

            override suspend fun contacts() = provider(Manifest.permission.READ_CONTACTS) { signal ->
                readContacts(numbers, query.sender.isNotEmpty() && query.ref.isEmpty(), signal)
            }

            override suspend fun sms() = provider(Manifest.permission.READ_SMS) { signal ->
                val result = mutableListOf<ReceivedText>()
                val types = if (query.thread) listOf(Sms.MESSAGE_TYPE_INBOX, Sms.MESSAGE_TYPE_SENT)
                    else listOf(Sms.MESSAGE_TYPE_INBOX)
                rows(if (query.thread) Sms.CONTENT_URI else Sms.Inbox.CONTENT_URI,
                    arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.READ, Sms.TYPE), signal,
                    "${Sms.DATE} >= ? AND ${Sms.DATE} < ? AND ${Sms.TYPE} IN (${types.joinToString { "?" }})",
                    (listOf(query.start, query.end) + types).map { it.toString() }.toTypedArray(),
                    "${Sms.DATE} DESC, ${Sms._ID} DESC", limit = TEXT_SCAN_LIMIT + 1) {
                    val type = getInt(4).takeIf { it in types } ?: return@rows
                    val address = getString(0) ?: return@rows
                    val body = getString(1)?.takeIf(String::isNotBlank) ?: return@rows
                    result.add(ReceivedText(address, body, getLong(2), getInt(3) == 0,
                        outgoing = type == Sms.MESSAGE_TYPE_SENT))
                }
                result
            }

            override suspend fun mms() = provider(Manifest.permission.READ_SMS) { signal ->
                readMms(query, signal, numbers)
            }

            override suspend fun alerts() = linkedHistory?.alerts(query.start, query.end, TEXT_SCAN_LIMIT + 1)
                ?: dao.savedTextAlerts(query.start, query.end, TEXT_SCAN_LIMIT + 1)

            override suspend fun photos(verified: List<PhotoSource>): Map<PhotoSource, List<MessagePhoto>> {
                val messages = verified.filterIsInstance<PhotoSource.Mms>()
                val photos = activePhotos.forAlerts(verified.filterIsInstance<PhotoSource.Notice>(), describe, jpeg)
                if (messages.isEmpty()) return photos
                return photos + provider(Manifest.permission.READ_SMS) { signal -> mmsPhotos(messages, signal) }
            }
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

    private data class MmsHeader(val time: Long, val unread: Boolean, val outgoing: Boolean, val threadId: Long)

    private fun readMms(query: TextQuery, signal: CancellationSignal, numbers: TextNumbers): List<ReceivedText> {
        val messages = linkedMapOf<String, MmsHeader>()
        val boxes = if (query.thread) listOf(Mms.MESSAGE_BOX_INBOX, Mms.MESSAGE_BOX_SENT)
            else listOf(Mms.MESSAGE_BOX_INBOX)
        rows(if (query.thread) Mms.CONTENT_URI else Mms.Inbox.CONTENT_URI,
            arrayOf(Mms._ID, Mms.DATE, Mms.READ, Mms.MESSAGE_BOX, Mms.THREAD_ID), signal,
            "${Mms.DATE} >= ? AND ${Mms.DATE} < ? AND ${Mms.MESSAGE_BOX} IN (${boxes.joinToString { "?" }})",
            (listOf(query.start / 1000, query.end / 1000) + boxes).map { it.toString() }.toTypedArray(),
            "${Mms.DATE} DESC, ${Mms._ID} DESC") {
            val box = getInt(3).takeIf { it in boxes } ?: return@rows
            messages[getString(0)] = MmsHeader(getLong(1) * 1000L, getInt(2) == 0, box == Mms.MESSAGE_BOX_SENT, getLong(4))
        }
        val result = mutableListOf<ReceivedText>()
        val verifyThread = mutableMapOf<Int, Long>()
        for (ids in messages.keys.chunked(200)) {
            // Retrieve text only here. Defer media until after all filters have run.
            val bodies = mutableMapOf<String, MutableList<String>>()
            rows(Mms.Part.CONTENT_URI, arrayOf(Mms.Part.MSG_ID, Mms.Part.TEXT), signal,
                "${Mms.Part.MSG_ID} IN (${ids.joinToString { "?" }}) AND ${Mms.Part.CONTENT_TYPE} = ?",
                (ids + "text/plain").toTypedArray(), "${Mms.Part.SEQ} ASC") {
                val text = getString(1)?.takeIf(String::isNotBlank) ?: return@rows
                bodies.getOrPut(getString(0)) { mutableListOf() }.add(text)
            }
            for (id in ids) {
                val body = bodies[id]?.joinToString("\n").orEmpty()
                if (body.isEmpty() && !query.includePhotos) continue
                val header = messages.getValue(id)
                val from = mutableListOf<String>()
                val to = mutableListOf<String>()
                val cc = mutableListOf<String>()
                var otherRecipient = false
                rows(Mms.Addr.getAddrUriForMessage(id), arrayOf(Mms.Addr.ADDRESS, Mms.Addr.TYPE), signal) {
                    // MMS PDU address types FROM and TO. Never pick the first recipient
                    // of a group, CC, BCC or otherwise ambiguous outgoing message.
                    when (getInt(1)) {
                        130 -> cc.add(getString(0).orEmpty())
                        137 -> from.add(getString(0).orEmpty())
                        151 -> to.add(getString(0).orEmpty())
                        else -> otherRecipient = true
                    }
                }
                if ((query.thread || query.includePhotos) && (otherRecipient || to.size > 1 || from.size > 1)) continue
                val peer = (if (header.outgoing) to else from).singleOrNull()?.substringBefore("/TYPE=")
                    ?.takeUnless { it.isBlank() || it == "insert-address-token" } ?: continue
                if ((query.thread || query.includePhotos) && cc.isNotEmpty()) {
                    // Some incoming Google Messages rows repeat the sender as CC.
                    // Only admit this exact shape after confirming a one-peer thread.
                    if (header.outgoing || header.threadId <= 0 || cc.singleOrNull() != from.single()) continue
                    val recipient = to.singleOrNull()?.substringBefore("/TYPE=")?.let(numbers::phone) ?: continue
                    val author = numbers.phone(peer) ?: continue
                    if (recipient == author) continue
                    verifyThread[result.size] = header.threadId
                }
                val source = if (query.includePhotos) id.toLongOrNull()?.let { PhotoSource.Mms(it) } else null
                result.add(ReceivedText(peer, body, header.time, header.unread, outgoing = header.outgoing,
                    photoSource = source))
            }
        }
        if (verifyThread.isEmpty()) return result
        val direct = singleRecipientThreads(verifyThread.values.toSet(), signal)
        return result.filterIndexed { index, _ -> verifyThread[index]?.let { it in direct } ?: true }
    }

    private fun singleRecipientThreads(ids: Set<Long>, signal: CancellationSignal): Set<Long> {
        val uri = Threads.CONTENT_URI.buildUpon().appendQueryParameter("simple", "true").build()
        val direct = mutableSetOf<Long>()
        for (batch in ids.chunked(200)) {
            val seen = mutableSetOf<Long>()
            val verified = mutableSetOf<Long>()
            try {
                rows(uri, arrayOf(Threads._ID, Threads.RECIPIENT_IDS), signal,
                    "${Threads._ID} IN (${batch.joinToString { "?" }})", batch.map(Long::toString).toTypedArray()) {
                    val id = getLong(0)
                    // A group has multiple space-separated canonical address IDs.
                    val onlyRecipient = getString(1)?.toLongOrNull()
                    if (!seen.add(id)) verified.remove(id)
                    else if (id in batch && onlyRecipient != null && onlyRecipient > 0) verified.add(id)
                }
                direct.addAll(verified)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                signal.throwIfCanceled()
                // Missing or inaccessible metadata cannot authorize any CC rows.
            }
        }
        return direct
    }

    private fun mmsPhotos(
        messages: List<PhotoSource.Mms>, signal: CancellationSignal
    ): Map<PhotoSource, List<MessagePhoto>> {
        val photos = mutableMapOf<PhotoSource, MutableList<MessagePhoto>>()
        for (chunk in messages.chunked(200)) {
            val byId = chunk.associateBy { it.message }
            rows(Mms.Part.CONTENT_URI, arrayOf(Mms.Part.MSG_ID, Mms.Part._ID, Mms.Part.CONTENT_TYPE), signal,
                "${Mms.Part.MSG_ID} IN (${chunk.joinToString { "?" }}) AND ${Mms.Part.CONTENT_TYPE} LIKE ?",
                (chunk.map { it.message.toString() } + "image/%").toTypedArray(),
                "${Mms.Part.SEQ} ASC, ${Mms.Part._ID} ASC") {
                val source = byId[getLong(0)] ?: return@rows
                val partId = getLong(1)
                if (partId <= 0L || getString(2)?.startsWith("image/") != true) return@rows
                // Never open URIs supplied by a sender or by the requesting model.
                val uri = ContentUris.withAppendedId(Mms.Part.CONTENT_URI, partId)
                fun allowed() = context.checkSelfPermission(Manifest.permission.READ_SMS) ==
                    PackageManager.PERMISSION_GRANTED && context.checkSelfPermission(Manifest.permission.READ_CONTACTS) ==
                    PackageManager.PERMISSION_GRANTED
                photos.getOrPut(source) { mutableListOf() }.add(MessagePhoto(
                    localIdentity = partId.toString(),
                    jpeg = { if (allowed()) jpeg(uri).takeIf { allowed() }.orEmpty() else "" },
                    describe = { if (allowed()) describe(uri).takeIf { allowed() }.orEmpty() else "" }
                ))
            }
        }
        return photos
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

        // Scoped to this app installation and never sent over the connection.
        // Preserve across renames, re-pairing, permission toggles and app upgrades.
        @Synchronized private fun policySecret(context: Context): ByteString {
            val prefs = context.getSharedPreferences("joan_home_photo_policy", Context.MODE_PRIVATE)
            val existing = prefs.getString("secret", null)
            if (existing != null) return existing.decodeHex().also { check(it.size == 32) }
            val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }.toByteString()
            check(prefs.edit().putString("secret", secret.hex()).commit())
            return secret
        }
    }
}
