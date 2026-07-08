package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.data.ChatRepository
import com.example.data.Persona
import com.example.data.Personas
import com.example.data.local.AppDatabase
import com.example.data.local.ChatMessage
import com.example.data.local.ChatSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

class ChatViewModel(
    application: Application,
    private val repository: ChatRepository
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    init {
        // Verify API key configuration
        val rawKey = BuildConfig.GEMINI_API_KEY
        val keyIsMissing = rawKey.isEmpty() || rawKey == "MY_GEMINI_API_KEY"
        _uiState.update { it.copy(isApiKeyMissing = keyIsMissing) }

        // Start observing chat sessions
        viewModelScope.launch(Dispatchers.IO) {
            repository.getAllSessions().collectLatest { sessionList ->
                _uiState.update { state ->
                    state.copy(sessions = sessionList)
                }
                
                // If there's an active session, make sure it's kept in sync, or auto-select first
                val currentActive = _uiState.value.activeSession
                if (currentActive != null) {
                    val updatedActive = sessionList.find { it.id == currentActive.id }
                    if (updatedActive != null) {
                        _uiState.update { it.copy(activeSession = updatedActive) }
                    }
                } else if (sessionList.isNotEmpty()) {
                    selectSession(sessionList.first())
                }
            }
        }
    }

    fun selectPersona(persona: Persona) {
        _uiState.update { it.copy(selectedPersona = persona) }
    }

    fun selectModel(model: String) {
        _uiState.update { it.copy(selectedModel = model) }
    }

    fun selectSession(session: ChatSession) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    activeSession = session,
                    selectedPersona = Personas.getById(session.personaId)
                )
            }
            // Observe messages for this session
            repository.getMessagesForSession(session.id).collectLatest { messageList ->
                // Ensure this is still the active session we care about
                if (_uiState.value.activeSession?.id == session.id) {
                    _uiState.update { it.copy(messages = messageList) }
                }
            }
        }
    }

    fun createNewSession(persona: Persona) {
        viewModelScope.launch(Dispatchers.IO) {
            val title = "New Chat (${persona.name})"
            val session = repository.createNewSession(title, persona.id)
            
            // Add a friendly greeting as the first message
            val greeting = ChatMessage(
                sessionId = session.id,
                role = "model",
                content = persona.initialGreeting,
                timestamp = System.currentTimeMillis() - 1000,
                status = "SENT"
            )
            repository.insertMessage(greeting)
            
            _uiState.update {
                it.copy(
                    activeSession = session,
                    selectedPersona = persona
                )
            }
            
            // Observe the messages for this new session
            repository.getMessagesForSession(session.id).collectLatest { messageList ->
                if (_uiState.value.activeSession?.id == session.id) {
                    _uiState.update { it.copy(messages = messageList) }
                }
            }
        }
    }

    fun deleteSession(session: ChatSession) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteSession(session.id)
            if (_uiState.value.activeSession?.id == session.id) {
                _uiState.update { it.copy(activeSession = null, messages = emptyList()) }
            }
        }
    }

    fun clearAllConversations() {
        viewModelScope.launch(Dispatchers.IO) {
            repository.clearAll()
            _uiState.update {
                it.copy(
                    activeSession = null,
                    messages = emptyList()
                )
            }
        }
    }

    fun sendMessage(text: String) {
        if (text.trim().isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            var session = _uiState.value.activeSession
            val persona = _uiState.value.selectedPersona

            // 1. Create a session if none is active
            if (session == null) {
                val title = if (text.length > 25) text.take(22) + "..." else text
                session = repository.createNewSession(title, persona.id)
                _uiState.update { it.copy(activeSession = session) }
            }

            // 2. Insert user message locally in SENDING state
            val userMsg = ChatMessage(
                sessionId = session.id,
                role = "user",
                content = text,
                status = "SENDING"
            )
            val userMsgId = repository.insertMessage(userMsg)

            // 3. Update session's active timestamp and potentially title
            val currentSessionTitle = session.title
            val isDefaultTitle = currentSessionTitle.startsWith("New Chat")
            val newTitle = if (isDefaultTitle) {
                if (text.length > 25) text.take(22) + "..." else text
            } else {
                currentSessionTitle
            }
            repository.updateSessionActivity(session.id, newTitle)

            // 4. Mark user message as SENT to proceed with API call
            repository.updateMessageStatus(userMsgId, "SENT")

            // 5. Trigger API Call
            _uiState.update { it.copy(isGenerating = true, error = null) }
            
            try {
                // Read fresh messages list for history
                val messagesHistory = _uiState.value.messages + userMsg.copy(id = userMsgId, status = "SENT")
                
                val modelResponseText = repository.generateResponse(
                    modelName = _uiState.value.selectedModel,
                    systemInstructionText = persona.systemInstruction,
                    history = messagesHistory
                )

                val modelMsg = ChatMessage(
                    sessionId = session.id,
                    role = "model",
                    content = modelResponseText,
                    status = "SENT"
                )
                repository.insertMessage(modelMsg)
            } catch (e: Exception) {
                repository.updateMessageStatus(userMsgId, "ERROR")
                _uiState.update { it.copy(error = e.message ?: "Unknown error occurred.") }
            } finally {
                _uiState.update { it.copy(isGenerating = false) }
            }
        }
    }

    fun retryFailedMessage(failedMessage: ChatMessage) {
        if (failedMessage.role != "user") return
        
        viewModelScope.launch(Dispatchers.IO) {
            val session = _uiState.value.activeSession ?: return@launch
            
            // Set user message back to SENDING status
            repository.updateMessageStatus(failedMessage.id, "SENDING")
            _uiState.update { it.copy(isGenerating = true, error = null) }
            
            try {
                // Fetch the list of historical messages prior to this one, and append this one as SENT
                val history = _uiState.value.messages.map { 
                    if (it.id == failedMessage.id) it.copy(status = "SENT") else it 
                }
                
                // Mark user message as SENT in database to indicate it succeeded
                repository.updateMessageStatus(failedMessage.id, "SENT")

                val modelResponseText = repository.generateResponse(
                    modelName = _uiState.value.selectedModel,
                    systemInstructionText = _uiState.value.selectedPersona.systemInstruction,
                    history = history
                )

                val modelMsg = ChatMessage(
                    sessionId = session.id,
                    role = "model",
                    content = modelResponseText,
                    status = "SENT"
                )
                repository.insertMessage(modelMsg)
            } catch (e: Exception) {
                repository.updateMessageStatus(failedMessage.id, "ERROR")
                _uiState.update { it.copy(error = e.message ?: "Unknown error occurred.") }
            } finally {
                _uiState.update { it.copy(isGenerating = false) }
            }
        }
    }
}

data class ChatUiState(
    val sessions: List<ChatSession> = emptyList(),
    val activeSession: ChatSession? = null,
    val messages: List<ChatMessage> = emptyList(),
    val isGenerating: Boolean = false,
    val selectedPersona: Persona = Personas.list.first(),
    val selectedModel: String = "gemini-3.5-flash",
    val isApiKeyMissing: Boolean = false,
    val error: String? = null
)

class ChatViewModelFactory(private val application: Application) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(ChatViewModel::class.java)) {
            val database = AppDatabase.getDatabase(application)
            val apiKey = BuildConfig.GEMINI_API_KEY
            val repository = ChatRepository(database.chatDao(), apiKey)
            @Suppress("UNCHECKED_CAST")
            return ChatViewModel(application, repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
