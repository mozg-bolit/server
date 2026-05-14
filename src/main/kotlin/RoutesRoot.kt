package com.example

import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/** Корневой GET: короткая проверка, что сервер жив (удобно в браузере). */
fun Route.configureMessengerRootRoute() {
    get("/") { call.respondText("Messenger server running") }
}
