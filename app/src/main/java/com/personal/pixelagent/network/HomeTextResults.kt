package com.personal.pixelagent.network

import com.personal.pixelagent.data.local.SavedTextAlert
import com.personal.pixelagent.data.local.TriageTier
import java.text.Normalizer
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TreeMap
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

internal const val TEXT_SCAN_LIMIT = 10_000
private const val SUMMARY_EXCERPTS = 30
private const val MAX_BODY = 500
internal const val MAX_NAME = 120
private val REF = Regex("[0-9a-f]{64}")
private val ISO_DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val BLANKS = Regex("\\s+")
internal fun label(value: String) =
    Normalizer.normalize(value.trim(), Normalizer.Form.NFC).replace(BLANKS, " ").lowercase(Locale.ROOT)

internal data class TextQuery(
    val sender: String, val ref: String, val start: Long, val end: Long, val zone: ZoneId,
    val recent: Boolean, val offset: Int, val countOnly: Boolean, val unread: Boolean, val resolveOnly: Boolean,
    val thread: Boolean = false, val summary: Boolean = false, val imageContext: Boolean = false,
    val imageInput: Boolean = false, val imageCandidates: Boolean = false, val imageRef: String? = null
) {
    val includePhotos get() = imageContext || imageCandidates
    companion object {
        fun parse(input: JsonObject, zone: ZoneId, today: LocalDate = LocalDate.now(zone)): TextQuery? {
            fun string(key: String) = (input[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun scalar(key: String) = (input[key] as? JsonPrimitive)?.takeUnless { it.isString }
            val sender = string("sender") ?: return null
            val ref = string("contact_ref") ?: return null
            val day = string("day") ?: return null
            val offset = scalar("offset")?.intOrNull?.takeIf { it in 0..TEXT_SCAN_LIMIT } ?: return null
            val count = scalar("count_only")?.booleanOrNull ?: return null
            val unread = scalar("unread")?.booleanOrNull ?: return null
            val resolve = if ("resolve_only" in input) scalar("resolve_only")?.booleanOrNull ?: return null else false
            val thread = if ("thread" in input) scalar("thread")?.booleanOrNull ?: return null else false
            val summary = if ("summary" in input) scalar("summary")?.booleanOrNull ?: return null else false
            val images = if ("image_context" in input) scalar("image_context")?.booleanOrNull ?: return null else false
            val imageInput = if ("image_input" in input) scalar("image_input")?.booleanOrNull ?: return null else false
            val candidates = if ("image_candidates" in input)
                scalar("image_candidates")?.booleanOrNull ?: return null else false
            val imageRef = if ("image_ref" in input) string("image_ref")?.takeIf { REF.matches(it) }
                ?: return null else null
            if (imageInput != (imageRef != null)) return null
            if (imageInput && (!images || ref.isEmpty() || candidates)) return null
            if ((thread || summary) && (count || resolve || offset != 0)) return null
            if (thread && ((sender.isEmpty() && ref.isEmpty()) || unread || summary)) return null
            if ((images || candidates) && ((!thread && !summary) || (sender.isEmpty() && ref.isEmpty()))) return null
            if (sender.length > MAX_NAME || sender != sender.trim() || sender.any(Char::isISOControl) ||
                (ref.isNotEmpty() && !REF.matches(ref)) || (resolve && sender.isEmpty() && ref.isEmpty())) return null
            val first = when (day) {
                "today" -> today
                "yesterday" -> today.minusDays(1)
                "recent" -> today.minusDays(6)
                else -> if (ISO_DATE.matches(day)) runCatching { LocalDate.parse(day) }.getOrNull() ?: return null
                    else return null
            }
            val after = (if (day == "recent") today else first).plusDays(1)
            return TextQuery(sender, ref, first.atStartOfDay(zone).toInstant().toEpochMilli(),
                after.atStartOfDay(zone).toInstant().toEpochMilli(), zone, day == "recent",
                offset, count, unread, resolve, thread, summary, images, imageInput, candidates, imageRef)
        }
    }
}

internal class TextNumbers(private val international: (String) -> String?) {
    private val dialable = Regex("\\+?[0-9() .-]+")
    fun phone(raw: String): String? {
        val value = raw.trim()
        if (!dialable.matches(value)) return null
        val digits = value.filter(Char::isDigit)
        if (digits.isEmpty()) return null
        return international(value) ?: if (value.startsWith('+')) "+$digits" else digits
    }
}

// For a sent text, sender is the other participant (the sole recipient).
internal data class ReceivedText(
    val sender: String, val body: String, val time: Long, val unread: Boolean, val spam: Boolean = false,
    val outgoing: Boolean = false, val photoSource: PhotoSource? = null
)

// Local handles only. Never expose the underlying URI or message identifier.
internal sealed class PhotoSource {
    class Mms(val message: Long) : PhotoSource()
    class Notice(val alert: SavedTextAlert) : PhotoSource()
}
internal class MessagePhoto(
    val localIdentity: String = "", val jpeg: suspend () -> String = { "" }, val describe: suspend () -> String
)

private fun TextQuery.photoRef(contact: TextContact, item: ReceivedText, photo: MessagePhoto): String {
    val origin = when (val source = requireNotNull(item.photoSource)) {
        is PhotoSource.Mms -> "mms:${source.message}"
        is PhotoSource.Notice -> "notice:${source.alert.sbnKey}:${source.alert.postedAt}"
    }
    // Reconstruct using current provider metadata. A contact edit, new part,
    // changed caption, or changed search scope invalidates the old selection.
    return listOf(contact.ref, start, end, unread, thread, origin, item.time, item.outgoing,
        photo.localIdentity, item.body).joinToString("\u0000").encodeUtf8().sha256().hex()
}

internal interface TextSources {
    fun policySecret(): ByteString
    suspend fun contacts(): List<TextContact>
    suspend fun sms(): List<ReceivedText>
    suspend fun mms(): List<ReceivedText>
    suspend fun alerts(): List<SavedTextAlert>
    suspend fun photos(verified: List<PhotoSource>): Map<PhotoSource, List<MessagePhoto>> = emptyMap()
}

private data class Source<T>(val state: String, val rows: List<T> = emptyList())

private suspend fun <T> source(block: suspend () -> List<T>): Source<T> = try {
    val rows = withTimeoutOrNull(3700) { block() }
    when {
        rows == null -> Source("unavailable")
        rows.size > TEXT_SCAN_LIMIT -> Source("partial", rows.take(TEXT_SCAN_LIMIT))
        else -> Source("ok", rows)
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: SecurityException) {
    Source("permission")
} catch (_: Exception) {
    Source("unavailable")
}

internal fun textFailure(
    status: String, sources: Map<String, String> = emptyMap(), choices: List<TextContact> = emptyList(),
    needsDigits: Boolean = false
) = buildJsonObject {
    put("status", status)
    put("name", "")
    put("contact_ref", "")
    put("total", 0)
    put("partial", true)
    put("truncated", false)
    putJsonObject("sources") { sources.forEach { (key, state) -> put(key, state) } }
    putJsonArray("items") {}
    if (choices.isNotEmpty()) putJsonArray("candidates") {
        choices.forEach { person ->
            addJsonObject {
                put("name", person.name)
                put("contact_ref", person.ref)
            }
        }
    }
    if (needsDigits) put("needs_digits", true)
}

internal suspend fun TextQuery.runSearch(data: TextSources, numbers: TextNumbers): JsonObject = coroutineScope {
    val startTime = System.nanoTime()
    val contacts = async { source { data.contacts() } }
    val sms = if (!resolveOnly) async { source { data.sms() } } else null
    val mms = if (!resolveOnly) async { source { data.mms() } } else null
    val alerts = if (!resolveOnly) async { source { data.alerts() } } else null
    val directory = contacts.await()
    val states = mutableMapOf("contacts" to directory.state)
    val scoped = sender.isNotEmpty() || ref.isNotEmpty()
    fun failure(status: String, choices: List<TextContact> = emptyList(), needsDigits: Boolean = false): JsonObject {
        sms?.cancel()
        mms?.cancel()
        alerts?.cancel()
        return textFailure(status, states, choices, needsDigits)
    }
    // An incomplete directory cannot prove uniqueness.
    val people = if (directory.state == "ok") TextContact.distinctPeople(directory.rows, ref) else emptyList()
    val target = if (scoped) {
        if (directory.state != "ok") return@coroutineScope failure(
            if (directory.state == "permission") "permission" else "unavailable")
        val found = findContact(people, numbers)
        found.person ?: return@coroutineScope failure(found.status, found.choices, found.needsDigits)
    } else null
    val policy = if (resolveOnly || imageCandidates || imageInput) {
        try {
            requireNotNull(target).imagePolicyRefs(data.policySecret())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@coroutineScope failure("unavailable")
        }
    } else emptyList()
    fun withPolicy(reply: JsonObject): JsonObject {
        if (!resolveOnly && !imageCandidates) return reply
        return JsonObject(reply + ("image_policy_refs" to JsonArray(policy.map { JsonPrimitive(it) })))
    }
    if (resolveOnly) return@coroutineScope withPolicy(response(target, emptyList(), states, false))

    val inbox = checkNotNull(sms).await()
    val multimedia = checkNotNull(mms).await()
    val saved = checkNotNull(alerts).await()
    states.putAll(mapOf("sms" to inbox.state, "mms" to multimedia.state, "notifications" to saved.state))
    val matches = matchMessages(people, target, numbers, inbox.rows + multimedia.rows, saved.rows)
    // Only look for attachments after the contact, date, direction, read and
    // spam filters have been applied. An unconfirmed contact never gets here.
    val photos = if (includePhotos && target != null) {
        try {
            withTimeoutOrNull(1_200L) { data.photos(matches.mapNotNull { it.photoSource }) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    } else emptyMap()
    val results = matches.filter { it.body.isNotEmpty() || !photos?.get(it.photoSource).isNullOrEmpty() }
    if (results.isEmpty() && inbox.state == "permission" && multimedia.state == "permission") {
        return@coroutineScope failure("permission")
    }
    if (results.isEmpty() && inbox.state == "unavailable" && multimedia.state == "unavailable") {
        return@coroutineScope failure("unavailable")
    }
    val budget = IMAGE_LOOKUP_MS - 500L - (System.nanoTime() - startTime) / 1_000_000
    withPolicy(response(target, results, states, photos == null || states.values.any { it != "ok" }, photos.orEmpty(), budget))
}

internal const val IMAGE_LOOKUP_MS = 8_000L

private suspend fun TextQuery.response(
    contact: TextContact?, results: List<ReceivedText>, states: Map<String, String>, partial: Boolean,
    photos: Map<PhotoSource, List<MessagePhoto>> = emptyMap(), budgetMs: Long = 0
): JsonObject {
    // Only a direct picture question or an exact second-stage selection
    // changes the window. Ordinary conversation discovery uses the latest page.
    val photoIndex = if (imageContext && contact != null) results.indexOfFirst { item ->
        val picture = photos[item.photoSource]?.lastOrNull() ?: return@indexOfFirst false
        imageRef == null || photoRef(contact, item, picture) == imageRef
    } else -1
    val startIndex = if (photoIndex < SUMMARY_EXCERPTS) offset else
        (photoIndex - SUMMARY_EXCERPTS / 2).coerceAtMost(results.size - SUMMARY_EXCERPTS)
    val items = if (countOnly) emptyList() else results.asSequence().drop(startIndex)
        .take(if (thread || summary) SUMMARY_EXCERPTS else 3).toList()
    if (imageCandidates) {
        val refs = if (contact != null) items.mapNotNull { item ->
            val source = item.photoSource ?: return@mapNotNull null
            val photo = photos[source]?.lastOrNull() ?: return@mapNotNull null
            source to photoRef(contact, item, photo)
        }.toMap() else emptyMap()
        return render(contact, results.size, states, partial, items) { source ->
            refs[source]?.let { put("image_ref", it) }
        }
    }
    if (imageInput) {
        // Pick once, before opening any bytes. Never substitute another picture
        // if this attachment is unavailable, its grant expired or encoding failed.
        val source = results.getOrNull(photoIndex)?.photoSource
        val picture = photos[source]?.lastOrNull()
        val jpeg = if (picture == null || contact == null) null else try {
            withTimeoutOrNull(budgetMs) { picture.jpeg() }
                ?.takeIf { it.length in 1..614_400 && it.startsWith("/9j/") }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        return render(contact, results.size, states, partial || jpeg == null, items) {
            if (it in photos) put("image_context", "")
            if (it === source) {
                if (imageRef != null) put("image_ref", imageRef)
                if (jpeg != null) put("image_jpeg", jpeg)
            }
        }
    }
    val descriptions = mutableMapOf<PhotoSource, String>()
    val pictures = items.mapNotNull { it.photoSource }.flatMap { source ->
        photos[source].orEmpty().map { source to it }
    }
    if (pictures.isNotEmpty()) withTimeoutOrNull(budgetMs) {
        for ((source, photo) in pictures.take(2)) {
            val text = try {
                photo.describe().trim()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ""
            }
            if (text.isNotEmpty()) {
                val combined = listOfNotNull(descriptions[source], text).joinToString(" / ")
                descriptions[source] = combined.take(480).dropLastWhile { it.isHighSurrogate() }
            }
        }
    }
    val missingPhotos = pictures.size > 2 || pictures.any { it.first !in descriptions }
    return render(contact, results.size, states, partial || missingPhotos, items) { source ->
        if (source in photos) put("image_context", descriptions[source].orEmpty())
    }
}

private fun TextQuery.render(
    contact: TextContact?, total: Int, states: Map<String, String>, partial: Boolean,
    items: List<ReceivedText>, photoFields: JsonObjectBuilder.(PhotoSource) -> Unit
) = buildJsonObject {
    put("status", "ok")
    put("name", contact?.name.orEmpty().take(MAX_NAME))
    put("contact_ref", contact?.ref.orEmpty())
    put("total", total)
    val clipped = total > TEXT_SCAN_LIMIT ||
        (thread || summary) && (items.size < total || items.any { it.body.length > MAX_BODY })
    if (thread) put("thread", true)
    put("partial", partial || clipped)
    put("truncated", states.values.any { it == "partial" } || clipped)
    putJsonObject("sources") { states.forEach { (key, state) -> put(key, state) } }
    putJsonArray("items") {
        if (countOnly) return@putJsonArray
        val format = DateTimeFormatter.ofPattern(if (recent) "EEE h:mm a" else "h:mm a", Locale.US).withZone(zone)
        for (text in items) {
            addJsonObject {
                put("sender", text.sender.take(MAX_NAME))
                if (thread) put("outgoing", text.outgoing)
                text.photoSource?.let { photoFields(it) }
                put("time", format.format(Instant.ofEpochMilli(text.time)))
                val long = text.body.length > MAX_BODY
                val cut = if (long && text.body[MAX_BODY - 2].isHighSurrogate()) MAX_BODY - 2 else MAX_BODY - 1
                put("body", if (long) text.body.take(cut) + "…" else text.body)
                put("truncated", long)
            }
        }
    }
}

// MessagingStyle snapshots can contain both sides and several days of conversation. Only
// use the latest incoming body, with its own timestamp and one unambiguous author.
private fun SavedTextAlert.received(directOnly: Boolean): ReceivedText? {
    val spam = tier == TriageTier.SPAM
    val suffix = ": " + body.trim()
    val lines = runCatching { Json.decodeFromString<List<String>>(threadMessagesJson) }.getOrDefault(emptyList())
    val author = lines.filter { it.endsWith(suffix) }.map { it.removeSuffix(suffix) }.distinct().singleOrNull()
    if (!spam && (latestMessageAt == null || author.isNullOrBlank() || author == "Me/User" ||
            author.contains(": ") || body.isBlank())) return null
    // A group notification uses its conversation title as sender. Do not fold
    // another thread or another participant's conversation into a private recap.
    if (directOnly && !spam && (author != sender || lines.any {
            !it.startsWith("Me/User: ") && !it.startsWith("$author: ")
        })) return null
    return ReceivedText(author ?: sender, body, latestMessageAt ?: postedAt, !clearedFromDigest, spam)
}

private fun TextQuery.matchMessages(
    people: List<TextContact>, target: TextContact?, numbers: TextNumbers,
    provider: List<ReceivedText>, saved: List<SavedTextAlert>
): List<ReceivedText> {
    val names = people.flatMap { person -> setOf(person.full, person.first).map { it to person } }
        .groupBy({ it.first }, { it.second })
    val byNumber = people.flatMap { person -> person.phones.map { it to person } }.groupBy({ it.first }, { it.second })
    fun identify(raw: ReceivedText, alert: Boolean): ReceivedText? {
        if (raw.outgoing && (!thread || target == null || alert)) return null
        if (raw.time !in start until end || raw.sender.isBlank()) return null
        if (raw.body.isBlank() && !(includePhotos && raw.photoSource != null)) return null
        val phone = numbers.phone(raw.sender)
        // A network-supplied alphanumeric SMS sender ID is not a contact display name.
        val owners = if (phone != null) byNumber[phone] else if (alert) names[label(raw.sender)] else null
        val owner = owners?.singleOrNull()
        if (target != null && owner !== target) return null
        return raw.copy(sender = owner?.name ?: phone ?: raw.sender.trim(), body = raw.body.trim())
    }
    val inbox = provider.mapNotNull { identify(it, false) }
    val duplicates = mutableMapOf<Pair<String, String>, TreeMap<Long, MutableList<Int>>>()
    inbox.forEachIndexed { index, text ->
        if (text.outgoing) return@forEachIndexed
        duplicates.getOrPut(label(text.sender) to text.body) { TreeMap() }
            .getOrPut(text.time) { mutableListOf() }.add(index)
    }
    val blocked = mutableSetOf<Int>()
    val additional = mutableListOf<ReceivedText>()
    val notifications = saved.distinctBy { Triple(it.sbnKey, it.latestMessageAt ?: it.postedAt, it.body) }
        .mapNotNull { notice ->
            val received = notice.received(thread || includePhotos)
            val source = if (includePhotos) PhotoSource.Notice(notice) else null
            // Messages can omit image-only messages from thread lines. Keep
            // an empty placeholder only if the live notification proves the
            // same author, version, timestamp and attachment below.
            val message = received ?: if (source != null && notice.latestMessageAt != null &&
                notice.tier != TriageTier.SPAM) ReceivedText(notice.sender, "", notice.latestMessageAt,
                !notice.clearedFromDigest) else return@mapNotNull null
            identify(message.copy(photoSource = source), true)
        }
    for (notice in notifications) {
        // A provider copy wins for timestamp and true read state. Pair at most one copy,
        // so two identical messages seconds apart do not collapse into a single text.
        val times = duplicates[label(notice.sender) to notice.body]
        val near = times?.let { listOfNotNull(it.floorKey(notice.time), it.ceilingKey(notice.time))
            .minByOrNull { time -> abs(time - notice.time) } }
        if (near != null && abs(near - notice.time) <= 10_000L) {
            val copies = times.getValue(near)
            val index = copies.removeAt(copies.lastIndex)
            if (copies.isEmpty()) times.remove(near)
            if (notice.spam) blocked.add(index)
        } else if (!notice.spam) additional.add(notice)
    }
    return (inbox.filterIndexed { i, _ -> i !in blocked } + additional)
        .filter { !unread || it.unread }.sortedByDescending { it.time }
}
