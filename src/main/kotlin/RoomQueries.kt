package com.example

import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.*

/**
 * Участники комнаты: проверка доступа и список userId для персональных переводов в БД.
 */
suspend fun isRoomParticipant(roomId: String, userId: String): Boolean =
    DatabaseFactory.dbQuery {
        ParticipantsTable.selectAll()
            .where { (ParticipantsTable.roomId eq roomId) and (ParticipantsTable.userId eq userId) }
            .any()
    }

suspend fun roomParticipantUserIds(roomId: String): List<String> =
    DatabaseFactory.dbQuery {
        ParticipantsTable.selectAll().where { ParticipantsTable.roomId eq roomId }
            .map { it[ParticipantsTable.userId] }
    }
