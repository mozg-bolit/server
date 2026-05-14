package com.example

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import java.util.UUID

/**
 * Создание приватного чата 1-на-1: если такая пара уже есть — возвращаем существующую комнату,
 * иначе создаём `rooms` с типом `private` и двух участников.
 */
fun Route.configurePrivateChatRoute() {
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
}
