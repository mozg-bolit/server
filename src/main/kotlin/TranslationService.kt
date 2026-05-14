package com.example

/**
 * Перевод текста с языка отправителя ([sourceLangDisplay]) на язык читателя ([targetLangDisplay]).
 * Значения вроде `English`, `Russian` — как в UI и в [UsersTable.targetLanguage].
 */
interface TranslationService {
    suspend fun translate(text: String, sourceLangDisplay: String, targetLangDisplay: String): String?
}