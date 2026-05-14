package com.example

import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.json.Json

/**
 * Собирает плагины Ktor, SQLite, сервис перевода и все HTTP/WebSocket маршруты мессенджера.
 *
 * Раньше всё лежало в одном огромном `Application.kt`; сейчас маршруты разнесены по файлам `Routes*.kt`
 * для проще чтения и правок.
 */
fun Application.module() {
    DatabaseFactory.init()
    install(ContentNegotiation) { json() }
    install(WebSockets) { contentConverter = KotlinxWebsocketSerializationConverter(Json) }

    val libreUrl = LibreTranslateConfig.baseUrl()
    println("LibreTranslate: endpoint $libreUrl/translate (override with LIBRETRANSLATE_URL)")
    val translationService: TranslationService = LibreTranslateTranslationService(libreUrl)
    val ctx = MessengerContext(translationService)

    adminRoutes()

    routing {
        configureMessengerRootRoute()
        configureAuthRoutes()
        configurePrivateChatRoute()
        configureRoomAndMessageRoutes(ctx)
        configureWebSocketChatRoute(ctx)
        configureUserSettingsAndProfileRoutes()
    }
}
