package com.example

import kotlinx.serialization.Serializable

@Serializable
data class AuthRequest(
    val username: String,
    val password: String,
    val targetLanguage: String? = null,
)
@Serializable
data class AuthResponse(
    val success: Boolean,
    val userId: String? = null,
    /** Имя пользователя для отображения в приложении (вкладка «Профиль» и т.д.). */
    val username: String? = null,
    val message: String? = null,
)

@Serializable
data class Room(val id: String, val name: String, val type: String = "group", val targetLanguage: String = "English")
@Serializable
data class CreateRoomRequest(val name: String, val userId: String, val participantIds: List<String> = emptyList(), val type: String = "group")

@Serializable
data class ChatMessage(
    val id: String,
    val roomId: String,
    val senderId: String,
    val originalText: String,
    val translatedText: String? = null,
    val timestamp: Long,
    val edited: Boolean = false,
    val editedAt: Long? = null,
    val senderUsername: String? = null,
    val senderTargetLanguage: String? = null,
    /** Язык исходного текста (нормализованный, как в профиле отправителя). */
    val sourceLanguage: String? = null,
    /** Язык, на который переведён текст для получателя этого JSON (язык читателя). */
    val targetLanguage: String? = null,
    /** MIME-тип картинки (например image/jpeg), если сообщение с вложением. */
    val imageMimeType: String? = null,
    /** Изображение в Base64 (без префикса data:). */
    val imageBase64: String? = null,
)

@Serializable
data class ParticipantInfo(val userId: String, val username: String, val targetLanguage: String = "English")

/** Тело POST /rooms/{id}/invite: userId — кого добавить в группу (кто приглашает — в query `userId`). */
@Serializable
data class InviteRequest(val userId: String)

@Serializable
data class SendMessageRequest(
    val senderId: String,
    val text: String,
    val targetLang: String? = null,
    val imageMimeType: String? = null,
    val imageBase64: String? = null,
)

@Serializable
data class UserSettings(val userId: String, val targetLanguage: String)
@Serializable
data class UserInfo(val id: String, val username: String)
@Serializable
data class CreatePrivateChatRequest(val userId: String, val participantId: String)
@Serializable
data class UpdateLanguageRequest(val targetLanguage: String)

@Serializable
data class EditMessageRequest(val text: String)

@Serializable
data class UpdateProfileRequest(
    val userId: String,
    val newUsername: String? = null,
    val currentPassword: String? = null,
    val newPassword: String? = null,
)

@Serializable
data class ProfileUpdateResponse(val success: Boolean, val message: String? = null, val username: String? = null)