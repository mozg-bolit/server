package com.example

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.innerJoin
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import org.jetbrains.exposed.sql.*
import java.util.UUID

/**
 * Комнаты, участники, приглашение/исключение из группы, история сообщений и правки.
 *
 * Приглашение и kick работают **только для групп** (`type = group`), чтобы приватные диалоги оставались стабильными.
 */
fun Route.configureRoomAndMessageRoutes(ctx: MessengerContext) {
    val translationService = ctx.translationService

    get("/rooms") {
        val userId = call.request.queryParameters["userId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val rooms =
            DatabaseFactory.dbQuery {
                val rows =
                    (ParticipantsTable innerJoin RoomsTable)
                        .selectAll().where { ParticipantsTable.userId eq userId }.toList()
                rows.map { row ->
                    val rid = row[RoomsTable.id]
                    val rname = row[RoomsTable.name]
                    val rtype = row[RoomsTable.type]
                    val rlang = row[RoomsTable.targetLanguage]

                    if (rtype != "private") {
                        Room(id = rid, name = rname, type = rtype, targetLanguage = rlang)
                    } else {
                        val otherId =
                            ParticipantsTable
                                .selectAll().where {
                                    (ParticipantsTable.roomId eq rid) and (ParticipantsTable.userId neq userId)
                                }.map { it[ParticipantsTable.userId] }.singleOrNull()

                        val title =
                            otherId?.let { oid ->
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
                it[id] = roomId
                it[name] = req.name
                it[type] = "group"
                it[targetLanguage] = "English"
                it[createdAt] = now
            }
            ParticipantsTable.insert {
                it[this.roomId] = roomId
                it[this.userId] = req.userId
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
                RecipientMessageTranslationsTable.deleteWhere { RecipientMessageTranslationsTable.roomId eq roomId }
                MessagesTable.deleteWhere { MessagesTable.roomId eq roomId }
                DeletedMessagesTable.deleteWhere { DeletedMessagesTable.roomId eq roomId }
                RoomsTable.deleteWhere { RoomsTable.id eq roomId }
            }
        }
        call.respond(HttpStatusCode.OK)
    }

    get("/rooms/{roomId}/messages") {
        val roomId = call.parameters["roomId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val viewerId =
            call.request.queryParameters["userId"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@get call.respond(HttpStatusCode.BadRequest)
        val omitImageData = call.request.queryParameters["omitImageData"]?.equals("true", ignoreCase = true) == true
        val rows =
            DatabaseFactory.dbQuery {
                MessagesTable.selectAll().where { MessagesTable.roomId eq roomId }
                    .orderBy(MessagesTable.timestamp)
                    .toList()
            }
        val meta = loadSenderMetaMap(rows.map { it[MessagesTable.senderId] })
        val viewerTargetLang = userDisplayLanguage(viewerId)
        val messages = mutableListOf<ChatMessage>()
        for (row in rows) {
            val sid = row[MessagesTable.senderId].trim()
            val rawSid = row[MessagesTable.senderId]
            val (n, senderNative) = meta[rawSid] ?: ("User" to "English")
            val orig = row[MessagesTable.originalText]
            val imageMime = row[MessagesTable.imageMime]
            val imageData = row[MessagesTable.imageData]
            val msgId = row[MessagesTable.id]
            val storedSrc =
                row[MessagesTable.sourceLanguage]?.let { LanguageCodes.normalizeUserTargetLanguage(it) }
                    ?: senderNative
            val trans =
                try {
                    getOrComputeTranslation(
                        translationService,
                        messageId = msgId,
                        roomId = roomId,
                        sourceText = orig,
                        sourceLanguage = storedSrc,
                        recipientUserId = viewerId,
                        recipientTargetLanguage = viewerTargetLang,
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
                    sourceLanguage = storedSrc,
                    targetLanguage = viewerTargetLang,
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

    /** Добавляет пользователя в группу по `InviteRequest.userId` (приглашающий — `?userId=`). */
    post("/rooms/{roomId}/invite") {
        val roomId = call.parameters["roomId"] ?: return@post call.respond(HttpStatusCode.BadRequest)
        val actorId =
            call.request.queryParameters["userId"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@post call.respond(HttpStatusCode.BadRequest)
        val body = call.receive<InviteRequest>()
        val inviteeId = body.userId.trim()
        if (inviteeId.isEmpty()) return@post call.respond(HttpStatusCode.BadRequest)

        val outcome =
            DatabaseFactory.dbQuery {
                val roomRow = RoomsTable.selectAll().where { RoomsTable.id eq roomId }.singleOrNull()
                    ?: return@dbQuery "no_room"
                if (roomRow[RoomsTable.type] != "group") return@dbQuery "not_group"

                val actorIn =
                    ParticipantsTable.selectAll()
                        .where { (ParticipantsTable.roomId eq roomId) and (ParticipantsTable.userId eq actorId) }
                        .any()
                if (!actorIn) return@dbQuery "forbidden"

                val userExists = UsersTable.selectAll().where { UsersTable.id eq inviteeId }.any()
                if (!userExists) return@dbQuery "no_user"

                val already =
                    ParticipantsTable.selectAll()
                        .where {
                            (ParticipantsTable.roomId eq roomId) and (ParticipantsTable.userId eq inviteeId)
                        }.any()
                if (already) return@dbQuery "already"

                ParticipantsTable.insert {
                    it[ParticipantsTable.roomId] = roomId
                    it[ParticipantsTable.userId] = inviteeId
                }
                "ok"
            }
        when (outcome) {
            "no_room", "no_user" -> call.respond(HttpStatusCode.NotFound)
            "not_group" -> call.respond(HttpStatusCode.BadRequest)
            "forbidden" -> call.respond(HttpStatusCode.Forbidden)
            "already" -> call.respond(HttpStatusCode.Conflict)
            else -> call.respond(HttpStatusCode.OK)
        }
    }

    /** Удаляет участника из группы (`targetUserId` в пути, кто выполняет — `?userId=`). */
    delete("/rooms/{roomId}/kick/{targetUserId}") {
        val roomId = call.parameters["roomId"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
        val targetUserId =
            call.parameters["targetUserId"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@delete call.respond(HttpStatusCode.BadRequest)
        val actorId =
            call.request.queryParameters["userId"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@delete call.respond(HttpStatusCode.BadRequest)

        val outcome =
            DatabaseFactory.dbQuery {
                val roomRow = RoomsTable.selectAll().where { RoomsTable.id eq roomId }.singleOrNull()
                    ?: return@dbQuery "no_room"
                if (roomRow[RoomsTable.type] != "group") return@dbQuery "not_group"
                if (actorId == targetUserId) return@dbQuery "self"

                val actorIn =
                    ParticipantsTable.selectAll()
                        .where { (ParticipantsTable.roomId eq roomId) and (ParticipantsTable.userId eq actorId) }
                        .any()
                if (!actorIn) return@dbQuery "forbidden"

                val targetIn =
                    ParticipantsTable.selectAll()
                        .where {
                            (ParticipantsTable.roomId eq roomId) and (ParticipantsTable.userId eq targetUserId)
                        }.any()
                if (!targetIn) return@dbQuery "not_member"

                ParticipantsTable.deleteWhere {
                    (ParticipantsTable.roomId eq roomId) and (ParticipantsTable.userId eq targetUserId)
                }
                "ok"
            }
        when (outcome) {
            "no_room" -> call.respond(HttpStatusCode.NotFound)
            "not_group", "self" -> call.respond(HttpStatusCode.BadRequest)
            "forbidden" -> call.respond(HttpStatusCode.Forbidden)
            "not_member" -> call.respond(HttpStatusCode.NotFound)
            else -> call.respond(HttpStatusCode.OK)
        }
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
                    it[sourceLanguage] = authorNative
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
                        sourceLanguage = editOutcome.senderNative,
                        recipientUserId = editorId.trim(),
                        recipientTargetLanguage = editorTargetLang,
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
                        sourceLanguage = editOutcome.senderNative,
                        targetLanguage = editorTargetLang,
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
                RecipientMessageTranslationsTable.deleteWhere { RecipientMessageTranslationsTable.messageId eq messageId }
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
}
