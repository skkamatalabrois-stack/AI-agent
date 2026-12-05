package com.example.agent

import android.util.Log
import com.example.data.YaadShaktiRepository
import com.example.model.MemoryNote
import com.example.model.PendingInstagramConfirmation
import com.example.tools.AppLaunchResult
import com.example.tools.MobileAppLauncher
import com.google.firebase.Firebase
import com.google.firebase.ai.LiveGenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.AudioTranscriptionConfig
import com.google.firebase.ai.type.FunctionCallPart
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.LiveSession
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.SpeechConfig
import com.google.firebase.ai.type.Voice
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.liveAudioConversationConfig
import com.google.firebase.ai.type.liveGenerationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "VaaniLiveManager"
private const val PRIMARY_LIVE_MODEL = "gemini-3.1-flash-live-preview"
private const val FALLBACK_LIVE_MODEL = "gemini-2.5-flash-native-audio-preview-12-2025"
private const val LIVE_CONNECT_TIMEOUT_MS = 20_000L
private const val TOOL_EXECUTION_TIMEOUT_MS = 10_000L

sealed interface LiveSessionState {
    data object Idle : LiveSessionState
    data object Connecting : LiveSessionState
    data class Active(
        val modelName: String,
        val userTranscript: String = "",
        val modelTranscript: String = "",
        val lastToolNote: String = "",
        val serverWarning: String? = null
    ) : LiveSessionState

    data class Error(val message: String) : LiveSessionState
}

