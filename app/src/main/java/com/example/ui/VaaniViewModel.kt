package com.example.ui

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.agent.AgentTurnResult
import com.example.agent.LiveSessionState
import com.example.agent.ToolExecutionNote
import com.example.agent.VaaniAgentEngine
import com.example.agent.VaaniLiveManager
import com.example.data.YaadShaktiRepository
import com.example.model.AgentStatus
import com.example.model.ChatMessage
import com.example.model.InstalledAppInfo
import com.example.model.MemoryNote
import com.example.model.MessageRole
import com.example.model.PendingInstagramConfirmation
import com.example.tools.AppLaunchResult
import com.example.tools.InstagramAssistant
import com.example.tools.MobileAppLauncher
import com.example.voice.VoiceManager
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "VaaniViewModel"
private const val STOP_TIMEOUT_MILLIS = 5000L

sealed interface MemoryUiState {
    data object Loading : MemoryUiState
    data class Success(val items: List<MemoryNote>) : MemoryUiState
    data class Error(val message: String) : MemoryUiState
}

data class VaaniUiState(
    val status: AgentStatus = AgentStatus.TAIYAAR,
    val messages: List<ChatMessage> = emptyList(),
    val inputText: String = "",
    val isTtsEnabled: Boolean = true,
    val speechLocaleTag: String = "hi-IN",
    val partialTranscript: String = "",
    val rmsLevel: Float = 0f,
    val pendingConfirmation: PendingInstagramConfirmation? = null,
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val isBusy: Boolean = false,
    val syncError: String? = null,
    val liveState: LiveSessionState = LiveSessionState.Idle
)

