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
import org.jetbrains.exposed.sql.*
import java.util.UUID

/** Регистрация и вход: создаём пользователя, настройки языка и отдаём `userId`. */
fun Route.configureAuthRoutes() {
    post("/register") {
        val req = call.receive<AuthRequest>()
        val exists =
            DatabaseFactory.dbQuery {
                UsersTable.selectAll().where { UsersTable.username eq req.username }.any()
            }
        if (exists) {
            call.respond(HttpStatusCode.Conflict, AuthResponse(false, message = "Пользователь уже существует"))
        } else {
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
                    it[userId] = newId
                    it[targetLanguage] = nativeLang
                }
            }
            call.respond(AuthResponse(success = true, userId = newId, username = req.username))
        }
    }

    post("/login") {
        val req = call.receive<AuthRequest>()
        val user =
            DatabaseFactory.dbQuery {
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
        } else {
            call.respond(HttpStatusCode.Unauthorized, AuthResponse(false, message = "Неверный логин или пароль"))
        }
    }
}
