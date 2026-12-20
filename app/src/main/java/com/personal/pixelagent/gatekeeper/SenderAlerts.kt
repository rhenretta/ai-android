package com.personal.pixelagent.gatekeeper

/** Display the complete scope in the existing rule editor and confirmation dialog.
 * Never infer a list of senders from a free-form preference or a relationship. */
internal object SenderAlerts {
    private const val PREFIX = "Alert messages from '"
    private const val SEPARATOR = "', '"
    private const val SUFFIX = "' in any app."
    private val invalid = Regex("""[\p{Cc}\p{Zl}\p{Zp}\u202A-\u202E\u2066-\u2069]|(?<![\p{L}\p{M}])'|'(?!\p{L})""")

    private fun valid(names: List<String>) = names.size in 1..32 && names.all {
        it.length in 1..120 && it == it.trim() && !invalid.containsMatchIn(it) &&
            it.any(Char::isLetterOrDigit)
    }

    fun format(senders: List<String>): String {
        val names = senders.map { it.trim() }.distinctBy { it.lowercase() }
        require(valid(names)) { "Use exact sender display names." }
        return names.joinToString(SEPARATOR, PREFIX, SUFFIX)
    }

    fun parse(statement: String): List<String>? {
        if (!statement.startsWith(PREFIX) || !statement.endsWith(SUFFIX) || statement.length > 4100) return null
        val names = statement.removePrefix(PREFIX).removeSuffix(SUFFIX).split(SEPARATOR)
        return names.takeIf(::valid)
    }
}
