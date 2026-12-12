package com.example.desktop.data.local

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

@Serializable
data class UserSession(
    val phoneNumber: String = "",
    val countryCode: String = "UZB",
    val displayName: String = "",
    val isLoggedIn: Boolean = false
)

data class CallHistoryEntity(
    val callId: String,
    val peerPhone: String,
    val peerName: String,
    val direction: String,
    val callType: String,
    val timestamp: Long,
    val durationSeconds: Long
)

data class SavedContactEntity(
    val phoneNumber: String,
    val displayName: String,
    val countryCode: String,
    val updatedAt: Long
)

data class ChatThreadEntity(
    val peerPhone: String,
    val peerName: String,
    val lastMessage: String,
    val lastTimestamp: Long,
    val unreadCount: Int
)

data class ChatMessageEntity(
    val id: String,
    val peerPhone: String,
    val senderPhone: String,
    val receiverPhone: String,
    val text: String,
    val timestamp: Long,
    val syncStatus: String
)

class DesktopLocalStore {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val appDir: File by lazy {
        val base = System.getenv("LOCALAPPDATA")
            ?.takeIf { it.isNotBlank() }
            ?: (System.getProperty("user.home") + File.separator + ".local" + File.separator + "share")
        File(base, "Aloqa").apply { mkdirs() }
    }

