package com.example

object LanguageCodes {
    private val displayToLocalazy =
        mapOf(
            "english" to "en",
            "russian" to "ru",
            "spanish" to "es",
            "french" to "fr",
            "german" to "de",
        )

    /** UI / DB value for user's preferred reading (native) language. */
    fun normalizeUserTargetLanguage(raw: String?): String {
        if (raw.isNullOrBlank()) return "English"
        val s = raw.trim().lowercase()
        if (s == "none") return "none"
        return displayToLocalazy.keys.firstOrNull { it == s }?.replaceFirstChar { c -> c.uppercaseChar() }
            ?: "English"
    }

    fun toLocalazyCode(displayName: String): String? {
        if (displayName.equals("none", ignoreCase = true)) return null
        return displayToLocalazy[displayName.lowercase().trim()] ?: displayName.lowercase().takeIf { it.length == 2 }
    }

    /** Heuristic for chat: mostly Cyrillic → ru, otherwise en. */
    fun detectSourceLocale(text: String): String {
        val letters = text.count { it.isLetter() }
        if (letters == 0) return "en"
        val cyrillic = text.count { it in '\u0400'..'\u04FF' }
        return if (cyrillic * 2 >= letters) "ru" else "en"
    }
}
