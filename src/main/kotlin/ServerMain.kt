package com.example

import io.ktor.server.application.Application
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty

/**
 * Точка входа JVM: поднимает Netty и подключает модуль [Application.module] из [ApplicationModule].
 *
 * Порт и хост совпадают с прежним поведением (`0.0.0.0:8080`), чтобы клиенты Android не меняли URL.
 */
fun main() {
    embeddedServer(Netty, port = 8080, host = "0.0.0.0", module = Application::module).start(wait = true)
}
