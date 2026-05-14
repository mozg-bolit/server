package com.example

import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.Transaction

object UsersTable : Table("users") {
    val id = varchar("id", 50)
    val username = varchar("username", 50).uniqueIndex()
    val password = varchar("password", 100)
    /** Родной язык пользователя (как в настройках); дублирует смысл user_settings для быстрых JOIN. */
    val targetLanguage = varchar("target_language", 24).default("English")
    override val primaryKey = PrimaryKey(id)
}

object RoomsTable : Table("rooms") {
    val id = varchar("id", 50)
    val name = varchar("name", 100)
    val type = varchar("type", 20).default("group")
    val targetLanguage = varchar("target_language", 10).default("English")
    val createdAt = long("created_at")
    override val primaryKey = PrimaryKey(id)
}

object ParticipantsTable : Table("participants") {
    val roomId = varchar("room_id", 50) references RoomsTable.id
    val userId = varchar("user_id", 50) references UsersTable.id
    override val primaryKey = PrimaryKey(roomId, userId)
}

object MessagesTable : Table("messages") {
    val id = varchar("id", 50)
    val roomId = varchar("room_id", 50) references RoomsTable.id
    val senderId = varchar("sender_id", 50) references UsersTable.id
    val originalText = text("original_text")
    val translatedText = text("translated_text").nullable()
    /** Нормализованный язык текста сообщения (как у отправителя в профиле), для LibreTranslate и аудита. */
    val sourceLanguage = varchar("source_language", 24).nullable()
    val timestamp = long("timestamp")
    val edited = integer("edited").default(0)
    val editedAt = long("edited_at").nullable()
    val imageMime = varchar("image_mime", 64).nullable()
    val imageData = text("image_data").nullable()
    override val primaryKey = PrimaryKey(id)
}

/** Archived copies of user-deleted messages (soft lifecycle: active in [MessagesTable] only). */
object DeletedMessagesTable : Table("deleted_messages") {
    val id = varchar("id", 50)
    val roomId = varchar("room_id", 50)
    val senderId = varchar("sender_id", 50)
    val originalText = text("original_text")
    val translatedText = text("translated_text").nullable()
    val timestamp = long("timestamp")
    val edited = integer("edited").default(0)
    val editedAt = long("edited_at").nullable()
    val imageMime = varchar("image_mime", 64).nullable()
    val imageData = text("image_data").nullable()
    val deletedAt = long("deleted_at")
    val deletedBy = varchar("deleted_by", 50)
    override val primaryKey = PrimaryKey(id)
}

/** Перевод сообщения для конкретного получателя (userId), с явными source/target языками. */
object RecipientMessageTranslationsTable : Table("recipient_message_translations") {
    val messageId = varchar("message_id", 50)
    val roomId = varchar("room_id", 50)
    val recipientUserId = varchar("recipient_user_id", 50)
    val sourceLang = varchar("source_lang", 24)
    val targetLang = varchar("target_lang", 24)
    val body = text("body")
    val createdAt = long("created_at")
    override val primaryKey = PrimaryKey(messageId, recipientUserId)
}

object UserSettingsTable : Table("user_settings") {
    val userId = varchar("user_id", 50) references UsersTable.id
    val targetLanguage = varchar("target_language", 10).default("English")
    override val primaryKey = PrimaryKey(userId)
}

/** Кэш: перевод текста сообщения под язык читателя (экономия вызовов LibreTranslate). */
object MessageTranslationsTable : Table("message_translations") {
    val messageId = varchar("message_id", 50)
    val roomId = varchar("room_id", 50)
    val viewerLang = varchar("viewer_lang", 24)
    val body = text("body")
    override val primaryKey = PrimaryKey(messageId, viewerLang)
}

object DatabaseFactory {
    /** Подключается к SQLite и создаёт таблицы, если их ещё нет. */
    fun init() {
        Database.connect("jdbc:sqlite:./messenger.db", "org.sqlite.JDBC")
        transaction {
            SchemaUtils.createMissingTablesAndColumns(
                UsersTable,
                RoomsTable,
                ParticipantsTable,
                MessagesTable,
                DeletedMessagesTable,
                UserSettingsTable,
                MessageTranslationsTable,
                RecipientMessageTranslationsTable,
            )
        }
        transaction {
            try { exec("ALTER TABLE rooms ADD COLUMN type VARCHAR(20) DEFAULT 'group'") } catch (_: Exception) {}
            try { exec("ALTER TABLE rooms ADD COLUMN target_language VARCHAR(10) DEFAULT 'English'") } catch (_: Exception) {}
            try { exec("ALTER TABLE messages ADD COLUMN edited INTEGER DEFAULT 0") } catch (_: Exception) {}
            try { exec("ALTER TABLE messages ADD COLUMN edited_at INTEGER") } catch (_: Exception) {}
            try { exec("ALTER TABLE messages ADD COLUMN source_language VARCHAR(24)") } catch (_: Exception) {}
            try { exec("ALTER TABLE users ADD COLUMN target_language VARCHAR(24) DEFAULT 'English'") } catch (_: Exception) {}
            try {
                exec(
                    "UPDATE users SET target_language = " +
                        "(SELECT target_language FROM user_settings WHERE user_settings.user_id = users.id) " +
                        "WHERE EXISTS (SELECT 1 FROM user_settings WHERE user_settings.user_id = users.id)",
                )
            } catch (_: Exception) {
            }
        }
    }

    /** Выполняет блок в одной suspend-транзакции Exposed (удобно для Ktor). */
    suspend fun <T> dbQuery(block: suspend Transaction.() -> T): T =
        newSuspendedTransaction { block() }
}