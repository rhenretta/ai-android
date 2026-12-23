package com.personal.pixelagent.network

import java.text.Normalizer
import kotlin.math.abs
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

internal class TextContact(
    private val key: String, val name: String, val phones: MutableSet<String> = mutableSetOf(),
    val aliases: MutableSet<String> = mutableSetOf()
) {
    val full = label(name)
    val first = full.substringBefore(' ')
    fun matchesLookupKey(value: String): Boolean = key.isNotBlank() && value == key

    // An alias helps find a person but cannot redirect an existing relationship.
    val ref by lazy {
        (listOf(key, full) + phones.sorted()).joinToString("\u0000").encodeUtf8().sha256().hex()
    }

    // A lookup reference must change on a rename, but a photo restriction must
    // still apply if *any* directory identity or phone number remains the same.
    fun imagePolicyRefs(secret: ByteString): List<String> {
        require(secret.size == 32 && phones.size <= 64)
        fun tag(kind: String, value: String) = "joan/photo-policy/v1/$kind\u0000$value".encodeUtf8()
            .hmacSha256(secret).hex()
        val identities = buildSet {
            if (key.isNotBlank()) add(tag("lookup", key))
            for (number in phones) {
                // Phone entries have already been normalized by TextNumbers or Android.
                val digits = number.filter(Char::isDigit)
                require(digits.isNotEmpty())
                add(tag("phone", digits))
            }
        }
        require(identities.size in 1..64) // Never truncate away a possible deny match.
        return identities.sorted()
    }

    companion object {
        fun distinctPeople(rows: List<TextContact>, ref: String): List<TextContact> =
            rows.groupBy { it.full to it.phones }.values.map { copies ->
                // Accounts can mirror the same contact. Never combine a subset
                // of someone's numbers, or people sharing just one family line.
                copies.singleOrNull() ?: run {
                    val chosen = copies.firstOrNull { ref.isNotEmpty() && it.ref == ref }
                        ?: copies.minBy { it.key }
                    TextContact(chosen.key, chosen.name, chosen.phones,
                        copies.flatMapTo(mutableSetOf()) { it.aliases })
                }
            }
    }
}

internal data class ContactResult(
    val status: String, val person: TextContact? = null, val choices: List<TextContact> = emptyList(),
    val needsDigits: Boolean = false
)

private val ENDING = Regex("(.+) ending in ([0-9]{4})")
private val MARKS = Regex("[\\p{M}’']")
private val WORD_BREAK = Regex("[^\\p{L}\\p{N}]+")

// Use these loose spellings for contact clues only. A message sender must
// still be an exact, unambiguous contact name or number.
private fun words(value: String): Set<String> =
    Normalizer.normalize(label(value), Normalizer.Form.NFD).replace(MARKS, "")
        .split(WORD_BREAK).filterTo(mutableSetOf()) { it.isNotEmpty() }

private fun oneEdit(a: String, b: String): Boolean {
    if (minOf(a.length, b.length) < 4 || abs(a.length - b.length) > 1) return false
    val prefix = a.commonPrefixWith(b).length
    return a.drop(prefix + if (a.length >= b.length) 1 else 0) ==
        b.drop(prefix + if (b.length >= a.length) 1 else 0)
}

private fun Set<String>.suggests(clue: Set<String>): Boolean {
    // One incomplete or misspelled word, with every other word accounted
    // for. A single initial only narrows a name already supplied.
    val missing = (clue - this).singleOrNull() ?: return false
    return any { word ->
        word !in clue && ((missing.length >= 3 || clue.size > 1) && word.startsWith(missing) ||
            oneEdit(missing, word))
    }
}

internal fun TextQuery.findContact(people: List<TextContact>, numbers: TextNumbers): ContactResult {
    val name = label(sender)
    val number = numbers.phone(sender)
    val ending = ENDING.matchEntire(name)
    val clue = words(ending?.groupValues?.get(1) ?: name)
    val exact = mutableListOf<TextContact>()
    val possible = mutableListOf<TextContact>()
    for (person in people) {
        if (ref.isNotEmpty() || number != null) {
            // Recheck a previously chosen contact without guessing or
            // falling back to a different match when anything changed.
            if ((sender.isEmpty() || name == person.full || name == person.first || number in person.phones) &&
                (ref.isEmpty() || ref == person.ref)) exact.add(person)
            continue
        }
        if (clue.isEmpty()) continue
        val tokens = words(person.full) + person.aliases.flatMap { words(it) }
        if (tokens.containsAll(clue)) exact.add(person)
        else if (tokens.suggests(clue)) possible.add(person)
    }
    val matches = exact.ifEmpty { possible }
    if (ending != null && ref.isEmpty()) {
        val digits = ending.groupValues[2]
        matches.removeAll { contact -> contact.phones.none { it.endsWith(digits) } }
    }
    if (matches.isEmpty()) return ContactResult("unknown")
    if (matches.size > 3 || matches.any { match ->
            match.name.length > MAX_NAME || match.name.any(Char::isISOControl) ||
                people.any { it !== match && it.phones.any(match.phones::contains) }
        }) return ContactResult("ambiguous")
    if (exact.size == 1) return ContactResult("ok", exact.single())

    // No message is returned for a guess, including a single near match.
    // Avoid sending phone numbers or offering indistinguishable choices.
    if (matches.any { contact -> contact.name.none(Char::isLetter) || contact.name.count(Char::isDigit) >= 4 }) {
        return ContactResult("ambiguous")
    }
    if (matches.distinctBy { words(it.full) }.size != matches.size) {
        val distinguishable = ending == null && matches.all { contact ->
            contact.phones.any { phone ->
                phone.length >= 4 && matches.none { other ->
                    other !== contact && other.phones.any { it.endsWith(phone.takeLast(4)) }
                }
            }
        }
        return ContactResult("ambiguous", needsDigits = distinguishable)
    }
    return ContactResult("ambiguous", choices = matches.sortedBy { it.full })
}
