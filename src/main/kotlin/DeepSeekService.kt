package com.example

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.*

class DeepSeekService(private val apiKey: String) {
    private val client = HttpClient(CIO) {
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
    }

    suspend fun translate(text: String, targetLang: String): String? {
        return try {
            val response = client.post("https://api.localazy.com") {
                contentType(ContentType.Application.Json)
                header("Authorization", "Bearer $apiKey")
                setBody(buildJsonObject {
                    put("model", "deepseek-chat")
                    putJsonArray("messages") {
                        addJsonObject {
                            put("role", "system")
                            put("content", "You are a professional translator. Translate the user message to $targetLang. Answer ONLY with the translation, no extra text.")
                        }
                        addJsonObject {
                            put("role", "user")
                            put("content", text)
                        }
                    }
                    put("temperature", 0.0)
                    put("max_tokens", 2048)
                })
            }
            val body = response.bodyAsText()
            val json = Json.parseToJsonElement(body).jsonObject
            json["choices"]?.jsonArray?.get(0)
                ?.jsonObject?.get("message")
                ?.jsonObject?.get("content")
                ?.jsonPrimitive?.content?.trim()
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}