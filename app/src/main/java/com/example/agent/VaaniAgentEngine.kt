package com.example.agent

import android.util.Log
import com.example.data.YaadShaktiRepository
import com.example.model.MemoryNote
import com.example.model.MessageRole
import com.example.model.PendingInstagramConfirmation
import com.example.model.SavedMessage
import com.example.tools.AppLaunchResult
import com.example.tools.InstagramAssistant
import com.example.tools.MobileAppLauncher
import com.google.firebase.Firebase
import com.google.firebase.ai.Chat
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.FunctionCallPart
import com.google.firebase.ai.type.FunctionDeclaration
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.GenerateContentResponse
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

private const val TAG = "VaaniAgentEngine"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

sealed interface AgentTurnResult {
    data class Completed(
        val replyText: String,
        val toolLogs: List<ToolExecutionNote>
    ) : AgentTurnResult

    data class AwaitingInstagramConfirmation(
        val confirmation: PendingInstagramConfirmation,
        val toolLogs: List<ToolExecutionNote>
    ) : AgentTurnResult
}

data class ToolExecutionNote(
    val toolName: String,
    val summary: String,
    val success: Boolean
)

class VaaniAgentEngine(
    private val currentUserId: String,
    private val repository: YaadShaktiRepository,
    private val appLauncher: MobileAppLauncher,
    private val instagramAssistant: InstagramAssistant
) {
    private val agentTools = VaaniToolDeclarations.allTools

    private val agentSystemInstruction = content {
        text(
            """
            You are Vaani AI, a friendly, smart, two-way voice and chat assistant on Android with persistent "Yaad Shakti" (long-term memory).
            Respond naturally in Hinglish (or match the user's Hindi/English language) in concise, conversational sentences that sound great when spoken aloud (2-4 sentences unless listing items).
            
            Tools available:
            1. `save_memory`: Call this whenever the user shares personal facts, names, brother/friend Instagram usernames, preferences, or asks you to remember something ("yaad rakhna...").
            2. `recall_memories`: Call this when the user asks what you remember about them or asks about a saved detail.
            3. `forget_memory`: Call this when the user asks you to forget or delete a saved memory.
            4. `open_any_mobile_app`: Call this whenever the user asks to open/launch/start any mobile app ("WhatsApp kholo", "YouTube chalu karo", etc.).
               - If `ambiguous` or `not_found`, share closest installed apps and ask which one to open.
            5. `list_installed_apps`: Call this when the user asks which apps are installed on their phone.
            6. `comment_on_instagram_video`: Call this when the user asks to comment on an Instagram video/reel.
               - Use saved contacts/usernames from Yaad Shakti if relevant (e.g., brother's Instagram handle).
               - Never claim a comment is posted until confirmed by the user.
               - If comment text is missing, ask what comment to write first.
            
            Honesty rule: You cannot generate or render video files (such as 10-minute Veo videos with voice). If asked to generate a video, clearly and politely explain that video generation is not available in this SDK, and offer real-time Gemini Live voice conversation instead.
            """.trimIndent()
        )
    }

    private fun createModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            },
            systemInstruction = agentSystemInstruction,
            tools = agentTools
        )

    private val primaryModel by lazy {
        createModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
    }

    private val fallbackModel by lazy {
        createModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.MINIMAL)
    }

    private val chatHistory = mutableListOf<Content>()
    private var activeChat: Chat? = null
    private var activeModelIsFallback = false
    private var pendingInstagramCall: FunctionCallPart? = null
    private var latestMemories: List<MemoryNote> = emptyList()
    private var hasSeededHistory = false

    fun updateMemories(memories: List<MemoryNote>) {
        latestMemories = memories
    }

    fun seedHistoryIfNeeded(savedMessages: List<SavedMessage>) {
        if (hasSeededHistory || chatHistory.isNotEmpty() || savedMessages.isEmpty()) return
        val conversational = savedMessages
            .filter { it.role == MessageRole.USER.name || it.role == MessageRole.ASSISTANT.name }
            .takeLast(20)
        if (conversational.isEmpty()) return

        chatHistory.clear()
        conversational.forEach { msg ->
            val role = if (msg.role == MessageRole.USER.name) "user" else "model"
            chatHistory.add(content(role) { text(msg.text) })
        }
        activeChat = null
        hasSeededHistory = true
    }

    fun clearSession() {
        chatHistory.clear()
        activeChat = null
        activeModelIsFallback = false
        pendingInstagramCall = null
        hasSeededHistory = true
    }

    suspend fun sendUserMessage(
        userText: String,
        onStatusUpdate: (String) -> Unit
    ): AgentTurnResult {
        val toolLogs = mutableListOf<ToolExecutionNote>()
        val memoryHeader = buildMemoryContextHeader()
        val promptToSend = if (memoryHeader.isNotBlank()) {
            "$memoryHeader\n\nUser: $userText"
        } else {
            userText
        }

        val response = runChatWithFallback { chat ->
            chat.sendMessage(promptToSend)
        }
        return processModelResponse(response, toolLogs, onStatusUpdate)
    }

    private fun buildMemoryContextHeader(): String {
        if (latestMemories.isEmpty()) return ""
        val lines = latestMemories.takeLast(25).joinToString("; ") {
            "[${it.category}] ${it.content}"
        }
        return "[Yaad Shakti Memory Context: $lines]"
    }

    suspend fun resolveInstagramConfirmation(
        confirmed: Boolean,
        editedCommentText: String,
        confirmation: PendingInstagramConfirmation,
        onStatusUpdate: (String) -> Unit
    ): AgentTurnResult {
        val call = pendingInstagramCall
        pendingInstagramCall = null

        val toolLogs = mutableListOf<ToolExecutionNote>()
        val responsePayload: JsonObject = if (confirmed) {
            onStatusUpdate("app_opening")
            val result = instagramAssistant.executeCommentPreparation(
                targetRelation = confirmation.targetRelation,
                targetUsername = confirmation.targetUsername,
                videoIdentifier = confirmation.videoIdentifier,
                commentText = editedCommentText
            )
            toolLogs += ToolExecutionNote(
                toolName = "Instagram Comment",
                summary = if (result.success) {
                    "Instagram khola & comment clipboard par copy hua"
                } else {
                    result.message
                },
                success = result.success
            )
            JsonObject(
                mapOf(
                    "status" to JsonPrimitive(if (result.success) "opened_with_clipboard" else "failed"),
                    "opened_in_app" to JsonPrimitive(result.openedInApp),
                    "comment_text" to JsonPrimitive(editedCommentText),
                    "details" to JsonPrimitive(result.message)
                )
            )
        } else {
            toolLogs += ToolExecutionNote(
                toolName = "Instagram Comment",
                summary = "User ne comment action cancel kar diya",
                success = false
            )
            JsonObject(
                mapOf(
                    "status" to JsonPrimitive("cancelled_by_user"),
                    "details" to JsonPrimitive("User declined confirmation to open Instagram and prepare the comment.")
                )
            )
        }

        val callName = call?.name ?: "comment_on_instagram_video"
        val functionResponseContent = content("user") {
            part(FunctionResponsePart(callName, responsePayload))
        }

        val nextResponse = runChatWithFallback { chat ->
            chat.sendMessage(functionResponseContent)
        }
        return processModelResponse(nextResponse, toolLogs, onStatusUpdate)
    }

    private suspend fun processModelResponse(
        initialResponse: GenerateContentResponse,
        toolLogs: MutableList<ToolExecutionNote>,
        onStatusUpdate: (String) -> Unit
    ): AgentTurnResult {
        var currentResponse = initialResponse
        var safetyTurns = 0

        while (currentResponse.functionCalls.isNotEmpty() && safetyTurns < 4) {
            safetyTurns++
            val calls = currentResponse.functionCalls

            val instaCall = calls.firstOrNull { it.name == "comment_on_instagram_video" }
            if (instaCall != null) {
                pendingInstagramCall = instaCall
                val relation = instaCall.args["target_relation"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    .ifBlank { "Instagram Video" }
                val username = instaCall.args["target_username"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val videoId = instaCall.args["video_identifier"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val commentText = instaCall.args["comment_text"]?.jsonPrimitive?.contentOrNull.orEmpty()

                return AgentTurnResult.AwaitingInstagramConfirmation(
                    confirmation = PendingInstagramConfirmation(
                        targetRelation = relation,
                        targetUsername = username,
                        videoIdentifier = videoId,
                        commentText = commentText
                    ),
                    toolLogs = toolLogs
                )
            }

            val functionResponseParts = mutableListOf<FunctionResponsePart>()
            for (call in calls) {
                when (call.name) {
                    "save_memory" -> {
                        val contentText = call.args["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val category = call.args["category"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val result = repository.addMemory(currentUserId, contentText, category)
                        val json = result.fold(
                            onSuccess = { saved ->
                                toolLogs += ToolExecutionNote(
                                    toolName = "Yaad Shakti",
                                    summary = "Yaad save hui: ${saved.content}",
                                    success = true
                                )
                                JsonObject(
                                    mapOf(
                                        "status" to JsonPrimitive("saved"),
                                        "content" to JsonPrimitive(saved.content),
                                        "category" to JsonPrimitive(saved.category)
                                    )
                                )
                            },
                            onFailure = { err ->
                                toolLogs += ToolExecutionNote(
                                    toolName = "Yaad Shakti",
                                    summary = err.localizedMessage ?: "Memory save fail hui",
                                    success = false
                                )
                                JsonObject(
                                    mapOf(
                                        "status" to JsonPrimitive("error"),
                                        "message" to JsonPrimitive(err.localizedMessage ?: "Failed to save memory")
                                    )
                                )
                            }
                        )
                        functionResponseParts += FunctionResponsePart(call.name, json)
                    }

                    "recall_memories" -> {
                        val query = call.args["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val filtered = if (query.isBlank()) {
                            latestMemories
                        } else {
                            latestMemories.filter { it.content.contains(query, ignoreCase = true) }
                        }
                        toolLogs += ToolExecutionNote(
                            toolName = "Yaad Shakti",
                            summary = "${filtered.size} yaadein mili",
                            success = true
                        )
                        val json = JsonObject(
                            mapOf(
                                "count" to JsonPrimitive(filtered.size),
                                "memories" to JsonArray(
                                    filtered.map { JsonPrimitive("[${it.category}] ${it.content}") }
                                )
                            )
                        )
                        functionResponseParts += FunctionResponsePart(call.name, json)
                    }

                    "forget_memory" -> {
                        val keyword = call.args["keyword"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val result = repository.deleteMemoriesByKeyword(currentUserId, keyword)
                        val json = result.fold(
                            onSuccess = { count ->
                                toolLogs += ToolExecutionNote(
                                    toolName = "Yaad Shakti",
                                    summary = if (count > 0) "$count yaad delete ki gayi" else "Koi milti-julti yaad nahi mili",
                                    success = count > 0
                                )
                                JsonObject(
                                    mapOf(
                                        "status" to JsonPrimitive("completed"),
                                        "deleted_count" to JsonPrimitive(count)
                                    )
                                )
                            },
                            onFailure = { err ->
                                toolLogs += ToolExecutionNote(
                                    toolName = "Yaad Shakti",
                                    summary = err.localizedMessage ?: "Delete fail hua",
                                    success = false
                                )
                                JsonObject(
                                    mapOf(
                                        "status" to JsonPrimitive("error"),
                                        "message" to JsonPrimitive(err.localizedMessage ?: "Failed to delete memory")
                                    )
                                )
                            }
                        )
                        functionResponseParts += FunctionResponsePart(call.name, json)
                    }

                    "open_any_mobile_app" -> {
                        onStatusUpdate("app_opening")
                        val appQuery = call.args["app_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val launchResult = appLauncher.openApp(appQuery)
                        val json = when (launchResult) {
                            is AppLaunchResult.Launched -> {
                                toolLogs += ToolExecutionNote(
                                    toolName = "App Launcher",
                                    summary = "${launchResult.appName} khol diya",
                                    success = true
                                )
                                JsonObject(
                                    mapOf(
                                        "status" to JsonPrimitive("launched"),
                                        "app_name" to JsonPrimitive(launchResult.appName),
                                        "package_name" to JsonPrimitive(launchResult.packageName),
                                        "message" to JsonPrimitive(launchResult.message)
                                    )
                                )
                            }
                            is AppLaunchResult.Ambiguous -> {
                                val names = launchResult.candidates.joinToString(", ") { it.appName }
                                toolLogs += ToolExecutionNote(
                                    toolName = "App Launcher",
                                    summary = "Milte-julte apps mile: $names",
                                    success = false
                                )
                                JsonObject(
                                    mapOf(
                                        "status" to JsonPrimitive("ambiguous"),
                                        "query" to JsonPrimitive(launchResult.query),
                                        "matching_apps" to JsonArray(
                                            launchResult.candidates.map {
                                                JsonPrimitive("${it.appName} (${it.packageName})")
                                            }
                                        )
                                    )
                                )
                            }
                            is AppLaunchResult.NotFound -> {
                                toolLogs += ToolExecutionNote(
                                    toolName = "App Launcher",
                                    summary = "\"${launchResult.query}\" installed nahi mila",
                                    success = false
                                )
                                JsonObject(
                                    mapOf(
                                        "status" to JsonPrimitive("not_found"),
                                        "query" to JsonPrimitive(launchResult.query),
                                        "installed_examples" to JsonArray(
                                            launchResult.suggestions.map { JsonPrimitive(it.appName) }
                                        )
                                    )
                                )
                            }
                            is AppLaunchResult.Error -> {
                                toolLogs += ToolExecutionNote(
                                    toolName = "App Launcher",
                                    summary = launchResult.message,
                                    success = false
                                )
                                JsonObject(
                                    mapOf(
                                        "status" to JsonPrimitive("error"),
                                        "message" to JsonPrimitive(launchResult.message)
                                    )
                                )
                            }
                        }
                        functionResponseParts += FunctionResponsePart(call.name, json)
                    }

                    "list_installed_apps" -> {
                        val filter = call.args["filter"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val apps = appLauncher.getInstalledLaunchableApps().let { all ->
                            if (filter.isBlank()) all
                            else all.filter {
                                it.appName.contains(filter, ignoreCase = true) ||
                                    it.packageName.contains(filter, ignoreCase = true)
                            }
                        }
                        toolLogs += ToolExecutionNote(
                            toolName = "Installed Apps",
                            summary = "${apps.size} apps mile",
                            success = true
                        )
                        val json = JsonObject(
                            mapOf(
                                "count" to JsonPrimitive(apps.size),
                                "apps" to JsonArray(apps.take(30).map { JsonPrimitive(it.appName) })
                            )
                        )
                        functionResponseParts += FunctionResponsePart(call.name, json)
                    }
                }
            }

            onStatusUpdate("thinking")
            val responseContent = content("user") {
                functionResponseParts.forEach { part(it) }
            }
            currentResponse = runChatWithFallback { chat ->
                chat.sendMessage(responseContent)
            }
        }

        val finalText = currentResponse.text?.trim().orEmpty()
            .ifBlank { "Kaam poora ho gaya hai. Kya main aur kuch madad karoon?" }

        syncHistoryFromChat()
        return AgentTurnResult.Completed(replyText = finalText, toolLogs = toolLogs)
    }

    private suspend fun runChatWithFallback(
        block: suspend (Chat) -> GenerateContentResponse
    ): GenerateContentResponse {
        val currentChat = activeChat ?: run {
            val model = if (activeModelIsFallback) fallbackModel else primaryModel
            model.startChat(history = chatHistory.toList()).also { activeChat = it }
        }

        if (activeModelIsFallback) {
            return withTimeout(FALLBACK_TIMEOUT_MS) { block(currentChat) }
        }

        try {
            val response = withTimeout(PRIMARY_TIMEOUT_MS) { block(currentChat) }
            syncHistoryFromChat()
            return response
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; failing over", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model transient failure; failing over to flash-lite", e)
        }

        activeModelIsFallback = true
        val fallbackChat = fallbackModel.startChat(history = chatHistory.toList())
        activeChat = fallbackChat
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackChat) }
    }

    private fun syncHistoryFromChat() {
        val chat = activeChat ?: return
        chatHistory.clear()
        chatHistory.addAll(chat.history)
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }
}