    private val sessionFile: File by lazy { File(appDir, "session.json") }
    private val dbFile: File by lazy { File(appDir, "aloqa_local.db") }
    private val dbLock = Any()
    private val connection: Connection by lazy {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").apply {
            createStatement().use { stmt ->
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS call_history (
                        callId TEXT PRIMARY KEY,
                        peerPhone TEXT NOT NULL,
                        peerName TEXT NOT NULL,
                        direction TEXT NOT NULL,
                        callType TEXT NOT NULL,
                        timestamp INTEGER NOT NULL,
                        durationSeconds INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS saved_contacts (
                        phoneNumber TEXT PRIMARY KEY,
                        displayName TEXT NOT NULL,
                        countryCode TEXT NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS chat_threads (
                        peerPhone TEXT PRIMARY KEY,
                        peerName TEXT NOT NULL,
                        lastMessage TEXT NOT NULL,
                        lastTimestamp INTEGER NOT NULL,
                        unreadCount INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS chat_messages (
                        id TEXT PRIMARY KEY,
                        peerPhone TEXT NOT NULL,
                        senderPhone TEXT NOT NULL,
                        receiverPhone TEXT NOT NULL,
                        text TEXT NOT NULL,
                        timestamp INTEGER NOT NULL,
                        syncStatus TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }
    }

    private val _sessionFlow = MutableStateFlow(readSessionSync())
    val sessionFlow: StateFlow<UserSession> = _sessionFlow.asStateFlow()

    private val _callHistory = MutableStateFlow<List<CallHistoryEntity>>(emptyList())
    val callHistory: StateFlow<List<CallHistoryEntity>> = _callHistory.asStateFlow()

    private val _savedContacts = MutableStateFlow<List<SavedContactEntity>>(emptyList())
    val savedContacts: StateFlow<List<SavedContactEntity>> = _savedContacts.asStateFlow()

    private val _chatThreads = MutableStateFlow<List<ChatThreadEntity>>(emptyList())
    val chatThreads: StateFlow<List<ChatThreadEntity>> = _chatThreads.asStateFlow()

    private val _allMessages = MutableStateFlow<List<ChatMessageEntity>>(emptyList())

    init {
        scope.launch {
            reloadAll()
        }
    }

    private fun readSessionSync(): UserSession {
        return try {
            if (!sessionFile.exists()) UserSession()
            else json.decodeFromString<UserSession>(sessionFile.readText())
        } catch (_: Exception) {
            UserSession()
        }
    }

    fun getSession(): UserSession = _sessionFlow.value

    suspend fun saveSession(phone: String, country: String, displayName: String) {
        val next = UserSession(
            phoneNumber = phone,
            countryCode = country,
            displayName = displayName,
            isLoggedIn = true
        )
        withContext(Dispatchers.IO) {
            sessionFile.writeText(json.encodeToString(next))
        }
        _sessionFlow.value = next
    }

    suspend fun clearSession() {
        val cleared = UserSession()
        withContext(Dispatchers.IO) {
            if (sessionFile.exists()) sessionFile.delete()
        }
        _sessionFlow.value = cleared
    }

    private fun reloadAll() {
        synchronized(dbLock) {
            _callHistory.value = queryCallHistorySync()
            _savedContacts.value = querySavedContactsSync()
            _chatThreads.value = queryChatThreadsSync()
            _allMessages.value = queryAllMessagesSync()
        }
    }

    fun observeMessagesForPeer(peerPhone: String): Flow<List<ChatMessageEntity>> {
        return _allMessages.map { list -> list.filter { it.peerPhone == peerPhone } }
    }

    suspend fun upsertCallHistory(entry: CallHistoryEntity) = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            connection.prepareStatement(
                """
                INSERT OR REPLACE INTO call_history
                (callId, peerPhone, peerName, direction, callType, timestamp, durationSeconds)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, entry.callId)
                ps.setString(2, entry.peerPhone)
                ps.setString(3, entry.peerName)
                ps.setString(4, entry.direction)
                ps.setString(5, entry.callType)
                ps.setLong(6, entry.timestamp)
                ps.setLong(7, entry.durationSeconds)
                ps.executeUpdate()
            }
            _callHistory.value = queryCallHistorySync()
        }
    }

    suspend fun deleteCallHistory(callId: String) = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            connection.prepareStatement("DELETE FROM call_history WHERE callId = ?").use { ps ->
                ps.setString(1, callId)
                ps.executeUpdate()
            }
            _callHistory.value = queryCallHistorySync()
        }
    }

    suspend fun getSavedContact(phone: String): SavedContactEntity? = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            connection.prepareStatement(
                "SELECT phoneNumber, displayName, countryCode, updatedAt FROM saved_contacts WHERE phoneNumber = ? LIMIT 1"
            ).use { ps ->
                ps.setString(1, phone)
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        SavedContactEntity(
                            phoneNumber = rs.getString(1),
                            displayName = rs.getString(2),
                            countryCode = rs.getString(3),
                            updatedAt = rs.getLong(4)
                        )
                    } else null
                }
            }
        }
    }

    suspend fun upsertSavedContact(contact: SavedContactEntity) = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            connection.prepareStatement(
                """
                INSERT OR REPLACE INTO saved_contacts
                (phoneNumber, displayName, countryCode, updatedAt)
                VALUES (?, ?, ?, ?)
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, contact.phoneNumber)
                ps.setString(2, contact.displayName)
                ps.setString(3, contact.countryCode)
                ps.setLong(4, contact.updatedAt)
                ps.executeUpdate()
            }
            _savedContacts.value = querySavedContactsSync()
        }
    }

    suspend fun deleteSavedContact(phone: String) = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            connection.prepareStatement("DELETE FROM saved_contacts WHERE phoneNumber = ?").use { ps ->
                ps.setString(1, phone)
                ps.executeUpdate()
            }
            _savedContacts.value = querySavedContactsSync()
        }
    }

    suspend fun upsertChatThread(thread: ChatThreadEntity) = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            connection.prepareStatement(
                """
                INSERT OR REPLACE INTO chat_threads
                (peerPhone, peerName, lastMessage, lastTimestamp, unreadCount)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, thread.peerPhone)
                ps.setString(2, thread.peerName)
                ps.setString(3, thread.lastMessage)
                ps.setLong(4, thread.lastTimestamp)
                ps.setInt(5, thread.unreadCount)
                ps.executeUpdate()
            }
            _chatThreads.value = queryChatThreadsSync()
        }
    }

    suspend fun markThreadRead(peerPhone: String) = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            connection.prepareStatement("UPDATE chat_threads SET unreadCount = 0 WHERE peerPhone = ?").use { ps ->
                ps.setString(1, peerPhone)
                ps.executeUpdate()
            }
            _chatThreads.value = queryChatThreadsSync()
        }
    }

    suspend fun upsertMessage(message: ChatMessageEntity) = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            connection.prepareStatement(
                """
                INSERT OR REPLACE INTO chat_messages
                (id, peerPhone, senderPhone, receiverPhone, text, timestamp, syncStatus)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, message.id)
                ps.setString(2, message.peerPhone)
                ps.setString(3, message.senderPhone)
                ps.setString(4, message.receiverPhone)
                ps.setString(5, message.text)
                ps.setLong(6, message.timestamp)
                ps.setString(7, message.syncStatus)
                ps.executeUpdate()
            }
            _allMessages.value = queryAllMessagesSync()
        }
    }

    suspend fun getPendingMessages(): List<ChatMessageEntity> = withContext(Dispatchers.IO) {
        synchronized(dbLock) {
            _allMessages.value.filter { it.syncStatus == "PENDING" }
        }
    }

    private fun queryCallHistorySync(): List<CallHistoryEntity> {
        val list = mutableListOf<CallHistoryEntity>()
        connection.createStatement().use { stmt ->
            stmt.executeQuery(
                "SELECT callId, peerPhone, peerName, direction, callType, timestamp, durationSeconds FROM call_history ORDER BY timestamp DESC"
            ).use { rs ->
                while (rs.next()) {
                    list.add(
                        CallHistoryEntity(
                            callId = rs.getString(1),
                            peerPhone = rs.getString(2),
                            peerName = rs.getString(3),
                            direction = rs.getString(4),
                            callType = rs.getString(5),
                            timestamp = rs.getLong(6),
                            durationSeconds = rs.getLong(7)
                        )
                    )
                }
            }
        }
        return list
    }

    private fun querySavedContactsSync(): List<SavedContactEntity> {
        val list = mutableListOf<SavedContactEntity>()
        connection.createStatement().use { stmt ->
            stmt.executeQuery(
                "SELECT phoneNumber, displayName, countryCode, updatedAt FROM saved_contacts ORDER BY updatedAt DESC"
            ).use { rs ->
                while (rs.next()) {
                    list.add(
                        SavedContactEntity(
                            phoneNumber = rs.getString(1),
                            displayName = rs.getString(2),
                            countryCode = rs.getString(3),
                            updatedAt = rs.getLong(4)
                        )
                    )
                }
            }
        }
        return list
    }

    private fun queryChatThreadsSync(): List<ChatThreadEntity> {
        val list = mutableListOf<ChatThreadEntity>()
        connection.createStatement().use { stmt ->
            stmt.executeQuery(
                "SELECT peerPhone, peerName, lastMessage, lastTimestamp, unreadCount FROM chat_threads ORDER BY lastTimestamp DESC"
            ).use { rs ->
                while (rs.next()) {
                    list.add(
                        ChatThreadEntity(
                            peerPhone = rs.getString(1),
                            peerName = rs.getString(2),
                            lastMessage = rs.getString(3),
                            lastTimestamp = rs.getLong(4),
                            unreadCount = rs.getInt(5)
                        )
                    )
                }
            }
        }
        return list
    }

    private fun queryAllMessagesSync(): List<ChatMessageEntity> {
        val list = mutableListOf<ChatMessageEntity>()
        connection.createStatement().use { stmt ->
            stmt.executeQuery(
                "SELECT id, peerPhone, senderPhone, receiverPhone, text, timestamp, syncStatus FROM chat_messages ORDER BY timestamp ASC"
            ).use { rs ->
                while (rs.next()) {
                    list.add(
                        ChatMessageEntity(
                            id = rs.getString(1),
                            peerPhone = rs.getString(2),
                            senderPhone = rs.getString(3),
                            receiverPhone = rs.getString(4),
                            text = rs.getString(5),
                            timestamp = rs.getLong(6),
                            syncStatus = rs.getString(7)
                        )
                    )
                }
            }
        }
        return list
    }
}