@OptIn(PublicPreviewAPI::class)
class VaaniLiveManager(
    private val currentUserId: String,
    private val repository: YaadShaktiRepository,
    private val appLauncher: MobileAppLauncher,
    private val onInstagramConfirmationRequested: (PendingInstagramConfirmation) -> Unit,
    private val onToolExecuted: (ToolExecutionNote) -> Unit,
    private val onLiveTurnCompleted: (userText: String, assistantText: String) -> Unit
) {
    private val _state = MutableStateFlow<LiveSessionState>(LiveSessionState.Idle)
    val state: StateFlow<LiveSessionState> = _state.asStateFlow()

    private var activeSession: LiveSession? = null
    private var connectJob: Job? = null

    private val userTranscriptBuffer = StringBuilder()
    private val modelTranscriptBuffer = StringBuilder()
    private var latestMemoriesSnapshot: List<MemoryNote> = emptyList()

    fun updateMemories(memories: List<MemoryNote>) {
        latestMemoriesSnapshot = memories
    }

    private fun buildLiveModel(modelName: String, memories: List<MemoryNote>): LiveGenerativeModel {
        val memoryContext = if (memories.isEmpty()) {
            "No saved memories yet."
        } else {
            memories.takeLast(25).joinToString("; ") { "[${it.category}] ${it.content}" }
        }

        val liveSystemInstruction = content {
            text(
                """
                You are Vaani AI Live, a real-time, natural, two-way voice assistant on Android with persistent Yaad Shakti (long-term memory).
                Speak naturally in warm Hinglish (or match the user's Hindi/English language) with concise, friendly spoken responses.
                Saved Yaad Shakti context for this user: $memoryContext
                
                Available tools:
                - `open_any_mobile_app`: Open any installed app on the user's phone by name or alias.
                - `list_installed_apps`: Check installed apps on the phone.
                - `save_memory`, `recall_memories`, `forget_memory`: Manage the user's Yaad Shakti memories.
                - `comment_on_instagram_video`: Opens a confirmation dialog on screen before preparing an Instagram comment.
                
                Honesty rule: If the user asks to generate a video (e.g. a 10-minute video), clearly and politely explain that video generation is not supported on this device/SDK—never pretend to create a video.
                """.trimIndent()
            )
        }

        return Firebase.ai(backend = GenerativeBackend.googleAI()).liveModel(
            modelName = modelName,
            generationConfig = liveGenerationConfig {
                responseModality = ResponseModality.AUDIO
                speechConfig = SpeechConfig(voice = Voice("AOEDE"))
                inputAudioTranscription = AudioTranscriptionConfig()
                outputAudioTranscription = AudioTranscriptionConfig()
            },
            tools = VaaniToolDeclarations.allTools,
            systemInstruction = liveSystemInstruction
        )
    }

    fun startSession(scope: CoroutineScope, memories: List<MemoryNote>) {
        latestMemoriesSnapshot = memories
        connectJob?.cancel()
        connectJob = scope.launch {
            closeSessionInternal()
            userTranscriptBuffer.clear()
            modelTranscriptBuffer.clear()
            _state.value = LiveSessionState.Connecting

            try {
                val (session, connectedModel) = connectWithFallback(memories)
                activeSession = session

                val audioConfig = liveAudioConversationConfig {
                    enableInterruptions = true
                    functionCallHandler = { call -> handleToolCall(call) }
                    transcriptHandler = { input, output ->
                        val inDelta = input?.text.orEmpty()
                        val outDelta = output?.text.orEmpty()

                        if (inDelta.isNotEmpty()) {
                            // If model had finished speaking and user starts a new utterance, flush previous turn
                            if (modelTranscriptBuffer.isNotEmpty()) {
                                flushTranscriptTurn()
                            }
                            userTranscriptBuffer.append(inDelta)
                        }
                        if (outDelta.isNotEmpty()) {
                            modelTranscriptBuffer.append(outDelta)
                        }

                        _state.update { current ->
                            if (current is LiveSessionState.Active) {
                                current.copy(
                                    userTranscript = userTranscriptBuffer.toString().trim(),
                                    modelTranscript = modelTranscriptBuffer.toString().trim()
                                )
                            } else current
                        }
                    }
                    goAwayHandler = { goAway ->
                        val secondsLeft = goAway.timeLeft?.inWholeSeconds
                        val warningText = if (secondsLeft != null) {
                            "Live session ${secondsLeft}s mein samapt hone wala hai."
                        } else {
                            "Server ne Live session samapt karne ka sanket bheja hai."
                        }
                        _state.update { current ->
                            if (current is LiveSessionState.Active) {
                                current.copy(serverWarning = warningText)
                            } else current
                        }
                    }
                }

                session.startAudioConversation(audioConfig)
                _state.value = LiveSessionState.Active(modelName = connectedModel)
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    closeSessionInternal()
                    _state.value = LiveSessionState.Idle
                }
                throw e
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Gemini Live connection timed out", e)
                withContext(NonCancellable) { closeSessionInternal() }
                _state.value = LiveSessionState.Error(
                    "Gemini Live se judne mein samay zyada lag gaya. Internet check karke dobara koshish karein."
                )
            } catch (e: Exception) {
                Log.e(TAG, "Gemini Live failed to start", e)
                withContext(NonCancellable) { closeSessionInternal() }
                _state.value = LiveSessionState.Error(
                    mapLiveError(e)
                )
            }
        }
    }

    private suspend fun connectWithFallback(memories: List<MemoryNote>): Pair<LiveSession, String> {
        try {
            val primary = buildLiveModel(PRIMARY_LIVE_MODEL, memories)
            val session = withTimeout(LIVE_CONNECT_TIMEOUT_MS) { primary.connect() }
            return session to PRIMARY_LIVE_MODEL
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!shouldFallbackOnConnectError(e)) {
                throw e
            }
            Log.w(TAG, "Primary Live model ($PRIMARY_LIVE_MODEL) failed; falling back to $FALLBACK_LIVE_MODEL", e)
        }

        val fallback = buildLiveModel(FALLBACK_LIVE_MODEL, memories)
        val fallbackSession = withTimeout(LIVE_CONNECT_TIMEOUT_MS) { fallback.connect() }
        return fallbackSession to FALLBACK_LIVE_MODEL
    }

    private fun shouldFallbackOnConnectError(e: Exception): Boolean {
        if (e is TimeoutCancellationException || e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        val msg = e.message.orEmpty().lowercase()
        if ("app check" in msg || "403" in msg || "401" in msg || "permission" in msg) {
            return false
        }
        if (e is ServerException) return true
        return "not found" in msg || "unsupported" in msg || "unavailable" in msg || "404" in msg || "429" in msg || "503" in msg
    }

    fun sendTextDuringLive(scope: CoroutineScope, text: String) {
        val clean = text.trim()
        val session = activeSession ?: return
        if (clean.isEmpty() || session.isClosed()) return
        scope.launch {
            try {
                if (modelTranscriptBuffer.isNotEmpty() || userTranscriptBuffer.isNotEmpty()) {
                    flushTranscriptTurn()
                }
                userTranscriptBuffer.append(clean)
                _state.update { current ->
                    if (current is LiveSessionState.Active) {
                        current.copy(userTranscript = clean)
                    } else current
                }
                session.send(clean)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send text to LiveSession", e)
                _state.value = LiveSessionState.Error(mapLiveError(e))
            }
        }
    }

    fun stopSession(scope: CoroutineScope) {
        connectJob?.cancel()
        connectJob = null
        scope.launch {
            withContext(NonCancellable) {
                flushTranscriptTurn()
                closeSessionInternal()
                _state.value = LiveSessionState.Idle
            }
        }
    }

    fun releaseSynchronously() {
        connectJob?.cancel()
        connectJob = null
        val session = activeSession
        activeSession = null
        if (session != null) {
            try {
                session.stopAudioConversation()
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping audio conversation during release", e)
            }
        }
        _state.value = LiveSessionState.Idle
    }

    private suspend fun closeSessionInternal() {
        val session = activeSession ?: return
        activeSession = null
        try {
            session.stopAudioConversation()
        } catch (e: Exception) {
            Log.w(TAG, "stopAudioConversation warning", e)
        }
        try {
            if (!session.isClosed()) {
                session.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "LiveSession close warning", e)
        }
    }

    private fun flushTranscriptTurn() {
        val userText = userTranscriptBuffer.toString().trim()
        val modelText = modelTranscriptBuffer.toString().trim()
        userTranscriptBuffer.clear()
        modelTranscriptBuffer.clear()
        if (userText.isNotBlank() || modelText.isNotBlank()) {
            onLiveTurnCompleted(userText, modelText)
        }
    }

    private fun handleToolCall(call: FunctionCallPart): FunctionResponsePart {
        return runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(TOOL_EXECUTION_TIMEOUT_MS) {
                executeToolCallSuspend(call)
            } ?: FunctionResponsePart(
                call.name,
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "status" to kotlinx.serialization.json.JsonPrimitive("timeout"),
                        "message" to kotlinx.serialization.json.JsonPrimitive("Tool execution timed out.")
                    )
                )
            )
        }
    }

    private suspend fun executeToolCallSuspend(call: FunctionCallPart): FunctionResponsePart {
        val args = call.args
        fun arg(key: String): String {
            val element = args[key] as? kotlinx.serialization.json.JsonPrimitive ?: return ""
            return element.content
        }

        return when (call.name) {
            "open_any_mobile_app" -> {
                val appName = arg("app_name")
                val result = appLauncher.openApp(appName)
                val noteText: String
                val success: Boolean
                val payload = when (result) {
                    is AppLaunchResult.Launched -> {
                        noteText = "${result.appName} khol diya"
                        success = true
                        mapOf(
                            "status" to kotlinx.serialization.json.JsonPrimitive("launched"),
                            "app_name" to kotlinx.serialization.json.JsonPrimitive(result.appName),
                            "message" to kotlinx.serialization.json.JsonPrimitive(result.message)
                        )
                    }
                    is AppLaunchResult.Ambiguous -> {
                        val names = result.candidates.joinToString(", ") { it.appName }
                        noteText = "Milte-julte apps mile: $names"
                        success = false
                        mapOf(
                            "status" to kotlinx.serialization.json.JsonPrimitive("ambiguous"),
                            "matching_apps" to kotlinx.serialization.json.JsonArray(
                                result.candidates.map { kotlinx.serialization.json.JsonPrimitive(it.appName) }
                            )
                        )
                    }
                    is AppLaunchResult.NotFound -> {
                        noteText = "\"${result.query}\" installed nahi mila"
                        success = false
                        mapOf(
                            "status" to kotlinx.serialization.json.JsonPrimitive("not_found"),
                            "query" to kotlinx.serialization.json.JsonPrimitive(result.query)
                        )
                    }
                    is AppLaunchResult.Error -> {
                        noteText = result.message
                        success = false
                        mapOf(
                            "status" to kotlinx.serialization.json.JsonPrimitive("error"),
                            "message" to kotlinx.serialization.json.JsonPrimitive(result.message)
                        )
                    }
                }
                updateLiveToolNote("App Launcher: $noteText")
                onToolExecuted(ToolExecutionNote("Live App Launcher", noteText, success))
                FunctionResponsePart(call.name, kotlinx.serialization.json.JsonObject(payload))
            }

            "list_installed_apps" -> {
                val filter = arg("filter").trim()
                val apps = appLauncher.getInstalledLaunchableApps().let { all ->
                    if (filter.isBlank()) all
                    else all.filter {
                        it.appName.contains(filter, ignoreCase = true) ||
                            it.packageName.contains(filter, ignoreCase = true)
                    }
                }
                val noteText = "${apps.size} apps mile"
                updateLiveToolNote("Installed Apps: $noteText")
                onToolExecuted(ToolExecutionNote("Live Apps", noteText, true))
                FunctionResponsePart(
                    call.name,
                    kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "count" to kotlinx.serialization.json.JsonPrimitive(apps.size),
                            "apps" to kotlinx.serialization.json.JsonArray(
                                apps.take(25).map { kotlinx.serialization.json.JsonPrimitive(it.appName) }
                            )
                        )
                    )
                )
            }

            "save_memory" -> {
                val contentText = arg("content")
                val category = arg("category")
                val result = repository.addMemory(currentUserId, contentText, category)
                val payload = result.fold(
                    onSuccess = { saved ->
                        updateLiveToolNote("Yaad Shakti saved: ${saved.content}")
                        onToolExecuted(ToolExecutionNote("Yaad Shakti (Live)", "Save hua: ${saved.content}", true))
                        mapOf(
                            "status" to kotlinx.serialization.json.JsonPrimitive("saved"),
                            "content" to kotlinx.serialization.json.JsonPrimitive(saved.content)
                        )
                    },
                    onFailure = { err ->
                        val msg = err.localizedMessage ?: "Save failed"
                        updateLiveToolNote("Yaad Shakti error: $msg")
                        onToolExecuted(ToolExecutionNote("Yaad Shakti (Live)", msg, false))
                        mapOf(
                            "status" to kotlinx.serialization.json.JsonPrimitive("error"),
                            "message" to kotlinx.serialization.json.JsonPrimitive(msg)
                        )
                    }
                )
                FunctionResponsePart(call.name, kotlinx.serialization.json.JsonObject(payload))
            }

            "recall_memories" -> {
                val query = arg("query").trim()
                val filtered = if (query.isBlank()) {
                    latestMemoriesSnapshot
                } else {
                    latestMemoriesSnapshot.filter { it.content.contains(query, ignoreCase = true) }
                }
                updateLiveToolNote("Yaad Shakti: ${filtered.size} yaadein mili")
                FunctionResponsePart(
                    call.name,
                    kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "count" to kotlinx.serialization.json.JsonPrimitive(filtered.size),
                            "memories" to kotlinx.serialization.json.JsonArray(
                                filtered.map { kotlinx.serialization.json.JsonPrimitive("[${it.category}] ${it.content}") }
                            )
                        )
                    )
                )
            }

            "forget_memory" -> {
                val keyword = arg("keyword")
                val result = repository.deleteMemoriesByKeyword(currentUserId, keyword)
                val payload = result.fold(
                    onSuccess = { count ->
                        val note = if (count > 0) "$count yaad delete hui" else "Koi yaad nahi mili"
                        updateLiveToolNote("Yaad Shakti: $note")
                        onToolExecuted(ToolExecutionNote("Yaad Shakti (Live)", note, count > 0))
                        mapOf(
                            "status" to kotlinx.serialization.json.JsonPrimitive("completed"),
                            "deleted_count" to kotlinx.serialization.json.JsonPrimitive(count)
                        )
                    },
                    onFailure = { err ->
                        mapOf(
                            "status" to kotlinx.serialization.json.JsonPrimitive("error"),
                            "message" to kotlinx.serialization.json.JsonPrimitive(err.localizedMessage ?: "Delete failed")
                        )
                    }
                )
                FunctionResponsePart(call.name, kotlinx.serialization.json.JsonObject(payload))
            }

            "comment_on_instagram_video" -> {
                val confirmation = PendingInstagramConfirmation(
                    targetRelation = arg("target_relation").ifBlank { "Instagram Video" },
                    targetUsername = arg("target_username"),
                    videoIdentifier = arg("video_identifier"),
                    commentText = arg("comment_text")
                )
                onInstagramConfirmationRequested(confirmation)
                updateLiveToolNote("Instagram pushti dialog dikhaya gaya")
                FunctionResponsePart(
                    call.name,
                    kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "status" to kotlinx.serialization.json.JsonPrimitive("confirmation_dialog_shown_on_screen"),
                            "message" to kotlinx.serialization.json.JsonPrimitive(
                                "Confirmation popup is now shown on the user's screen. Ask the user to tap Confirm."
                            )
                        )
                    )
                )
            }

            else -> FunctionResponsePart(
                call.name,
                kotlinx.serialization.json.JsonObject(
                    mapOf("error" to kotlinx.serialization.json.JsonPrimitive("Unknown tool ${call.name}"))
                )
            )
        }
    }

    private fun updateLiveToolNote(note: String) {
        _state.update { current ->
            if (current is LiveSessionState.Active) {
                current.copy(lastToolNote = note)
            } else current
        }
    }

    private fun mapLiveError(e: Exception): String {
        val msg = e.localizedMessage.orEmpty()
        return when {
            "Permission" in e::class.java.simpleName || "RECORD_AUDIO" in msg ->
                "Gemini Live ke liye Microphone permission zaroori hai."
            "403" in msg || "app check" in msg.lowercase() ->
                "App Check / permission verification fail hui (403): $msg"
            else -> "Gemini Live error: ${msg.ifBlank { e::class.java.simpleName }}"
        }
    }
}
