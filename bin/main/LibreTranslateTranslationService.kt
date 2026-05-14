package com.example

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class LibreTranslateRequest(
    val q: String,
    val source: String,
    val target: String,
    val format: String = "text",
    val api_key: String = "",
)

@Serializable
private data class LibreTranslateResponse(val translatedText: String? = null)

class LibreTranslateTranslationService(baseUrl: String) : TranslationService {
    private val endpoint = baseUrl.trimEnd('/') + "/translate"
    // encodeDefaults must be true: otherwise source/format/api_key equal to @Serializable defaults are omitted from JSON and LibreTranslate returns "missing source parameter".
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val client = HttpClient(CIO) {
        install(ContentNegotiation) { json(json) }
    }

    override suspend fun translate(text: String, sourceLangDisplay: String, targetLangDisplay: String): String? {
        if (text.isBlank()) return null
        val targetNorm = LanguageCodes.normalizeUserTargetLanguage(targetLangDisplay)
        if (targetNorm.equals("none", ignoreCase = true)) return null
        val target = LanguageCodes.toLocalazyCode(targetNorm) ?: return null

        val sourceNorm = LanguageCodes.normalizeUserTargetLanguage(sourceLangDisplay)
        val fromUser = LanguageCodes.toLocalazyCode(sourceNorm)
        val hasLetters = text.any { it.isLetter() }
        // Явный язык носителя; если не сопоставился — авто-детект (LibreTranslate).
        val source =
            when {
                fromUser != null -> fromUser
                hasLetters -> LanguageCodes.detectSourceLocale(text)
                else -> "auto"
            }
        if (source == target) return null

        val segments =
            if (text.length <= 1200) {
                listOf(text)
            } else {
                text.split("\n\n").map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf(text) }
            }

        return try {
            val translated =
                segments.map { segment ->
                    translateSegment(segment, source, target) ?: return null
                }
            translated.joinToString("\n\n").trim().takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            println("LibreTranslate Error: ${e.message}")
            null
        }
    }

    private suspend fun translateSegment(text: String, source: String, target: String): String? {
        val response =
            client.post(endpoint) {
                contentType(ContentType.Application.Json)
                setBody(
                    LibreTranslateRequest(
                        q = text,
                        source = source,
                        target = target,
                        format = "text",
                        api_key = "",
                    ),
                )
            }
        val bodyText = response.bodyAsText()
        if (response.status != HttpStatusCode.OK) {
            println("LibreTranslate Error: HTTP ${response.status} — $bodyText")
            return null
        }
        val body = json.decodeFromString<LibreTranslateResponse>(bodyText)
        return body.translatedText?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun close() {
        client.close()
    }
}
