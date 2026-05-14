package com.example

import com.example.service.WebSocketChatService
import io.ktor.server.application.call
import io.ktor.server.routing.Route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText

/**
 * WebSocket `/chat/{roomId}?userId=` — каждое подключение **обязано** передавать `userId` (привязка сокета к аккаунту).
 * Входящие кадры обрабатывает [WebSocketChatService] (авторизация отправителя, переводы, рассылка).
 */
fun Route.configureWebSocketChatRoute(ctx: MessengerContext) {
    val chatService = WebSocketChatService(ctx, ctx.translationService)

    webSocket("/chat/{roomId}") {
        val roomId = call.parameters["roomId"]!!
        val handshakeViewerId =
            call.request.queryParameters["userId"]?.trim()?.takeIf { it.isNotEmpty() } ?: run {
                close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "userId required"))
                return@webSocket
            }

        val sessionSet = ctx.sessionSetForRoom(roomId)
        sessionSet.add(this)
        ctx.wsViewerUserId[this] = handshakeViewerId

        try {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                try {
                    chatService.handleTextFrame(roomId, this, frame.readText())
                } catch (e: Exception) {
                    println("WS chat frame error: ${e.message}")
                }
            }
        } catch (e: Exception) {
            println("WS error: ${e.localizedMessage}")
        } finally {
            ctx.wsViewerUserId.remove(this)
            sessionSet.remove(this)
            if (sessionSet.isEmpty()) ctx.roomConnections.remove(roomId)
        }
    }
}
