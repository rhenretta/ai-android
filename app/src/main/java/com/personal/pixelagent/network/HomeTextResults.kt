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

internal const val TEXT_SCAN_LIMIT = 10_000
private const val MAX_BODY = 500
internal const val MAX_NAME = 120
private val REF = Regex("[0-9a-f]{64}")
private val ISO_DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val BLANKS = Regex("\\s+")
internal fun label(value: String) =
    Normalizer.normalize(value.trim(), Normalizer.Form.NFC).replace(BLANKS, " ").lowercase(Locale.ROOT)

internal data class TextQuery(
    val sender: String, val ref: String, val start: Long, val end: Long, val zone: ZoneId,
    val recent: Boolean, val offset: Int, val countOnly: Boolean, val unread: Boolean, val resolveOnly: Boolean
) {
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
                offset, count, unread, resolve)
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

internal data class ReceivedText(
    val sender: String, val body: String, val time: Long, val unread: Boolean, val spam: Boolean = false
)

internal interface TextSources {
    suspend fun contacts(): List<TextContact>
    suspend fun sms(): List<ReceivedText>
    suspend fun mms(): List<ReceivedText>
    suspend fun alerts(): List<SavedTextAlert>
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
    if (resolveOnly) return@coroutineScope response(target, emptyList(), states, false)

    val inbox = checkNotNull(sms).await()
    val multimedia = checkNotNull(mms).await()
    val saved = checkNotNull(alerts).await()
    states.putAll(mapOf("sms" to inbox.state, "mms" to multimedia.state, "notifications" to saved.state))
    val results = matchMessages(people, target, numbers, inbox.rows + multimedia.rows, saved.rows)
    if (results.isEmpty() && inbox.state == "permission" && multimedia.state == "permission") {
        return@coroutineScope failure("permission")
    }
    if (results.isEmpty() && inbox.state == "unavailable" && multimedia.state == "unavailable") {
        return@coroutineScope failure("unavailable")
    }
    response(target, results, states, states.values.any { it != "ok" })
}

private fun TextQuery.response(
    contact: TextContact?, results: List<ReceivedText>, states: Map<String, String>, partial: Boolean
) = buildJsonObject {
    put("status", "ok")
    put("name", contact?.name.orEmpty().take(MAX_NAME))
    put("contact_ref", contact?.ref.orEmpty())
    put("total", results.size)
    put("partial", partial || results.size > TEXT_SCAN_LIMIT)
    put("truncated", states.values.any { it == "partial" } || results.size > TEXT_SCAN_LIMIT)
    putJsonObject("sources") { states.forEach { (key, state) -> put(key, state) } }
    putJsonArray("items") {
        if (countOnly) return@putJsonArray
        val format = DateTimeFormatter.ofPattern(if (recent) "EEE h:mm a" else "h:mm a", Locale.US).withZone(zone)
        for (text in results.asSequence().drop(offset).take(3)) {
            addJsonObject {
                put("sender", text.sender.take(MAX_NAME))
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
private fun SavedTextAlert.received(): ReceivedText? {
    val spam = tier == TriageTier.SPAM
    val suffix = ": " + body.trim()
    val lines = runCatching { Json.decodeFromString<List<String>>(threadMessagesJson) }.getOrDefault(emptyList())
    val author = lines.filter { it.endsWith(suffix) }.map { it.removeSuffix(suffix) }.distinct().singleOrNull()
    if (!spam && (latestMessageAt == null || author.isNullOrBlank() || author == "Me/User" ||
            author.contains(": ") || body.isBlank())) return null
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
        if (raw.time !in start until end || raw.body.isBlank() || raw.sender.isBlank()) return null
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
        duplicates.getOrPut(label(text.sender) to text.body) { TreeMap() }
            .getOrPut(text.time) { mutableListOf() }.add(index)
    }
    val blocked = mutableSetOf<Int>()
    val additional = mutableListOf<ReceivedText>()
    val notifications = saved.distinctBy { Triple(it.sbnKey, it.latestMessageAt ?: it.postedAt, it.body) }
        .mapNotNull { it.received()?.let { message -> identify(message, true) } }
    for (notice in notifications) {
        // A provider copy wins for timestamp and true read state. Pair at most one copy,
        // so two identical messages seconds apart do not collapse into a single text.
        val times = duplicates[label(notice.sender) to notice.body]
        val near = times?.let { listOfNotNull(it.floorKey(notice.time), it.ceilingKey(notice.time))
            .minByOrNull { time -> abs(time - notice.time) } }
        if (near != null && abs(near - notice.time) <= 10_000L) {
            val copies = times.getValue(near)
            val index = copies.removeLast()
            if (copies.isEmpty()) times.remove(near)
            if (notice.spam) blocked.add(index)
        } else if (!notice.spam) additional.add(notice)
    }
    return (inbox.filterIndexed { i, _ -> i !in blocked } + additional)
        .filter { !unread || it.unread }.sortedByDescending { it.time }
}
