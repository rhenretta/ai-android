package com.personal.pixelagent.network

import kotlinx.serialization.json.*
import java.text.Normalizer

/** A contact lookup can include several lines. Only one exact line can be
 * authorized. Replacing any directory identity or number changes its reference. */
internal data class PersonalTarget(val contact: TextContact, val phone: String) {
    val ref = siteDigest("personal-text/v1", contact.ref, phone)
    val last4 = phone.takeLast(4)

    fun describe(fields: JsonObjectBuilder) = with(fields) {
        put("ref", ref)
        put("contact_ref", contact.ref)
        put("name", contact.name)
        put("last4", last4)
    }
}

private val viablePhone = Regex("\\+[1-9][0-9]{6,14}")
private val suffix = Regex("""(?:(.*?)\s+)?(?:ending(?: in)?\s+)?([0-9]{4})""")
private val marks = Regex("[\\p{M}’']")
private val separator = Regex("[^\\p{L}\\p{N}]+")

private fun contactWords(value: String): Set<String> =
    Normalizer.normalize(label(value), Normalizer.Form.NFD).replace(marks, "")
        .split(separator).filterTo(mutableSetOf()) { it.isNotBlank() }

internal class PersonalDirectory(contacts: List<TextContact>, private val numbers: TextNumbers) {
    private val people = TextContact.distinctPeople(contacts, "")
    private val shared = people.flatMap { it.phones }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    private fun safeName(person: TextContact) = person.name.length in 1..MAX_NAME &&
        person.name.any(Char::isLetter) && person.name.count(Char::isDigit) < 4 &&
        person.name.none { it.isISOControl() || it.category == CharCategory.FORMAT }

    fun byRef(ref: String): PersonalTarget? = people.asSequence().filter(::safeName)
        .flatMap { person -> person.phones.asSequence().filter { it !in shared && viablePhone.matches(it) }
            .map { PersonalTarget(person, it) } }
        .singleOrNull { it.ref == ref }

    fun resolve(query: String, contactRef: String, spoken: Boolean = false): JsonObject {
        fun result(status: String, candidates: List<PersonalTarget> = emptyList()) = siteStatus(status) {
            putJsonArray("candidates") {
                candidates.forEach { candidate -> addJsonObject { candidate.describe(this) } }
            }
        }
        val value = label(query)
        if (query.length > MAX_NAME || value.isEmpty() && contactRef.isEmpty()) return result("missing")
        val dialed = numbers.phone(value)
        val exact = dialed?.takeIf { it.length >= 7 }
        val ending = if (exact == null) suffix.matchEntire(value) else null
        val digits = ending?.groupValues?.get(2)
        val name = if (exact != null) "" else ending?.groupValues?.get(1) ?: value
        val words = contactWords(name)
        if (exact == null && digits == null && words.isEmpty() && value.isNotEmpty()) return result("missing")
        if (words.isNotEmpty() && words.none { it.any(Char::isLetter) }) return result("missing")
        // Treat homophones equally. Require a separate saved word for each
        // distinct clue within a single name or alias.
        val clues = words.groupingBy { word ->
            if (spoken && contactRef.isEmpty() && word.all(Char::isLetter)) SpokenNames.equivalents(word)
            else setOf(word)
        }.eachCount()
        val matches = mutableListOf<PersonalTarget>()
        for (person in people) {
            if (contactRef.isNotEmpty() && person.ref != contactRef) continue
            if (clues.isNotEmpty() && (listOf(person.full) + person.aliases).none {
                    val saved = contactWords(it)
                    clues.all { (spellings, count) -> saved.count { word -> word in spellings } >= count }
                }) continue
            val selected = person.phones.filter {
                (exact == null || exact == it) && (digits == null || it.endsWith(digits))
            }
            if (selected.isEmpty()) continue
            if (!safeName(person) || selected.any { it in shared || !viablePhone.matches(it) })
                return result("ambiguous")
            for (phone in selected) matches.add(PersonalTarget(person, phone))
        }
        if (matches.isEmpty()) return result("missing")
        if (matches.size > 6 || matches.distinctBy { it.contact.full to it.last4 }.size != matches.size)
            return result("ambiguous")
        val candidates = matches.sortedWith(compareBy({ it.contact.full }, { it.last4 }))
        return result(if (candidates.size == 1) "ok" else "ambiguous", candidates)
    }
}
