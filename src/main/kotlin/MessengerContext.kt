package com.example

import io.ktor.server.websocket.DefaultWebSocketServerSession
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Общее состояние мессенджера для HTTP-маршрутов и WebSocket: сервис перевода и активные сессии по комнатам.
 *
 * @property translationService LibreTranslate или заглушка — используется при отдаче истории и в WS.
 * @property roomConnections для каждой комнаты — множество открытых WebSocket (рассылка новых сообщений).
 * @property wsViewerUserId сопоставление сокета с userId из query (чтобы переводить текст под язык каждого клиента).
 */
class MessengerContext(
    val translationService: TranslationService,
    val roomConnections: ConcurrentHashMap<String, MutableSet<DefaultWebSocketServerSession>> =
        ConcurrentHashMap(),
    val wsViewerUserId: ConcurrentHashMap<DefaultWebSocketServerSession, String> = ConcurrentHashMap(),
) {
    /** Потокобезопасное множество сокетов для комнаты (Ktor держит сессии на разных потоках). */
    fun sessionSetForRoom(roomId: String): MutableSet<DefaultWebSocketServerSession> =
        roomConnections.getOrPut(roomId) { Collections.synchronizedSet(mutableSetOf()) }
}
