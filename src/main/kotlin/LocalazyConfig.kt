package com.example

import java.io.File

object LocalazyConfig {
    fun readToken(): String {
        System.getenv("LOCALAZY_TOKEN")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val candidates =
            listOf(
                File("token.txt"),
                File("../token.txt"),
                File(System.getProperty("user.dir", ".")).resolve("token.txt"),
                File(System.getProperty("user.dir", ".")).resolve("../token.txt"),
            )
        for (f in candidates) {
            try {
                if (f.isFile) return f.readText().trim()
            } catch (_: Exception) {
            }
        }
        return ""
    }

    fun readProjectId(): String = System.getenv("LOCALAZY_PROJECT_ID")?.trim().orEmpty()
}
