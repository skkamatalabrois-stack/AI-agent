package com.example.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class MemoryCategory(val label: String) {
    FACT("Tathya / Fact"),
    PREFERENCE("Pasand / Preference"),
    CONTACT("Sampark / Contact"),
    REMINDER("Yaad / Reminder");

    companion object {
        fun fromRaw(raw: String?): MemoryCategory {
            return entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: FACT
        }
    }
}

@Keep
@IgnoreExtraProperties
data class MemoryNote(
    @DocumentId val id: String = "",
    val userId: String = "",
    val content: String = "",
    val category: String = MemoryCategory.FACT.name,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class SavedMessage(
    @DocumentId val id: String = "",
    val userId: String = "",
    val role: String = MessageRole.USER.name,
    val text: String = "",
    val toolName: String? = null,
    val toolSuccess: Boolean? = null,
    @ServerTimestamp val createdAt: Timestamp? = null
)
