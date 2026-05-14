package com.example

import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.http.*
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.transaction

fun Application.adminRoutes() {
    routing {
        get("/admin") {
            val action = call.request.queryParameters["action"]
            val id = call.request.queryParameters["id"]
            val type = call.request.queryParameters["type"]
            val messagesRoomId = call.request.queryParameters["messagesRoom"]
            val deletedView = call.request.queryParameters["deleted"] == "1"

            if (action == "delete" && id != null && type != null) {
                transaction {
                    when (type) {
                        "user" -> UsersTable.deleteWhere { UsersTable.id eq id }
                        "room" -> {
                            MessagesTable.deleteWhere { MessagesTable.roomId eq id }
                            RecipientMessageTranslationsTable.deleteWhere { RecipientMessageTranslationsTable.roomId eq id }
                            MessageTranslationsTable.deleteWhere { MessageTranslationsTable.roomId eq id }
                            DeletedMessagesTable.deleteWhere { DeletedMessagesTable.roomId eq id }
                            ParticipantsTable.deleteWhere { ParticipantsTable.roomId eq id }
                            RoomsTable.deleteWhere { RoomsTable.id eq id }
                        }
                    }
                }
                call.respondRedirect("/admin")
                return@get
            }

            val users = transaction { UsersTable.selectAll().toList() }
            val rooms = transaction { RoomsTable.selectAll().toList() }
            val activeMessages =
                if (messagesRoomId != null) {
                    transaction {
                        MessagesTable.select { MessagesTable.roomId eq messagesRoomId }
                            .orderBy(MessagesTable.timestamp)
                            .map { row ->
                                mapOf(
                                    "id" to row[MessagesTable.id],
                                    "sender" to row[MessagesTable.senderId],
                                    "original" to row[MessagesTable.originalText],
                                    "translated" to (row[MessagesTable.translatedText] ?: ""),
                                    "timestamp" to row[MessagesTable.timestamp].toString(),
                                )
                            }
                    }
                } else {
                    null
                }
            val deletedRows =
                if (deletedView) {
                    transaction {
                        DeletedMessagesTable.selectAll().orderBy(DeletedMessagesTable.deletedAt to SortOrder.DESC).map { row ->
                            mapOf(
                                "id" to row[DeletedMessagesTable.id],
                                "room" to row[DeletedMessagesTable.roomId],
                                "sender" to row[DeletedMessagesTable.senderId],
                                "original" to row[DeletedMessagesTable.originalText],
                                "translated" to (row[DeletedMessagesTable.translatedText] ?: ""),
                                "timestamp" to row[DeletedMessagesTable.timestamp].toString(),
                                "deletedAt" to row[DeletedMessagesTable.deletedAt].toString(),
                                "deletedBy" to row[DeletedMessagesTable.deletedBy],
                            )
                        }
                    }
                } else {
                    null
                }

            val html = buildString {
                append("<html><head><title>Mess Admin</title><style>")
                append("table{border-collapse:collapse;width:100%;margin-bottom:20px}th,td{padding:8px;text-align:left;border-bottom:1px solid #ddd}th{background-color:#f2f2f2}a{color:red;text-decoration:none;margin-right:8px}")
                append("</style></head><body><h1>Messenger Admin Dashboard</h1>")
                append("<p><a href='/admin?deleted=1'>Удалённые сообщения (архив)</a></p>")
                append("<h2>Users</h2><table><tr><th>ID</th><th>Username</th><th>Actions</th></tr>")
                for (u in users) {
                    append("<tr><td>${u[UsersTable.id]}</td><td>${u[UsersTable.username]}</td>")
                    append("<td><a href='/admin?action=delete&type=user&id=${u[UsersTable.id]}'>Delete</a></td></tr>")
                }
                append("</table><h2>Rooms</h2><table><tr><th>ID</th><th>Name</th><th>Type</th><th>Language</th><th>Messages</th><th>Delete</th></tr>")
                for (r in rooms) {
                    append("<tr><td>${r[RoomsTable.id]}</td><td>${r[RoomsTable.name]}</td><td>${r[RoomsTable.type]}</td><td>${r[RoomsTable.targetLanguage]}</td>")
                    append("<td><a href='/admin?messagesRoom=${r[RoomsTable.id]}'>View</a></td>")
                    append("<td><a href='/admin?action=delete&type=room&id=${r[RoomsTable.id]}'>Delete Room</a></td></tr>")
                }
                append("</table>")
                if (activeMessages != null) {
                    append("<h2>Active messages — room $messagesRoomId</h2><table><tr><th>ID</th><th>Sender</th><th>Original</th><th>Translated</th><th>Time</th></tr>")
                    for (msg in activeMessages) {
                        append("<tr><td>${msg["id"]}</td><td>${msg["sender"]}</td><td>${msg["original"]}</td><td>${msg["translated"]}</td><td>${msg["timestamp"]}</td></tr>")
                    }
                    append("</table><a href='/admin'>Back</a>")
                }
                if (deletedRows != null) {
                    append("<h2>Deleted messages (archive)</h2><table><tr><th>ID</th><th>Room</th><th>Sender</th><th>Original</th><th>Deleted at</th><th>By</th></tr>")
                    for (msg in deletedRows) {
                        append("<tr><td>${msg["id"]}</td><td>${msg["room"]}</td><td>${msg["sender"]}</td><td>${msg["original"]}</td><td>${msg["deletedAt"]}</td><td>${msg["deletedBy"]}</td></tr>")
                    }
                    append("</table><a href='/admin'>Back</a>")
                }
                append("</body></html>")
            }
            call.respondText(html, ContentType.Text.Html)
        }
    }
}