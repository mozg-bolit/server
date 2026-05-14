package com.example

object LibreTranslateConfig {
    /** Base URL without trailing slash, e.g. http://localhost:5000 */
    fun baseUrl(): String =
        System.getenv("LIBRETRANSLATE_URL")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "http://localhost:5000"
}
