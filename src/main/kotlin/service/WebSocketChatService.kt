package com.example.service

import com.example.ChatMessage
import com.example.DatabaseFactory
import com.example.MessagesTable
import com.example.MessengerContext
import com.example.SendMessageRequest
import com.example.TranslationService
import com.example.getOrComputeTranslation
import com.example.isRoomParticipant
import com.example.loadSenderMetaMap
import com.example.roomParticipantUserIds
import com.example.userDisplayLanguage
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.Frame
import kotlinx.serialization.encodeToString

import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.insert
import java.util.UUID

/**
 * Обработка входящих WS-сообщений: строгая привязка отправителя к `userId` из handshake (query),
 * запись в БД с [MessagesTable.sourceLanguage], предрасчёт переводов для **каждого** участника комнаты
 * (сохранение в [com.example.RecipientMessageTranslationsTable]) и рассылка персонализированного [ChatMessage] в каждый сокет.
 *
 * **Причина бага «пишу от чужого имени» на стороне сервера:** если бы доверяли только полю JSON `senderId`,
 * клиент с устаревшим состоянием мог бы подставить чужой id. Здесь `senderId` из тела **игнорируется** для записи в БД:
 * используется только `socketUserId`, согласованный с query при подключении.
 */
class WebSocketChatService(
    private val ctx: MessengerContext,
    private val translationService: TranslationService,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun handleTextFrame(
        roomId: String,
        @Suppress("UNUSED_PARAMETER") socketSession: DefaultWebSocketServerSession,
        rawText: String,
    ) {
        val socketUserId =
            ctx.wsViewerUserId[socketSession]?.trim()?.takeIf { it.isNotEmpty() } ?: run {
                println("WS: отклонён кадр — нет userId в query при подключении")
                return
            }

        val req = json.decodeFromString<SendMessageRequest>(rawText)
        if (req.senderId.trim() != socketUserId) {
            println("WS: senderId в JSON не совпадает с сессией (устаревший клиент?) socket=$socketUserId json=${req.senderId}")
            return
        }

        if (!isRoomParticipant(roomId, socketUserId)) {
            println("WS: пользователь не участник комнаты")
            return
        }

        val imageMime = req.imageMimeType?.trim()?.takeIf { it.isNotEmpty() }
        val imageB64 = req.imageBase64?.trim()?.takeIf { it.isNotEmpty() }
        if (imageB64 != null && imageB64.length > 1_200_000) {
            println("WS: image too large")
            return
        }
        val hasText = req.text.trim().isNotEmpty()
        if (!hasText && imageB64 == null) return

        val msgId = UUID.randomUUID().toString()
        val time = System.currentTimeMillis()
        val (sName, sLang) = loadSenderMetaMap(listOf(socketUserId))[socketUserId] ?: ("User" to "English")

        DatabaseFactory.dbQuery {
            MessagesTable.insert {
                it[MessagesTable.id] = msgId
                it[MessagesTable.roomId] = roomId
                it[MessagesTable.senderId] = socketUserId
                it[MessagesTable.originalText] = req.text
                it[MessagesTable.translatedText] = null
                it[MessagesTable.sourceLanguage] = sLang
                it[MessagesTable.timestamp] = time
                it[MessagesTable.edited] = 0
                it[MessagesTable.editedAt] = null
                it[MessagesTable.imageMime] = imageMime
                it[MessagesTable.imageData] = imageB64
            }
        }

        val participantIds = roomParticipantUserIds(roomId)
        val recipientLangs = mutableMapOf<String, String>()
        for (uid in participantIds) {
            recipientLangs[uid] = userDisplayLanguage(uid)
        }
        val translations = mutableMapOf<String, String?>()
        for (uid in participantIds) {
            val t =
                try {
                    if (!hasText) null
                    else {
                        getOrComputeTranslation(
                            translationService,
                            messageId = msgId,
                            roomId = roomId,
                            sourceText = req.text.trim(),
                            sourceLanguage = sLang,
                            recipientUserId = uid,
                            recipientTargetLanguage = recipientLangs[uid] ?: "English",
                        )
                    }
                } catch (e: Exception) {
                    println("WS translation participant $uid: ${e.message}")
                    null
                }
            translations[uid] = t
        }

        val sessionSet = ctx.roomConnections[roomId] ?: return
        val snapshot = synchronized(sessionSet) { sessionSet.toList() }
        for (sess in snapshot) {
            val viewerId = ctx.wsViewerUserId[sess]?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val targetLang = recipientLangs[viewerId] ?: userDisplayLanguage(viewerId)
            val personalized =
                ChatMessage(
                    id = msgId,
                    roomId = roomId,
                    senderId = socketUserId,
                    originalText = req.text,
                    translatedText = translations[viewerId],
                    timestamp = time,
                    edited = false,
                    editedAt = null,
                    senderUsername = sName,
                    senderTargetLanguage = sLang,
                    sourceLanguage = sLang,
                    targetLanguage = targetLang,
                    imageMimeType = imageMime,
                    imageBase64 = imageB64,
                )
            try {
                sess.send(Frame.Text(json.encodeToString(personalized)))
            } catch (e: Exception) {
                println("WS send to $viewerId: ${e.message}")
            }
        }
    }
}
