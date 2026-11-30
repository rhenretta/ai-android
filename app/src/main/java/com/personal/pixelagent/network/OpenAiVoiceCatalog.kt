package com.personal.pixelagent.network

data class VoiceCatalogEntry(
    val id: String,
    val label: String,
    val gender: String,
    val pitch: String,
    val persona: String
)

class OpenAiVoiceCatalog {
    fun listVoices(
        gender: String? = null,
        pitch: String? = null,
        searchQuery: String? = null
    ): List<VoiceCatalogEntry> {
        val search = searchQuery.orEmpty().trim()
        return BUILT_IN_VOICES.filter { voice ->
            (gender.isNullOrBlank() || voice.gender.equals(gender.trim(), ignoreCase = true)) &&
                (pitch.isNullOrBlank() || voice.pitch.equals(pitch.trim(), ignoreCase = true)) &&
                (search.isEmpty() || voice.id.contains(search, ignoreCase = true) ||
                    voice.persona.contains(search, ignoreCase = true))
        }
    }

    fun validateVoiceExistsOrThrow(voiceId: String): VoiceCatalogEntry =
        BUILT_IN_VOICES.firstOrNull { it.id.equals(voiceId.trim(), ignoreCase = true) }
            ?: throw IllegalArgumentException("Unknown OpenAI Realtime voice '$voiceId'.")

    companion object {
        // Built-in voice IDs from the OpenAI Realtime API reference.
        val BUILT_IN_VOICES = listOf(
            VoiceCatalogEntry("marin", "Marin", "female", "medium", "Warm, natural"),
            VoiceCatalogEntry("cedar", "Cedar", "male", "low", "Grounded, conversational"),
            VoiceCatalogEntry("alloy", "Alloy", "neutral", "medium", "Balanced, clear"),
            VoiceCatalogEntry("ash", "Ash", "male", "medium", "Calm, relaxed"),
            VoiceCatalogEntry("ballad", "Ballad", "male", "low", "Measured, gentle"),
            VoiceCatalogEntry("coral", "Coral", "female", "medium", "Friendly, bright"),
            VoiceCatalogEntry("echo", "Echo", "male", "medium", "Direct, even"),
            VoiceCatalogEntry("sage", "Sage", "female", "medium", "Composed, clear"),
            VoiceCatalogEntry("shimmer", "Shimmer", "female", "high", "Light, expressive"),
            VoiceCatalogEntry("verse", "Verse", "male", "medium", "Lively, expressive")
        )
    }
}
