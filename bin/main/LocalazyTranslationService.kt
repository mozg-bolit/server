package com.example

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class LocalazyAiItem(val source: String, val key: String? = null)

@Serializable
private data class LocalazyAiRequest(val from: String, val to: String, val items: List<LocalazyAiItem>)

@Serializable
private data class LocalazyAiItemResult(val source: String, val translation: String? = null)

@Serializable
private data class LocalazyAiResponse(val result: Boolean, val message: String? = null, val items: List<LocalazyAiItemResult>? = null)

@Serializable
private data class LocalazyProject(@SerialName("id") val id: String)

class LocalazyTranslationService(private val token: String, private var projectId: String?) : TranslationService {
    private val client = HttpClient(CIO) {
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
    }

    private var resolvedProjectId: String? = projectId?.takeIf { it.isNotBlank() }

    // В файле LocalazyTranslationService.kt

    private suspend fun ensureProjectId(): String? {
        if (resolvedProjectId != null) return resolvedProjectId
        if (!projectId.isNullOrBlank()) {
            resolvedProjectId = projectId
            return projectId
        }

        return try {
            val response = client.get("https://api.localazy.com/projects") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            if (response.status != HttpStatusCode.OK) {
                println("Localazy Error: Failed to fetch projects. HTTP Status: ${response.status}")
                return null
            }
            val responseText = response.bodyAsText()
            val list = Json.decodeFromString<List<LocalazyProject>>(responseText)
            if (list.isEmpty()) {
                println("Localazy Error: Project list is empty for this token.")
                return null
            }
            resolvedProjectId = list.firstOrNull()?.id
            println("Localazy: Project ID resolved automatically -> $resolvedProjectId")
            resolvedProjectId
        } catch (e: Exception) {
            println("Localazy Error: Exception during project resolution: ${e.message}")
            null
        }
    }

    override suspend fun translate(text: String, sourceLangDisplay: String, targetLangDisplay: String): String? {
        if (token.isBlank()) {
            println("Localazy Error: Token is blank.")
            return null
        }
        if (text.isBlank()) return null

        val targetNorm = LanguageCodes.normalizeUserTargetLanguage(targetLangDisplay)
        if (targetNorm.equals("none", ignoreCase = true)) return null
        val to = LanguageCodes.toLocalazyCode(targetNorm) ?: return null
        val sourceNorm = LanguageCodes.normalizeUserTargetLanguage(sourceLangDisplay)
        val from = LanguageCodes.toLocalazyCode(sourceNorm) ?: LanguageCodes.detectSourceLocale(text)
        if (from == to) return null
        val pid = ensureProjectId()

        if (pid == null) {
            println("Localazy Error: Project ID is missing and could not be resolved. Please set LOCALAZY_PROJECT_ID.")
            return null
        }

        return try {
            val response = client.post("https://api.localazy.com/projects/$pid/ai") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, "Bearer $token")
                setBody(
                    LocalazyAiRequest(
                        from = from,
                        to = to,
                        items = listOf(LocalazyAiItem(source = text, key = "chat_msg")),
                    ),
                )
            }
            val body = Json.decodeFromString<LocalazyAiResponse>(response.bodyAsText())
            if (!body.result) {
                println("Localazy AI Error: ${body.message ?: "Unknown error"}")
                return null
            }
            body.items?.firstOrNull()?.translation?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            println("Localazy Error: Exception during translation: ${e.message}")
            null
        }
    }

    fun close() {
        client.close()
    }
}