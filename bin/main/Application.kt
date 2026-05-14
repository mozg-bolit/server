package com.example

import io.ktor.server.engine.*
import io.ktor.server.application.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.response.respondText
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq

/** Точка входа JVM: запускает Netty с модулем [Application.module] на `0.0.0.0:8080`. */
fun main() {
    embeddedServer(Netty, port = 8080, host = "0.0.0.0", module = Application::module).start(wait = true)
}

/** Настраивает плагины Ktor, SQLite и все HTTP/WebSocket маршруты мессенджера. */
fun Application.module() {
    DatabaseFactory.init()
    install(ContentNegotiation) { json() }
    install(WebSockets) { contentConverter = KotlinxWebsocketSerializationConverter(Json) }

    val libreUrl = LibreTranslateConfig.baseUrl()
    println("LibreTranslate: endpoint $libreUrl/translate (override with LIBRETRANSLATE_URL)")
    val translationService: TranslationService = LibreTranslateTranslationService(libreUrl)

    val roomConnections = ConcurrentHashMap<String, MutableSet<DefaultWebSocketServerSession>>()
    val wsViewerUserId = ConcurrentHashMap<DefaultWebSocketServerSession, String>()

    adminRoutes()

    routing {
        get("/") { call.respondText("Messenger server running (LibreTranslate at $libreUrl)") }

        // --- AUTH ---
        post("/register") {
            val req = call.receive<AuthRequest>()
            val exists = DatabaseFactory.dbQuery {
                UsersTable.selectAll().where { UsersTable.username eq req.username }.any()
            }
            if (exists) call.respond(HttpStatusCode.Conflict, AuthResponse(false, message = "Пользователь уже существует"))
            else {
                val newId = UUID.randomUUID().toString()
                val raw = LanguageCodes.normalizeUserTargetLanguage(req.targetLanguage)
                val nativeLang = if (raw == "none") "English" else raw
                DatabaseFactory.dbQuery {
                    UsersTable.insert {
                        it[id] = newId
                        it[username] = req.username
                        it[password] = req.password
                        it[targetLanguage] = nativeLang
                    }
                    UserSettingsTable.insert {
                        it[userId] = newId; it[targetLanguage] = nativeLang
                    }
                }
                call.respond(AuthResponse(success = true, userId = newId, username = req.username))
            }
        }

        post("/login") {
            val req = call.receive<AuthRequest>()
            val user = DatabaseFactory.dbQuery {
                UsersTable.selectAll().where {
                    (UsersTable.username eq req.username) and (UsersTable.password eq req.password)
                }.singleOrNull()
            }
            if (user != null) {
                call.respond(
                    AuthResponse(
                        success = true,
                        userId = user[UsersTable.id],
                        username = user[UsersTable.username],
                    ),
                )
            }
            else call.respond(HttpStatusCode.Unauthorized, AuthResponse(false, message = "Неверный логин или пароль"))
        }

        post("/private-chat") {
            val req = call.receive<CreatePrivateChatRequest>()
            val u1 = req.userId.trim()
            val u2 = req.participantId.trim()
            if (u1.isEmpty() || u2.isEmpty() || u1 == u2) {
                return@post call.respond(HttpStatusCode.BadRequest)
            }
            val existingRoomId =
                DatabaseFactory.dbQuery {
                    val rooms1 =
                        ParticipantsTable.selectAll().where { ParticipantsTable.userId eq u1 }
                            .map { it[ParticipantsTable.roomId] }.toSet()
                    val rooms2 =
                        ParticipantsTable.selectAll().where { ParticipantsTable.userId eq u2 }
                            .map { it[ParticipantsTable.roomId] }.toSet()
                    val both = rooms1 intersect rooms2
                    for (rid in both) {
                        val r = RoomsTable.selectAll().where { RoomsTable.id eq rid }.singleOrNull() ?: continue
                        if (r[RoomsTable.type] != "private") continue
                        val cnt = ParticipantsTable.selectAll().where { ParticipantsTable.roomId eq rid }.count()
                        if (cnt == 2L) return@dbQuery rid
                    }
                    null
                }
            if (existingRoomId != null) {
                val room = roomAsSeenByViewer(existingRoomId, u1) ?: return@post call.respond(HttpStatusCode.NotFound)
                call.respond(room)
                return@post
            }
            val newRoomId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            DatabaseFactory.dbQuery {
                RoomsTable.insert {
                    it[id] = newRoomId
                    it[name] = "private"
                    it[type] = "private"
                    it[targetLanguage] = "English"
                    it[createdAt] = now
                }
                ParticipantsTable.insert {
                    it[ParticipantsTable.roomId] = newRoomId
                    it[ParticipantsTable.userId] = u1
                }
                ParticipantsTable.insert {
                    it[ParticipantsTable.roomId] = newRoomId
                    it[ParticipantsTable.userId] = u2
                }
            }
            val room = roomAsSeenByViewer(newRoomId, u1) ?: return@post call.respond(HttpStatusCode.InternalServerError)
            call.respond(room)
        }

        // --- ROOMS ---
        get("/rooms") {
            val userId = call.request.queryParameters["userId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val rooms = DatabaseFactory.dbQuery {
                val rows = (ParticipantsTable innerJoin RoomsTable)
                    .selectAll().where { ParticipantsTable.userId eq userId }.toList()
                rows.map { row ->
                    val rid = row[RoomsTable.id]
                    val rname = row[RoomsTable.name]
                    val rtype = row[RoomsTable.type]
                    val rlang = row[RoomsTable.targetLanguage]

                    if (rtype != "private") {
                        Room(id = rid, name = rname, type = rtype, targetLanguage = rlang)
                    } else {
                        val otherId = ParticipantsTable
                            .selectAll().where {
                                (ParticipantsTable.roomId eq rid) and (ParticipantsTable.userId neq userId)
                            }.map { it[ParticipantsTable.userId] }.singleOrNull()

                        val title = otherId?.let { oid ->
                            UsersTable.selectAll().where { UsersTable.id eq oid }
                                .singleOrNull()
                                ?.get(UsersTable.username)
                        } ?: rname
                        Room(id = rid, name = title, type = rtype, targetLanguage = rlang)
                    }
                }
            }
            call.respond(rooms)
        }

        post("/rooms") {
            val req = call.receive<CreateRoomRequest>()
            val roomId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            DatabaseFactory.dbQuery {
                RoomsTable.insert {
                    it[id] = roomId; it[name] = req.name; it[type] = "group"; it[targetLanguage] = "English"; it[createdAt] = now
                }
                ParticipantsTable.insert {
                    it[this.roomId] = roomId; it[this.userId] = req.userId
                }
            }
            call.respond(Room(roomId, req.name, "group", "English"))
        }

        get("/rooms/{roomId}") {
            val roomId = call.parameters["roomId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val userId = call.request.queryParameters["userId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val allowed =
                DatabaseFactory.dbQuery {
                    ParticipantsTable.selectAll()
                        .where { (ParticipantsTable.roomId eq roomId) and (ParticipantsTable.userId eq userId) }
                        .any()
                }
            if (!allowed) return@get call.respond(HttpStatusCode.Forbidden)
            val room = roomAsSeenByViewer(roomId, userId) ?: return@get call.respond(HttpStatusCode.NotFound)
            call.respond(room)
        }

        put("/rooms/{roomId}/language") {
            val roomId = call.parameters["roomId"] ?: return@put call.respond(HttpStatusCode.BadRequest)
            val req = call.receive<UpdateLanguageRequest>()
            val updated =
                DatabaseFactory.dbQuery {
                    RoomsTable.update({ RoomsTable.id eq roomId }) {
                        it[targetLanguage] = req.targetLanguage
                    }
                }
            if (updated > 0) call.respond(HttpStatusCode.OK) else call.respond(HttpStatusCode.NotFound)
        }

        delete("/rooms/{roomId}/leave") {
            val roomId = call.parameters["roomId"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
            val userId = call.request.queryParameters["userId"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
            DatabaseFactory.dbQuery {
                ParticipantsTable.deleteWhere {
                    (ParticipantsTable.roomId eq roomId) and (ParticipantsTable.userId eq userId)
                }
                val remaining =
                    ParticipantsTable.selectAll().where { ParticipantsTable.roomId eq roomId }.toList().size
                if (remaining == 0) {
                    MessageTranslationsTable.deleteWhere { MessageTranslationsTable.roomId eq roomId }
                    MessagesTable.deleteWhere { MessagesTable.roomId eq roomId }
                    DeletedMessagesTable.deleteWhere { DeletedMessagesTable.roomId eq roomId }
                    RoomsTable.deleteWhere { RoomsTable.id eq roomId }
                }
            }
            call.respond(HttpStatusCode.OK)
        }

        // --- CHAT AND MESSAGES ---
        get("/rooms/{roomId}/messages") {
            val roomId = call.parameters["roomId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val viewerId = call.request.queryParameters["userId"]?.trim()?.takeIf { it.isNotEmpty() }
            val omitImageData = call.request.queryParameters["omitImageData"]?.equals("true", ignoreCase = true) == true
            val rows =
                DatabaseFactory.dbQuery {
                    MessagesTable.selectAll().where { MessagesTable.roomId eq roomId }
                        .orderBy(MessagesTable.timestamp)
                        .toList()
                }
            val meta = loadSenderMetaMap(rows.map { it[MessagesTable.senderId] })
            val roomLang = roomTargetLanguage(roomId)
            val viewerLang = viewerId?.let { userDisplayLanguage(it) } ?: roomLang
            val messages = mutableListOf<ChatMessage>()
            for (row in rows) {
                val sid = row[MessagesTable.senderId].trim()
                val rawSid = row[MessagesTable.senderId]
                val (n, senderNative) = meta[rawSid] ?: ("User" to "English")
                val orig = row[MessagesTable.originalText]
                val imageMime = row[MessagesTable.imageMime]
                val imageData = row[MessagesTable.imageData]
                val msgId = row[MessagesTable.id]
                val trans =
                    try {
                        getOrComputeTranslation(
                            translationService,
                            messageId = msgId,
                            roomId = roomId,
                            sourceText = orig,
                            senderNativeLang = senderNative,
                            viewerLang = viewerLang,
                        )
                    } catch (e: Exception) {
                        println("GET messages translation: ${e.message}")
                        null
                    }
                messages.add(
                    ChatMessage(
                        id = msgId,
                        roomId = row[MessagesTable.roomId],
                        senderId = sid,
                        originalText = orig,
                        translatedText = trans,
                        timestamp = row[MessagesTable.timestamp],
                        edited = row[MessagesTable.edited] != 0,
                        editedAt = row[MessagesTable.editedAt],
                        senderUsername = n,
                        senderTargetLanguage = senderNative,
                        imageMimeType = imageMime,
                        imageBase64 = if (omitImageData) null else imageData,
                    ),
                )
            }
            call.respond(messages)
        }

        get("/rooms/{roomId}/participants") {
            val roomId = call.parameters["roomId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val userId = call.request.queryParameters["userId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val allowed =
                DatabaseFactory.dbQuery {
                    ParticipantsTable.selectAll()
                        .where { (ParticipantsTable.roomId eq roomId) and (ParticipantsTable.userId eq userId) }
                        .any()
                }
            if (!allowed) return@get call.respond(HttpStatusCode.Forbidden)
            val list =
                DatabaseFactory.dbQuery {
                    val rows =
                        (ParticipantsTable innerJoin UsersTable).selectAll()
                            .where { ParticipantsTable.roomId eq roomId }
                            .toList()
                    rows.map { r ->
                        val uid = r[ParticipantsTable.userId]
                        val lang = LanguageCodes.normalizeUserTargetLanguage(r[UsersTable.targetLanguage])
                        ParticipantInfo(uid, r[UsersTable.username], lang)
                    }
                }
            call.respond(list)
        }

        put("/rooms/{roomId}/messages/{messageId}") {
            val roomId = call.parameters["roomId"] ?: return@put call.respond(HttpStatusCode.BadRequest)
            val messageId = call.parameters["messageId"] ?: return@put call.respond(HttpStatusCode.BadRequest)
            val editorId = call.request.queryParameters["userId"] ?: return@put call.respond(HttpStatusCode.BadRequest)
            val req = call.receive<EditMessageRequest>()

            val editorTargetLang = userDisplayLanguage(editorId.trim())

            val editOutcome =
                DatabaseFactory.dbQuery {
                    val msgRow =
                        MessagesTable.selectAll()
                            .where { (MessagesTable.id eq messageId) and (MessagesTable.roomId eq roomId) }
                            .singleOrNull() ?: return@dbQuery "missing"

                    if (msgRow[MessagesTable.senderId].trim() != editorId.trim()) return@dbQuery "forbidden"

                    val authorId = msgRow[MessagesTable.senderId].trim()
                    val u = UsersTable.selectAll().where { UsersTable.id eq authorId }.singleOrNull()
                    val sName = u?.get(UsersTable.username) ?: "User"
                    val authorNative =
                        u?.get(UsersTable.targetLanguage)?.let { LanguageCodes.normalizeUserTargetLanguage(it) }
                            ?: "English"

                    val now = System.currentTimeMillis()
                    MessagesTable.update({ (MessagesTable.id eq messageId) and (MessagesTable.roomId eq roomId) }) {
                        it[originalText] = req.text
                        it[translatedText] = null
                        it[edited] = 1
                        it[editedAt] = now
                    }

                    EditMessageContext(
                        timestamp = msgRow[MessagesTable.timestamp],
                        authorId = authorId,
                        senderUsername = sName,
                        senderNative = authorNative,
                        imageMime = msgRow[MessagesTable.imageMime],
                        imageData = msgRow[MessagesTable.imageData],
                        editedAt = now,
                    )
                }

            when (editOutcome) {
                "missing" -> call.respond(HttpStatusCode.NotFound)
                "forbidden" -> call.respond(HttpStatusCode.Forbidden)
                is EditMessageContext -> {
                    deleteTranslationsForMessage(messageId)
                    val newTranslation =
                        getOrComputeTranslation(
                            translationService,
                            messageId = messageId,
                            roomId = roomId,
                            sourceText = req.text.trim(),
                            senderNativeLang = editOutcome.senderNative,
                            viewerLang = editorTargetLang,
                        )
                    call.respond(
                        ChatMessage(
                            id = messageId,
                            roomId = roomId,
                            senderId = editOutcome.authorId,
                            originalText = req.text,
                            translatedText = newTranslation,
                            timestamp = editOutcome.timestamp,
                            edited = true,
                            editedAt = editOutcome.editedAt,
                            senderUsername = editOutcome.senderUsername,
                            senderTargetLanguage = editOutcome.senderNative,
                            imageMimeType = editOutcome.imageMime,
                            imageBase64 = editOutcome.imageData,
                        ),
                    )
                }
            }
        }

        delete("/rooms/{roomId}/messages/{messageId}") {
            val roomId = call.parameters["roomId"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
            val messageId = call.parameters["messageId"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
            val userId = call.request.queryParameters["userId"] ?: return@delete call.respond(HttpStatusCode.BadRequest)

            val outcome =
                DatabaseFactory.dbQuery {
                    val msgRow =
                        MessagesTable.selectAll()
                            .where { (MessagesTable.id eq messageId) and (MessagesTable.roomId eq roomId) }
                            .singleOrNull() ?: return@dbQuery "missing"
                    if (msgRow[MessagesTable.senderId] != userId) return@dbQuery "forbidden"
                    MessageTranslationsTable.deleteWhere { MessageTranslationsTable.messageId eq messageId }
                    val now = System.currentTimeMillis()
                    DeletedMessagesTable.insert {
                        it[DeletedMessagesTable.id] = msgRow[MessagesTable.id]
                        it[DeletedMessagesTable.roomId] = msgRow[MessagesTable.roomId]
                        it[DeletedMessagesTable.senderId] = msgRow[MessagesTable.senderId]
                        it[DeletedMessagesTable.originalText] = msgRow[MessagesTable.originalText]
                        it[DeletedMessagesTable.translatedText] = msgRow[MessagesTable.translatedText]
                        it[DeletedMessagesTable.timestamp] = msgRow[MessagesTable.timestamp]
                        it[DeletedMessagesTable.edited] = msgRow[MessagesTable.edited]
                        it[DeletedMessagesTable.editedAt] = msgRow[MessagesTable.editedAt]
                        it[DeletedMessagesTable.imageMime] = msgRow[MessagesTable.imageMime]
                        it[DeletedMessagesTable.imageData] = msgRow[MessagesTable.imageData]
                        it[DeletedMessagesTable.deletedAt] = now
                        it[DeletedMessagesTable.deletedBy] = userId
                    }
                    MessagesTable.deleteWhere { (MessagesTable.id eq messageId) and (MessagesTable.roomId eq roomId) }
                    "ok"
                }

            when (outcome) {
                "missing" -> call.respond(HttpStatusCode.NotFound)
                "forbidden" -> call.respond(HttpStatusCode.Forbidden)
                else -> call.respond(HttpStatusCode.OK)
            }
        }

        webSocket("/chat/{roomId}") {
            val roomId = call.parameters["roomId"]!!
            val handshakeViewerId = call.request.queryParameters["userId"]?.trim()?.takeIf { it.isNotEmpty() }
            val sessionSet = roomConnections.getOrPut(roomId) { Collections.synchronizedSet(mutableSetOf()) }
            sessionSet.add(this)
            if (handshakeViewerId != null) {
                wsViewerUserId[this] = handshakeViewerId
            }
            try {
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    try {
                        val raw = frame.readText()
                        val req = Json.decodeFromString<SendMessageRequest>(raw)
                        val senderId = req.senderId.trim()
                        val imageMime = req.imageMimeType?.trim()?.takeIf { it.isNotEmpty() }
                        val imageB64 = req.imageBase64?.trim()?.takeIf { it.isNotEmpty() }
                        if (imageB64 != null && imageB64.length > 1_200_000) {
                            println("WS: image too large")
                            continue
                        }
                        val hasText = req.text.trim().isNotEmpty()
                        if (!hasText && imageB64 == null) continue

                        val roomLang = roomTargetLanguage(roomId)
                        val msgId = UUID.randomUUID().toString()
                        val time = System.currentTimeMillis()

                        DatabaseFactory.dbQuery {
                            MessagesTable.insert {
                                it[MessagesTable.id] = msgId
                                it[MessagesTable.roomId] = roomId
                                it[MessagesTable.senderId] = senderId
                                it[MessagesTable.originalText] = req.text
                                it[MessagesTable.translatedText] = null
                                it[MessagesTable.timestamp] = time
                                it[MessagesTable.edited] = 0
                                it[MessagesTable.editedAt] = null
                                it[MessagesTable.imageMime] = imageMime
                                it[MessagesTable.imageData] = imageB64
                            }
                        }

                        val (sName, sLang) = loadSenderMetaMap(listOf(senderId))[senderId] ?: ("User" to "English")

                        val snapshot = synchronized(sessionSet) { sessionSet.toList() }
                        for (sess in snapshot) {
                            val viewerIdForSession = wsViewerUserId[sess]
                            val targetLang =
                                if (viewerIdForSession != null) {
                                    userDisplayLanguage(viewerIdForSession)
                                } else {
                                    roomLang
                                }
                            val translation =
                                try {
                                    if (!targetLang.equals("none", ignoreCase = true) && hasText) {
                                        getOrComputeTranslation(
                                            translationService,
                                            messageId = msgId,
                                            roomId = roomId,
                                            sourceText = req.text.trim(),
                                            senderNativeLang = sLang,
                                            viewerLang = targetLang,
                                        )
                                    } else {
                                        null
                                    }
                                } catch (e: Exception) {
                                    println("WS translation error: ${e.message}")
                                    null
                                }
                            val newMsg =
                                ChatMessage(
                                    id = msgId,
                                    roomId = roomId,
                                    senderId = senderId,
                                    originalText = req.text,
                                    translatedText = translation,
                                    timestamp = time,
                                    edited = false,
                                    editedAt = null,
                                    senderUsername = sName,
                                    senderTargetLanguage = sLang,
                                    imageMimeType = imageMime,
                                    imageBase64 = imageB64,
                                )
                            sess.send(Frame.Text(Json.encodeToString(newMsg)))
                        }
                    } catch (e: Exception) {
                        println("WS chat frame error: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                println("WS error: ${e.localizedMessage}")
            } finally {
                wsViewerUserId.remove(this)
                sessionSet.remove(this)
                if (sessionSet.isEmpty()) roomConnections.remove(roomId)
            }
        }

        // Вспомогательные GET запросы
        get("/users") {
            val query = call.request.queryParameters["query"] ?: ""
            val users = DatabaseFactory.dbQuery {
                if (query.isBlank()) {
                    UsersTable.selectAll().map { UserInfo(it[UsersTable.id], it[UsersTable.username]) }
                } else {
                    UsersTable.selectAll().where { UsersTable.username like "%$query%" }
                        .map { UserInfo(it[UsersTable.id], it[UsersTable.username]) }
                }
            }
            call.respond(users)
        }

        get("/users/me") {
            val userId =
                call.request.queryParameters["userId"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@get call.respond(HttpStatusCode.BadRequest)
            val info =
                DatabaseFactory.dbQuery {
                    UsersTable.selectAll().where { UsersTable.id eq userId }.singleOrNull()
                        ?.let { UserInfo(it[UsersTable.id], it[UsersTable.username]) }
                } ?: return@get call.respond(HttpStatusCode.NotFound)
            call.respond(info)
        }

        put("/profile") {
            val req = call.receive<UpdateProfileRequest>()
            val uid = req.userId.trim()
            if (uid.isEmpty()) {
                return@put call.respond(HttpStatusCode.BadRequest, ProfileUpdateResponse(false, "Пустой userId"))
            }

            val outcome =
                DatabaseFactory.dbQuery {
                    val row =
                        UsersTable.selectAll().where { UsersTable.id eq uid }.singleOrNull()
                            ?: return@dbQuery ProfileOutcome("not_found", null)

                    val newPass = req.newPassword?.trim()?.takeIf { it.isNotEmpty() }
                    if (newPass != null) {
                        val current = req.currentPassword?.trim() ?: ""
                        if (current != row[UsersTable.password]) {
                            return@dbQuery ProfileOutcome("wrong_password", null)
                        }
                    }

                    val newName = req.newUsername?.trim()?.takeIf { it.isNotEmpty() }
                    if (newName != null) {
                        val taken =
                            UsersTable.selectAll().where {
                                (UsersTable.username eq newName) and (UsersTable.id neq uid)
                            }.any()
                        if (taken) return@dbQuery ProfileOutcome("username_taken", null)
                        UsersTable.update({ UsersTable.id eq uid }) { it[username] = newName }
                    }

                    if (newPass != null) {
                        UsersTable.update({ UsersTable.id eq uid }) { it[password] = newPass }
                    }

                    if (newName == null && newPass == null) {
                        return@dbQuery ProfileOutcome("no_changes", null)
                    }

                    val uname =
                        UsersTable.selectAll().where { UsersTable.id eq uid }.single()[UsersTable.username]
                    ProfileOutcome("ok", uname)
                }

            when (outcome.code) {
                "not_found" -> call.respond(HttpStatusCode.NotFound, ProfileUpdateResponse(false, "Пользователь не найден"))
                "username_taken" -> call.respond(HttpStatusCode.Conflict, ProfileUpdateResponse(false, "Имя уже занято"))
                "wrong_password" -> call.respond(HttpStatusCode.BadRequest, ProfileUpdateResponse(false, "Неверный текущий пароль"))
                "no_changes" -> call.respond(HttpStatusCode.BadRequest, ProfileUpdateResponse(false, "Укажите новое имя или пароль"))
                else -> call.respond(ProfileUpdateResponse(success = true, username = outcome.username))
            }
        }

        get("/settings") {
            val userId = call.request.queryParameters["userId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val settings = DatabaseFactory.dbQuery {
                UserSettingsTable.selectAll().where { UserSettingsTable.userId eq userId }.singleOrNull()
                    ?.let { UserSettings(it[UserSettingsTable.userId], it[UserSettingsTable.targetLanguage]) }
                    ?: UserSettings(userId, "English")
            }
            call.respond(settings)
        }

        post("/settings") {
            val req = call.receive<UserSettings>()
            val normalized = LanguageCodes.normalizeUserTargetLanguage(req.targetLanguage)
            DatabaseFactory.dbQuery {
                val exists = UserSettingsTable.selectAll().where { UserSettingsTable.userId eq req.userId }.any()
                if (exists) {
                    UserSettingsTable.update({ UserSettingsTable.userId eq req.userId }) {
                        it[targetLanguage] = normalized
                    }
                } else {
                    UserSettingsTable.insert {
                        it[userId] = req.userId
                        it[targetLanguage] = normalized
                    }
                }
                UsersTable.update({ UsersTable.id eq req.userId }) {
                    it[UsersTable.targetLanguage] = normalized
                }
            }
            call.respond(HttpStatusCode.OK)
        }
    }
}

/** Контекст после успешного UPDATE текста сообщения (дальше — кэш переводов и ответ клиенту). */
private data class EditMessageContext(
    val timestamp: Long,
    val authorId: String,
    val senderUsername: String,
    val senderNative: String,
    val imageMime: String?,
    val imageData: String?,
    val editedAt: Long,
)

/** Удаляет закэшированные переводы сообщения (после правки или удаления). */
private suspend fun deleteTranslationsForMessage(messageId: String) {
    DatabaseFactory.dbQuery {
        MessageTranslationsTable.deleteWhere { MessageTranslationsTable.messageId eq messageId }
    }
}

/**
 * Возвращает перевод для пары (сообщение, язык читателя): из SQLite или через [TranslationService], затем сохраняет.
 */
private suspend fun getOrComputeTranslation(
    translationService: TranslationService,
    messageId: String,
    roomId: String,
    sourceText: String,
    senderNativeLang: String,
    viewerLang: String,
): String? {
    val vNorm = LanguageCodes.normalizeUserTargetLanguage(viewerLang)
    if (vNorm.equals("none", ignoreCase = true)) return null
    val trimmed = sourceText.trim()
    if (trimmed.isEmpty()) return null
    val sNorm = LanguageCodes.normalizeUserTargetLanguage(senderNativeLang)
    if (sNorm.equals(vNorm, ignoreCase = true)) return null

    val cached =
        DatabaseFactory.dbQuery {
            MessageTranslationsTable.selectAll()
                .where {
                    (MessageTranslationsTable.messageId eq messageId) and (MessageTranslationsTable.viewerLang eq vNorm)
                }
                .singleOrNull()
                ?.get(MessageTranslationsTable.body)
        }
    if (cached != null) return cached

    val computed =
        try {
            translationService.translate(trimmed, sNorm, vNorm)
        } catch (e: Exception) {
            println("getOrComputeTranslation: ${e.message}")
            null
        }
    if (computed.isNullOrBlank()) return null

    DatabaseFactory.dbQuery {
        MessageTranslationsTable.deleteWhere {
            (MessageTranslationsTable.messageId eq messageId) and (MessageTranslationsTable.viewerLang eq vNorm)
        }
        MessageTranslationsTable.insert {
            it[MessageTranslationsTable.messageId] = messageId
            it[MessageTranslationsTable.roomId] = roomId
            it[MessageTranslationsTable.viewerLang] = vNorm
            it[MessageTranslationsTable.body] = computed
        }
    }
    return computed
}

/** Родной язык читателя: сначала [UsersTable], иначе [UserSettingsTable]. */
private suspend fun userDisplayLanguage(userId: String): String =
    DatabaseFactory.dbQuery {
        UsersTable.selectAll().where { UsersTable.id eq userId }.singleOrNull()?.get(UsersTable.targetLanguage)?.let {
            LanguageCodes.normalizeUserTargetLanguage(it)
        }
            ?: UserSettingsTable.selectAll().where { UserSettingsTable.userId eq userId }.singleOrNull()
                ?.get(UserSettingsTable.targetLanguage)?.let { LanguageCodes.normalizeUserTargetLanguage(it) }
            ?: "English"
    }

/** Язык комнаты из [RoomsTable] (резервный вариант, если у WebSocket нет userId). */
private suspend fun roomTargetLanguage(roomId: String): String =
    DatabaseFactory.dbQuery {
        RoomsTable.selectAll().where { RoomsTable.id eq roomId }.singleOrNull()?.get(RoomsTable.targetLanguage) ?: "English"
    }

/** Имя и родной язык отправителя из [UsersTable] (язык — для направления перевода). */
private suspend fun loadSenderMetaMap(ids: Collection<String>): Map<String, Pair<String, String>> {
    if (ids.isEmpty()) return emptyMap()
    return DatabaseFactory.dbQuery {
        val idList = ids.distinct().toList()
        idList.associateWith { id ->
            val row = UsersTable.selectAll().where { UsersTable.id eq id }.singleOrNull()
            val name = row?.get(UsersTable.username) ?: "User"
            val lang =
                row?.get(UsersTable.targetLanguage)?.let { LanguageCodes.normalizeUserTargetLanguage(it) }
                    ?: UserSettingsTable.selectAll().where { UserSettingsTable.userId eq id }.singleOrNull()
                        ?.get(UserSettingsTable.targetLanguage)?.let { LanguageCodes.normalizeUserTargetLanguage(it) }
                    ?: "English"
            name to lang
        }
    }
}

/** Для приватного чата подменяет имя комнаты на логин собеседника. */
private suspend fun roomAsSeenByViewer(roomId: String, viewerUserId: String?): Room? =
    DatabaseFactory.dbQuery {
        val row = RoomsTable.selectAll().where { RoomsTable.id eq roomId }.singleOrNull() ?: return@dbQuery null
        val rname = row[RoomsTable.name]
        val rtype = row[RoomsTable.type]
        val rlang = row[RoomsTable.targetLanguage]
        if (rtype != "private" || viewerUserId == null) {
            Room(roomId, rname, rtype, rlang)
        } else {
            val otherId = ParticipantsTable.selectAll()
                .where { (ParticipantsTable.roomId eq roomId) and (ParticipantsTable.userId neq viewerUserId) }
                .map { it[ParticipantsTable.userId] }
                .singleOrNull()

            val title = otherId?.let { oid ->
                UsersTable.selectAll().where { UsersTable.id eq oid }
                    .singleOrNull()
                    ?.get(UsersTable.username)
            } ?: rname
            Room(roomId, title, rtype, rlang)
        }
    }

/** Внутренний результат обновления профиля внутри транзакции БД. */
private data class ProfileOutcome(val code: String, val username: String?)