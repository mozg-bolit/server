package com.example

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import org.jetbrains.exposed.sql.*

/** Поиск пользователей, «я», профиль и настройки языка (`/settings`). */
fun Route.configureUserSettingsAndProfileRoutes() {
    get("/users") {
        val query = call.request.queryParameters["query"] ?: ""
        val users =
            DatabaseFactory.dbQuery {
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
        val settings =
            DatabaseFactory.dbQuery {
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
