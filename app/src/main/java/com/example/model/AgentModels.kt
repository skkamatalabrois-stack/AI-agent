package com.example.model

enum class AgentStatus(val label: String) {
    TAIYAAR("Taiyaar"),
    SUN_RAHA_HOON("Sun raha hoon..."),
    SOCH_RAHA_HOON("Soch raha hoon..."),
    APP_KHOL_RAHA_HOON("App khol raha hoon..."),
    BOL_RAHA_HOON("Bol raha hoon..."),
    PUSHTI_ZAROORI("Pushti zaroori hai"),
    LIVE_CONNECTING("Live jud raha hai..."),
    LIVE_CONNECTED("Gemini Live Active")
}

enum class MessageRole {
    USER,
    ASSISTANT,
    TOOL,
    ERROR
}

data class ChatMessage(
    val id: String,
    val role: MessageRole,
    val text: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val toolName: String? = null,
    val toolSuccess: Boolean? = null
)

data class InstalledAppInfo(
    val appName: String,
    val packageName: String
)

data class PendingInstagramConfirmation(
    val targetRelation: String,
    val targetUsername: String,
    val videoIdentifier: String,
    val commentText: String
)