class VaaniViewModel(
    private val currentUserId: String,
    private val repository: YaadShaktiRepository,
    private val appLauncher: MobileAppLauncher,
    private val instagramAssistant: InstagramAssistant,
    appContext: Context
) : ViewModel() {

    private val agentEngine = VaaniAgentEngine(
        currentUserId = currentUserId,
        repository = repository,
        appLauncher = appLauncher,
        instagramAssistant = instagramAssistant
    )

    private val liveManager = VaaniLiveManager(
        currentUserId = currentUserId,
        repository = repository,
        appLauncher = appLauncher,
        onInstagramConfirmationRequested = { confirmation ->
            _uiState.update {
                it.copy(
                    pendingConfirmation = confirmation,
                    status = AgentStatus.PUSHTI_ZAROORI
                )
            }
        },
        onToolExecuted = { note ->
            appendToolNotes(listOf(note))
        },
        onLiveTurnCompleted = { userText, assistantText ->
            if (userText.isNotBlank()) {
                appendAndSaveMessage(MessageRole.USER, userText)
            }
            if (assistantText.isNotBlank()) {
                appendAndSaveMessage(MessageRole.ASSISTANT, assistantText)
            }
        }
    )

    private val _uiState = MutableStateFlow(VaaniUiState())
    val uiState: StateFlow<VaaniUiState> = _uiState.asStateFlow()

    val memoryState: StateFlow<MemoryUiState> = repository.observeMemories(currentUserId)
        .map<List<MemoryNote>, MemoryUiState> { memories ->
            agentEngine.updateMemories(memories)
            liveManager.updateMemories(memories)
            MemoryUiState.Success(memories)
        }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing Yaad Shakti memories", rootError)
            emit(MemoryUiState.Error(rootError.message ?: "Yaad Shakti load karne mein error aaya"))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = MemoryUiState.Loading
        )

    private val voiceManager: VoiceManager = VoiceManager(
        context = appContext,
        onSpeechResult = { recognized ->
            submitUserPrompt(recognized)
        },
        onSpeechError = { errorMsg ->
            appendAndSaveMessage(MessageRole.ERROR, errorMsg)
            _uiState.update { it.copy(status = AgentStatus.TAIYAAR) }
        },
        onSpeakingFinished = {
            _uiState.update { state ->
                if (state.status == AgentStatus.BOL_RAHA_HOON) {
                    state.copy(status = AgentStatus.TAIYAAR)
                } else state
            }
        }
    )

    init {
        viewModelScope.launch {
            val apps = appLauncher.getInstalledLaunchableApps()
            _uiState.update { it.copy(installedApps = apps) }
        }

        // Observe persisted chat history in Firestore so Vaani remembers past conversations
        viewModelScope.launch {
            repository.observeMessages(currentUserId)
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val rootError = firestoreError ?: error
                    Log.w(TAG, "Error observing chat history", rootError)
                    _uiState.update { it.copy(syncError = rootError.message) }
                }
                .collect { saved ->
                    agentEngine.seedHistoryIfNeeded(saved)
                    val mapped = saved.map { item ->
                        val role = MessageRole.entries.firstOrNull { it.name == item.role } ?: MessageRole.ASSISTANT
                        ChatMessage(
                            id = item.id,
                            role = role,
                            text = item.text,
                            timestampMs = item.createdAt?.toDate()?.time ?: System.currentTimeMillis(),
                            toolName = item.toolName,
                            toolSuccess = item.toolSuccess
                        )
                    }
                    _uiState.update { it.copy(messages = mapped, syncError = null) }
                }
        }

        viewModelScope.launch {
            combine(
                voiceManager.isListening,
                voiceManager.isSpeaking,
                voiceManager.partialText,
                voiceManager.rmsLevel,
                liveManager.state
            ) { listening, speaking, partial, rms, live ->
                VoiceAndLiveSnapshot(listening, speaking, partial, rms, live)
            }.collect { (listening, speaking, partial, rms, live) ->
                _uiState.update { state ->
                    val nextStatus = when {
                        state.pendingConfirmation != null -> AgentStatus.PUSHTI_ZAROORI
                        live is LiveSessionState.Connecting -> AgentStatus.LIVE_CONNECTING
                        live is LiveSessionState.Active -> AgentStatus.LIVE_CONNECTED
                        listening -> AgentStatus.SUN_RAHA_HOON
                        speaking -> AgentStatus.BOL_RAHA_HOON
                        state.isBusy -> state.status
                        else -> AgentStatus.TAIYAAR
                    }
                    state.copy(
                        status = nextStatus,
                        partialTranscript = partial,
                        rmsLevel = rms,
                        liveState = live
                    )
                }
            }
        }
    }

    fun onInputTextChange(newValue: String) {
        _uiState.update { it.copy(inputText = newValue) }
    }

    fun toggleTts() {
        val next = !_uiState.value.isTtsEnabled
        if (!next) voiceManager.stopSpeaking()
        _uiState.update { it.copy(isTtsEnabled = next) }
    }

    fun toggleSpeechLocale() {
        _uiState.update { state ->
            val nextLocale = if (state.speechLocaleTag == "hi-IN") "en-IN" else "hi-IN"
            state.copy(speechLocaleTag = nextLocale)
        }
    }

    fun startLiveSession() {
        voiceManager.stopListening()
        voiceManager.stopSpeaking()
        val memories = (memoryState.value as? MemoryUiState.Success)?.items ?: emptyList()
        liveManager.startSession(viewModelScope, memories)
    }

    fun stopLiveSession() {
        liveManager.stopSession(viewModelScope)
    }

    fun sendTextInLive(text: String) {
        liveManager.sendTextDuringLive(viewModelScope, text)
    }

    fun startVoiceInput() {
        if (liveManager.state.value !is LiveSessionState.Idle) {
            liveManager.stopSession(viewModelScope)
        }
        if (voiceManager.isListening.value) {
            voiceManager.stopListening()
            return
        }
        voiceManager.startListening(_uiState.value.speechLocaleTag)
    }

    fun stopVoiceOutput() {
        voiceManager.stopSpeaking()
        _uiState.update {
            if (it.status == AgentStatus.BOL_RAHA_HOON) it.copy(status = AgentStatus.TAIYAAR) else it
        }
    }

    fun sendCurrentInput() {
        val prompt = _uiState.value.inputText.trim()
        if (prompt.isEmpty() || _uiState.value.isBusy) return
        _uiState.update { it.copy(inputText = "") }
        submitUserPrompt(prompt)
    }

    fun submitUserPrompt(prompt: String) {
        val clean = prompt.trim()
        if (clean.isBlank() || _uiState.value.isBusy) return

        if (liveManager.state.value !is LiveSessionState.Idle) {
            liveManager.stopSession(viewModelScope)
        }
        voiceManager.stopSpeaking()
        appendAndSaveMessage(MessageRole.USER, clean)
        _uiState.update { it.copy(isBusy = true, status = AgentStatus.SOCH_RAHA_HOON) }

        viewModelScope.launch {
            try {
                val turnResult = agentEngine.sendUserMessage(clean) { statusKey ->
                    val mapped = when (statusKey) {
                        "app_opening" -> AgentStatus.APP_KHOL_RAHA_HOON
                        else -> AgentStatus.SOCH_RAHA_HOON
                    }
                    _uiState.update { it.copy(status = mapped) }
                }
                handleAgentTurnResult(turnResult)
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Gemini request timed out", e)
                appendAndSaveMessage(
                    MessageRole.ERROR,
                    "Jawab milne mein samay zyada lag gaya. Kripya internet check karke dobara koshish karein."
                )
                _uiState.update { it.copy(isBusy = false, status = AgentStatus.TAIYAAR) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Agent turn failed", e)
                appendAndSaveMessage(
                    MessageRole.ERROR,
                    "AI se sampark mein error aaya: ${e.localizedMessage ?: "Unknown error"}"
                )
                _uiState.update { it.copy(isBusy = false, status = AgentStatus.TAIYAAR) }
            }
        }
    }

    fun confirmInstagramAction(editedComment: String) {
        val pending = _uiState.value.pendingConfirmation ?: return
        _uiState.update {
            it.copy(
                pendingConfirmation = null,
                isBusy = true,
                status = AgentStatus.APP_KHOL_RAHA_HOON
            )
        }

        viewModelScope.launch {
            try {
                val result = agentEngine.resolveInstagramConfirmation(
                    confirmed = true,
                    editedCommentText = editedComment.trim().ifBlank { pending.commentText },
                    confirmation = pending
                ) { statusKey ->
                    val mapped = if (statusKey == "app_opening") AgentStatus.APP_KHOL_RAHA_HOON else AgentStatus.SOCH_RAHA_HOON
                    _uiState.update { it.copy(status = mapped) }
                }
                handleAgentTurnResult(result)
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Confirmation follow-up timed out", e)
                appendAndSaveMessage(MessageRole.ERROR, "Confirmation ke baad timeout ho gaya.")
                _uiState.update { it.copy(isBusy = false, status = AgentStatus.TAIYAAR) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Confirmation execution failed", e)
                appendAndSaveMessage(MessageRole.ERROR, e.localizedMessage ?: "Instagram action fail hua.")
                _uiState.update { it.copy(isBusy = false, status = AgentStatus.TAIYAAR) }
            }
        }
    }

    fun cancelInstagramAction() {
        val pending = _uiState.value.pendingConfirmation ?: return
        _uiState.update {
            it.copy(
                pendingConfirmation = null,
                isBusy = true,
                status = AgentStatus.SOCH_RAHA_HOON
            )
        }

        viewModelScope.launch {
            try {
                val result = agentEngine.resolveInstagramConfirmation(
                    confirmed = false,
                    editedCommentText = pending.commentText,
                    confirmation = pending
                ) {
                    _uiState.update { it.copy(status = AgentStatus.SOCH_RAHA_HOON) }
                }
                handleAgentTurnResult(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Cancel resolution failed", e)
                appendAndSaveMessage(MessageRole.ASSISTANT, "Theek hai, Instagram comment radd kar diya gaya hai.")
                _uiState.update { it.copy(isBusy = false, status = AgentStatus.TAIYAAR) }
            }
        }
    }

    fun addManualMemory(content: String, category: String) {
        if (content.isBlank()) return
        viewModelScope.launch {
            val result = repository.addMemory(currentUserId, content, category)
            result.onFailure { err ->
                _uiState.update { it.copy(syncError = err.localizedMessage ?: "Memory save nahi ho saki") }
            }
        }
    }

    fun deleteManualMemory(memoryId: String) {
        viewModelScope.launch {
            val result = repository.deleteMemory(currentUserId, memoryId)
            result.onFailure { err ->
                _uiState.update { it.copy(syncError = err.localizedMessage ?: "Memory delete nahi ho saki") }
            }
        }
    }

    fun launchAppDirectly(app: InstalledAppInfo) {
        viewModelScope.launch {
            _uiState.update { it.copy(status = AgentStatus.APP_KHOL_RAHA_HOON) }
            val result = appLauncher.launchPackage(app.packageName, app.appName)
            when (result) {
                is AppLaunchResult.Launched -> {
                    appendToolNotes(
                        listOf(ToolExecutionNote("App Launcher", "${app.appName} khol diya", true))
                    )
                    val spoken = "${app.appName} khol diya gaya hai."
                    appendAndSaveMessage(MessageRole.ASSISTANT, spoken)
                    if (_uiState.value.isTtsEnabled) {
                        voiceManager.speak(spoken)
                    } else {
                        _uiState.update { it.copy(status = AgentStatus.TAIYAAR) }
                    }
                }
                is AppLaunchResult.Error -> {
                    appendAndSaveMessage(MessageRole.ERROR, result.message)
                    _uiState.update { it.copy(status = AgentStatus.TAIYAAR) }
                }
                else -> {
                    _uiState.update { it.copy(status = AgentStatus.TAIYAAR) }
                }
            }
        }
    }

    fun refreshInstalledApps() {
        viewModelScope.launch {
            val apps = appLauncher.getInstalledLaunchableApps()
            _uiState.update { it.copy(installedApps = apps) }
        }
    }

    fun clearConversation() {
        liveManager.stopSession(viewModelScope)
        voiceManager.stopSpeaking()
        agentEngine.clearSession()
        _uiState.update {
            it.copy(
                pendingConfirmation = null,
                isBusy = false,
                status = AgentStatus.TAIYAAR
            )
        }
        viewModelScope.launch {
            repository.clearMessages(currentUserId)
        }
    }

    private fun handleAgentTurnResult(turnResult: AgentTurnResult) {
        when (turnResult) {
            is AgentTurnResult.Completed -> {
                appendToolNotes(turnResult.toolLogs)
                appendAndSaveMessage(MessageRole.ASSISTANT, turnResult.replyText)
                _uiState.update { it.copy(isBusy = false) }
                if (_uiState.value.isTtsEnabled) {
                    _uiState.update { it.copy(status = AgentStatus.BOL_RAHA_HOON) }
                    voiceManager.speak(turnResult.replyText)
                } else {
                    _uiState.update { it.copy(status = AgentStatus.TAIYAAR) }
                }
            }
            is AgentTurnResult.AwaitingInstagramConfirmation -> {
                appendToolNotes(turnResult.toolLogs)
                val promptSpeak = "Kripya screen par Instagram comment ki pushti karein."
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        pendingConfirmation = turnResult.confirmation,
                        status = AgentStatus.PUSHTI_ZAROORI
                    )
                }
                if (_uiState.value.isTtsEnabled) {
                    voiceManager.speak(promptSpeak)
                }
            }
        }
    }

    private fun appendToolNotes(notes: List<ToolExecutionNote>) {
        notes.forEach { note ->
            appendAndSaveMessage(
                role = MessageRole.TOOL,
                text = note.summary,
                toolName = note.toolName,
                toolSuccess = note.success
            )
        }
    }

    private fun appendAndSaveMessage(
        role: MessageRole,
        text: String,
        toolName: String? = null,
        toolSuccess: Boolean? = null
    ) {
        viewModelScope.launch {
            repository.saveMessage(
                userId = currentUserId,
                role = role,
                text = text,
                toolName = toolName,
                toolSuccess = toolSuccess
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        liveManager.releaseSynchronously()
        voiceManager.release()
    }

    private data class VoiceAndLiveSnapshot(
        val listening: Boolean,
        val speaking: Boolean,
        val partial: String,
        val rms: Float,
        val live: LiveSessionState
    )
}
