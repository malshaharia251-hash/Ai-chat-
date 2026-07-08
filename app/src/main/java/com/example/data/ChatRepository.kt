package com.example.data

import com.example.data.api.Content
import com.example.data.api.GenerateContentRequest
import com.example.data.api.Part
import com.example.data.api.RetrofitClient
import com.example.data.local.ChatDao
import com.example.data.local.ChatMessage
import com.example.data.local.ChatSession
import kotlinx.coroutines.flow.Flow
import java.util.UUID

class ChatRepository(
    private val chatDao: ChatDao,
    private val apiKey: String
) {
    fun getAllSessions(): Flow<List<ChatSession>> = chatDao.getAllSessionsFlow()

    fun getMessagesForSession(sessionId: String): Flow<List<ChatMessage>> =
        chatDao.getMessagesForSessionFlow(sessionId)

    suspend fun getSessionById(sessionId: String): ChatSession? =
        chatDao.getSessionById(sessionId)

    suspend fun createNewSession(title: String, personaId: String): ChatSession {
        val session = ChatSession(
            id = UUID.randomUUID().toString(),
            title = title,
            personaId = personaId,
            lastActiveTimestamp = System.currentTimeMillis()
        )
        chatDao.insertSession(session)
        return session
    }

    suspend fun insertMessage(message: ChatMessage): Long {
        return chatDao.insertMessage(message)
    }

    suspend fun updateSessionActivity(sessionId: String, title: String) {
        chatDao.updateSessionActivity(sessionId, title, System.currentTimeMillis())
    }

    suspend fun updateMessageStatus(messageId: Long, status: String) {
        chatDao.updateMessageStatus(messageId, status)
    }

    suspend fun deleteSession(sessionId: String) {
        chatDao.deleteMessagesForSession(sessionId)
        chatDao.deleteSessionById(sessionId)
    }

    suspend fun clearAll() {
        chatDao.clearAllMessages()
        chatDao.clearAllSessions()
    }

    suspend fun generateResponse(
        modelName: String,
        systemInstructionText: String?,
        history: List<ChatMessage>
    ): String {
        // Convert local history messages (only successfully sent messages) to request format
        val apiContents = history
            .filter { it.status == "SENT" }
            .map { msg ->
                Content(
                    role = if (msg.role == "user") "user" else "model",
                    parts = listOf(Part(text = msg.content))
                )
            }

        val systemInstruction = systemInstructionText?.let {
            Content(parts = listOf(Part(text = it)))
        }

        val request = GenerateContentRequest(
            contents = apiContents,
            systemInstruction = systemInstruction
        )

        val response = RetrofitClient.service.generateContent(modelName, apiKey, request)
        return response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text
            ?: throw Exception("Empty response received from the model.")
    }
}
