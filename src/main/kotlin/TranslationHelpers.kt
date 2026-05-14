package com.example

import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll

/**
 * Контекст после успешного UPDATE текста сообщения (дальше — кэш переводов и ответ клиенту).
 */
internal data class EditMessageContext(
    val timestamp: Long,
    val authorId: String,
    val senderUsername: String,
    val senderNative: String,
    val imageMime: String?,
    val imageData: String?,
    val editedAt: Long,
)

/** Удаляет все переводы сообщения (старый кэш по языку и новый по получателю). */
internal suspend fun deleteTranslationsForMessage(messageId: String) {
    DatabaseFactory.dbQuery {
        MessageTranslationsTable.deleteWhere { MessageTranslationsTable.messageId eq messageId }
        RecipientMessageTranslationsTable.deleteWhere { RecipientMessageTranslationsTable.messageId eq messageId }
    }
}

/**
 * Возвращает перевод для пары (сообщение, конкретный получатель): из SQLite или через LibreTranslate, затем сохраняет.
 *
 * Ключ кэша: `(messageId, recipientUserId)` — у двух пользователей с одинаковым языком тексты совпадут,
 * но строки в БД разные (удобно при смене языка одного из них).
 */
internal suspend fun getOrComputeTranslation(
    translationService: TranslationService,
    messageId: String,
    roomId: String,
    sourceText: String,
    /** Язык, с которого переводим (обычно родной язык отправителя, нормализованный). */
    sourceLanguage: String,
    recipientUserId: String,
    /** Родной / целевой язык получателя (нормализованный). */
    recipientTargetLanguage: String,
): String? {
    val targetNorm = LanguageCodes.normalizeUserTargetLanguage(recipientTargetLanguage)
    if (targetNorm.equals("none", ignoreCase = true)) return null
    val trimmed = sourceText.trim()
    if (trimmed.isEmpty()) return null
    val sourceNorm = LanguageCodes.normalizeUserTargetLanguage(sourceLanguage)
    if (sourceNorm.equals(targetNorm, ignoreCase = true)) return null

    val cached =
        DatabaseFactory.dbQuery {
            RecipientMessageTranslationsTable.selectAll()
                .where {
                    (RecipientMessageTranslationsTable.messageId eq messageId) and
                        (RecipientMessageTranslationsTable.recipientUserId eq recipientUserId)
                }
                .singleOrNull()
                ?.get(RecipientMessageTranslationsTable.body)
        }
    if (cached != null) return cached

    val computed =
        try {
            translationService.translate(trimmed, sourceNorm, targetNorm)
        } catch (e: Exception) {
            println("getOrComputeTranslation: ${e.message}")
            null
        }
    if (computed.isNullOrBlank()) return null

    val now = System.currentTimeMillis()
    DatabaseFactory.dbQuery {
        RecipientMessageTranslationsTable.deleteWhere {
            (RecipientMessageTranslationsTable.messageId eq messageId) and
                (RecipientMessageTranslationsTable.recipientUserId eq recipientUserId)
        }
        RecipientMessageTranslationsTable.insert {
            it[RecipientMessageTranslationsTable.messageId] = messageId
            it[RecipientMessageTranslationsTable.roomId] = roomId
            it[RecipientMessageTranslationsTable.recipientUserId] = recipientUserId
            it[RecipientMessageTranslationsTable.sourceLang] = sourceNorm
            it[RecipientMessageTranslationsTable.targetLang] = targetNorm
            it[RecipientMessageTranslationsTable.body] = computed
            it[RecipientMessageTranslationsTable.createdAt] = now
        }
    }
    return computed
}

/** Родной язык читателя: сначала [UsersTable], иначе [UserSettingsTable]. */
internal suspend fun userDisplayLanguage(userId: String): String =
    DatabaseFactory.dbQuery {
        UsersTable.selectAll().where { UsersTable.id eq userId }.singleOrNull()?.get(UsersTable.targetLanguage)?.let {
            LanguageCodes.normalizeUserTargetLanguage(it)
        }
            ?: UserSettingsTable.selectAll().where { UserSettingsTable.userId eq userId }.singleOrNull()
                ?.get(UserSettingsTable.targetLanguage)?.let { LanguageCodes.normalizeUserTargetLanguage(it) }
            ?: "English"
    }

/** Язык комнаты из [RoomsTable] (резервный вариант, если у WebSocket нет userId). */
internal suspend fun roomTargetLanguage(roomId: String): String =
    DatabaseFactory.dbQuery {
        RoomsTable.selectAll().where { RoomsTable.id eq roomId }.singleOrNull()?.get(RoomsTable.targetLanguage) ?: "English"
    }

/** Имя и родной язык отправителя из [UsersTable] (язык — для направления перевода). */
internal suspend fun loadSenderMetaMap(ids: Collection<String>): Map<String, Pair<String, String>> {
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
internal suspend fun roomAsSeenByViewer(roomId: String, viewerUserId: String?): Room? =
    DatabaseFactory.dbQuery {
        val row = RoomsTable.selectAll().where { RoomsTable.id eq roomId }.singleOrNull() ?: return@dbQuery null
        val rname = row[RoomsTable.name]
        val rtype = row[RoomsTable.type]
        val rlang = row[RoomsTable.targetLanguage]
        if (rtype != "private" || viewerUserId == null) {
            Room(roomId, rname, rtype, rlang)
        } else {
            val otherId =
                ParticipantsTable.selectAll()
                    .where { (ParticipantsTable.roomId eq roomId) and (ParticipantsTable.userId neq viewerUserId) }
                    .map { it[ParticipantsTable.userId] }
                    .singleOrNull()

            val title =
                otherId?.let { oid ->
                    UsersTable.selectAll().where { UsersTable.id eq oid }
                        .singleOrNull()
                        ?.get(UsersTable.username)
                } ?: rname
            Room(roomId, title, rtype, rlang)
        }
    }

/** Внутренний результат обновления профиля внутри транзакции БД. */
internal data class ProfileOutcome(val code: String, val username: String?)
