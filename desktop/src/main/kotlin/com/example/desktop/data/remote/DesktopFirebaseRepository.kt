package com.example.desktop.data.remote

import com.example.desktop.data.local.ChatMessageEntity
import com.example.desktop.data.local.ChatThreadEntity
import com.example.desktop.data.local.DesktopLocalStore
import com.example.desktop.model.CallParticipant
import com.example.desktop.model.CallType
import com.example.desktop.model.CountryOption
import com.example.desktop.model.ParticipantStatus
import com.example.desktop.model.PhoneNumberUtils
import com.example.desktop.model.UserProfile
import com.example.desktop.security.PasswordHasher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed class NumberCheckResult {
    data object Available : NumberCheckResult()
    data class Registered(val displayName: String) : NumberCheckResult()
    data class Error(val message: String) : NumberCheckResult()
}

sealed class AuthResult {
    data class Success(val profile: UserProfile) : AuthResult()
    data class Error(val message: String) : AuthResult()
}

data class SdpPayload(
    val sdp: String = "",
    val type: String = ""
)

data class IceCandidatePayload(
    val sdpMid: String = "",
    val sdpMLineIndex: Int = 0,
    val candidate: String = ""
)

data class PairSignalSnapshot(
    val pairKey: String = "",
    val offer: SdpPayload? = null,
    val answer: SdpPayload? = null
)

data class RoomCallSnapshot(
    val callId: String = "",
    val hostPhone: String = "",
    val callType: CallType = CallType.AUDIO,
    val status: String = "",
    val participants: List<CallParticipant> = emptyList()
)

data class IncomingCallPayload(
    val callId: String = "",
    val callerPhone: String = "",
    val callerName: String = "",
    val callType: CallType = CallType.AUDIO,
    val status: String = "",
    val timestamp: Long = 0L
)

class DesktopFirebaseRepository(
    private val localStore: DesktopLocalStore
) {
    companion object {
        const val RTDB_URL = "https://data-1bc56-default-rtdb.firebaseio.com"
        private const val RTDB_NAMESPACE = "data-1bc56-default-rtdb"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val sseClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val _registeredUsers = MutableStateFlow<List<UserProfile>>(emptyList())
    val registeredUsers: StateFlow<List<UserProfile>> = _registeredUsers.asStateFlow()

    @Volatile
    private var syncedPhone: String? = null

    @Volatile
    private var isNetworkOnline: Boolean = true

    private var usersSyncJob: Job? = null
    private var userChatsSyncJob: Job? = null
    private var presenceHeartbeatJob: Job? = null
    private val chatMessageJobs = ConcurrentHashMap<String, Job>()
    private val seenMessageIds = ConcurrentHashMap.newKeySet<String>()

    private var presenceSocket: WebSocket? = null
    private val presenceReqId = AtomicInteger(1)

    fun setDatabaseOnline(online: Boolean) {
        isNetworkOnline = online
        val phone = syncedPhone
        if (!online) {
            closePresenceSocket()
        } else if (!phone.isNullOrBlank()) {
            connectPresenceSocket(phone)
        }
    }

    suspend fun checkNumberAvailability(rawPhone: String): NumberCheckResult = withContext(Dispatchers.IO) {
        val phone = PhoneNumberUtils.normalize(rawPhone)
        try {
            val elem = getJson("users/$phone")
            if (elem == null || elem is JsonNull) {
                NumberCheckResult.Available
            } else {
                val obj = elem.jsonObject
                val name = obj["displayName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                NumberCheckResult.Registered(name)
            }
        } catch (e: Exception) {
            NumberCheckResult.Error(e.message ?: "Internet aloqasini tekshiring")
        }
    }

    suspend fun registerNumber(
        rawPhone: String,
        country: CountryOption,
        password: String,
        displayName: String
    ): AuthResult = withContext(Dispatchers.IO) {
        val phone = PhoneNumberUtils.normalize(rawPhone)
        val trimmedName = displayName.trim().ifEmpty { PhoneNumberUtils.formatForDisplay(phone) }
        val passwordHash = PasswordHasher.hashPassword(password)
        try {
            // Check with ETag for atomic creation
            val checkReq = Request.Builder()
                .url(buildPathUrl("users/$phone"))
                .header("X-Firebase-ETag", "true")
                .get()
                .build()
            val (etag, existingBody) = httpClient.newCall(checkReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext AuthResult.Error("Server xatosi: ${resp.code}")
                }
                Pair(resp.header("ETag") ?: "null_etag", resp.body?.string().orEmpty())
            }

            if (existingBody.isNotBlank() && existingBody.trim() != "null") {
                return@withContext AuthResult.Error("Bu raqam allaqachon band qilingan. Parol bilan kiring.")
            }

            val payload = buildJsonObject {
                put("phoneNumber", phone)
                put("country", country.code)
                put("displayName", trimmedName)
                put("passwordHash", passwordHash)
                put("online", true)
                put("lastSeen", buildJsonObject { put(".sv", "timestamp") })
                put("createdAt", buildJsonObject { put(".sv", "timestamp") })
            }

            val putReq = Request.Builder()
                .url(buildPathUrl("users/$phone"))
                .header("If-Match", etag)
                .put(json.encodeToString(payload).toRequestBody(JSON_MEDIA))
                .build()

            httpClient.newCall(putReq).execute().use { resp ->
                if (resp.code == 412) {
                    return@withContext AuthResult.Error("Bu raqam allaqachon band qilingan. Parol bilan kiring.")
                }
                if (!resp.isSuccessful) {
                    return@withContext AuthResult.Error("Roʻyxatdan oʻtishda xatolik: ${resp.code}")
                }
            }

            AuthResult.Success(
                UserProfile(
                    phoneNumber = phone,
                    country = country.code,
                    displayName = trimmedName,
                    online = true
                )
            )
        } catch (e: Exception) {
            AuthResult.Error(e.message ?: "Roʻyxatdan oʻtishda xatolik yuz berdi")
        }
    }

    suspend fun loginWithPassword(rawPhone: String, password: String): AuthResult = withContext(Dispatchers.IO) {
        val phone = PhoneNumberUtils.normalize(rawPhone)
        try {
            val elem = getJson("users/$phone")
            if (elem == null || elem is JsonNull) {
                return@withContext AuthResult.Error("Raqam topilmadi")
            }
            val obj = elem.jsonObject
            val storedHash = obj["passwordHash"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (!PasswordHasher.verifyPassword(password, storedHash)) {
                return@withContext AuthResult.Error("Parol notoʻgʻri kiritildi")
            }
            val country = obj["country"]?.jsonPrimitive?.contentOrNull ?: "UZB"
            val displayName = obj["displayName"]?.jsonPrimitive?.contentOrNull
                ?.ifBlank { PhoneNumberUtils.formatForDisplay(phone) }
                ?: PhoneNumberUtils.formatForDisplay(phone)

            patchJson(
                "users/$phone",
                buildJsonObject {
                    put("online", true)
                    put("lastSeen", buildJsonObject { put(".sv", "timestamp") })
                }
            )

            AuthResult.Success(
                UserProfile(
                    phoneNumber = phone,
                    country = country,
                    displayName = displayName,
                    online = true
                )
            )
        } catch (e: Exception) {
            AuthResult.Error(e.message ?: "Kirishda xatolik yuz berdi")
        }
    }

    fun setOnlinePresence(rawPhone: String, online: Boolean) {
        val phone = PhoneNumberUtils.normalize(rawPhone)
        if (phone.isBlank()) return
        scope.launch {
            runCatching {
                patchJson(
                    "users/$phone",
                    buildJsonObject {
                        put("online", online)
                        put("lastSeen", buildJsonObject { put(".sv", "timestamp") })
                    }
                )
            }
        }
    }

    fun setOnlinePresenceBlocking(rawPhone: String, online: Boolean) {
        val phone = PhoneNumberUtils.normalize(rawPhone)
        if (phone.isBlank()) return
        runCatching {
            patchJson(
                "users/$phone",
                buildJsonObject {
                    put("online", online)
                    put("lastSeen", buildJsonObject { put(".sv", "timestamp") })
                }
            )
        }
    }

    suspend fun getUserProfile(rawPhone: String): UserProfile? = withContext(Dispatchers.IO) {
        val phone = PhoneNumberUtils.normalize(rawPhone)
        if (phone.isBlank()) return@withContext null
        try {
            val elem = getJson("users/$phone") ?: return@withContext null
            if (elem is JsonNull) return@withContext null
            val obj = elem.jsonObject
            UserProfile(
                phoneNumber = phone,
                country = obj["country"]?.jsonPrimitive?.contentOrNull ?: "UZB",
                displayName = obj["displayName"]?.jsonPrimitive?.contentOrNull
                    ?.ifBlank { PhoneNumberUtils.formatForDisplay(phone) }
                    ?: PhoneNumberUtils.formatForDisplay(phone),
                online = obj["online"]?.jsonPrimitive?.booleanOrNull ?: false,
                lastSeen = obj["lastSeen"]?.jsonPrimitive?.longOrNull ?: 0L
            )
        } catch (_: Exception) {
            null
        }
    }

    fun startSyncForUser(rawPhone: String) {
        val myPhone = PhoneNumberUtils.normalize(rawPhone)
        if (myPhone.isBlank()) return
        if (syncedPhone == myPhone && usersSyncJob?.isActive == true) return
        stopSync()
        syncedPhone = myPhone

        connectPresenceSocket(myPhone)
        setOnlinePresence(myPhone, true)

        presenceHeartbeatJob = scope.launch {
            while (isActive) {
                delay(20_000L)
                if (isNetworkOnline && syncedPhone == myPhone) {
                    runCatching {
                        patchJson(
                            "users/$myPhone",
                            buildJsonObject {
                                put("online", true)
                                put("lastSeen", buildJsonObject { put(".sv", "timestamp") })
                            }
                        )
                    }
                }
            }
        }

        usersSyncJob = scope.launch {
            observeRtdbJsonStream("users").collect { elem ->
                val obj = (elem as? JsonObject) ?: return@collect
                val list = obj.entries.mapNotNull { (phone, value) ->
                    if (phone == myPhone) return@mapNotNull null
                    val userObj = (value as? JsonObject) ?: return@mapNotNull null
                    UserProfile(
                        phoneNumber = phone,
                        country = userObj["country"]?.jsonPrimitive?.contentOrNull ?: "UZB",
                        displayName = userObj["displayName"]?.jsonPrimitive?.contentOrNull
                            ?.ifBlank { PhoneNumberUtils.formatForDisplay(phone) }
                            ?: PhoneNumberUtils.formatForDisplay(phone),
                        online = userObj["online"]?.jsonPrimitive?.booleanOrNull ?: false,
                        lastSeen = userObj["lastSeen"]?.jsonPrimitive?.longOrNull ?: 0L
                    )
                }.sortedByDescending { it.online }
                _registeredUsers.value = list
            }
        }

        userChatsSyncJob = scope.launch {
            observeRtdbJsonStream("userChats/$myPhone").collect { elem ->
                val obj = (elem as? JsonObject) ?: return@collect
                obj.entries.forEach { (peerPhone, value) ->
                    val threadObj = (value as? JsonObject) ?: return@forEach
                    val lastMsg = threadObj["lastMessage"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val lastTs = threadObj["lastTimestamp"]?.jsonPrimitive?.longOrNull ?: 0L
                    val unread = threadObj["unreadCount"]?.jsonPrimitive?.intOrNull ?: 0
                    val savedName = localStore.getSavedContact(peerPhone)?.displayName
                    localStore.upsertChatThread(
                        ChatThreadEntity(
                            peerPhone = peerPhone,
                            peerName = savedName ?: PhoneNumberUtils.formatForDisplay(peerPhone),
                            lastMessage = lastMsg,
                            lastTimestamp = lastTs,
                            unreadCount = unread
                        )
                    )
                    attachMessagesListener(myPhone, peerPhone)
                }
                flushPendingMessages(myPhone)
            }
        }
    }

    fun attachMessagesListener(myPhone: String, peerRawPhone: String) {
        val peerPhone = PhoneNumberUtils.normalize(peerRawPhone)
        val pairKey = PhoneNumberUtils.chatPairKey(myPhone, peerPhone)
        if (chatMessageJobs[pairKey]?.isActive == true) return

        val job = scope.launch {
            observeRtdbJsonStream("chats/$pairKey/messages").collect { elem ->
                val obj = (elem as? JsonObject) ?: return@collect
                var latestMsgText = ""
                var latestTs = 0L
                obj.entries.forEach { (id, msgElem) ->
                    val msgObj = (msgElem as? JsonObject) ?: return@forEach
                    val sender = msgObj["senderPhone"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val receiver = msgObj["receiverPhone"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val text = msgObj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val ts = msgObj["timestamp"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
                    if (text.isBlank()) return@forEach

                    if (seenMessageIds.add("${pairKey}_$id")) {
                        localStore.upsertMessage(
                            ChatMessageEntity(
                                id = id,
                                peerPhone = peerPhone,
                                senderPhone = sender,
                                receiverPhone = receiver,
                                text = text,
                                timestamp = ts,
                                syncStatus = "SYNCED"
                            )
                        )
                    }
                    if (ts >= latestTs) {
                        latestTs = ts
                        latestMsgText = text
                    }
                }
                if (latestMsgText.isNotBlank()) {
                    val savedName = localStore.getSavedContact(peerPhone)?.displayName
                    localStore.upsertChatThread(
                        ChatThreadEntity(
                            peerPhone = peerPhone,
                            peerName = savedName ?: PhoneNumberUtils.formatForDisplay(peerPhone),
                            lastMessage = latestMsgText,
                            lastTimestamp = latestTs,
                            unreadCount = 0
                        )
                    )
                }
            }
        }
        chatMessageJobs[pairKey] = job
    }

    suspend fun sendMessage(myRawPhone: String, peerRawPhone: String, text: String) {
        val myPhone = PhoneNumberUtils.normalize(myRawPhone)
        val peerPhone = PhoneNumberUtils.normalize(peerRawPhone)
        val trimmed = text.trim()
        if (myPhone.isBlank() || peerPhone.isBlank() || trimmed.isEmpty()) return

        attachMessagesListener(myPhone, peerPhone)
        val msgId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()

        val localEntity = ChatMessageEntity(
            id = msgId,
            peerPhone = peerPhone,
            senderPhone = myPhone,
            receiverPhone = peerPhone,
            text = trimmed,
            timestamp = now,
            syncStatus = "PENDING"
        )
        localStore.upsertMessage(localEntity)
        val savedName = localStore.getSavedContact(peerPhone)?.displayName
        localStore.upsertChatThread(
            ChatThreadEntity(
                peerPhone = peerPhone,
                peerName = savedName ?: PhoneNumberUtils.formatForDisplay(peerPhone),
                lastMessage = trimmed,
                lastTimestamp = now,
                unreadCount = 0
            )
        )

        pushMessageToFirebase(myPhone, localEntity)
    }

    private fun pushMessageToFirebase(myPhone: String, msg: ChatMessageEntity) {
        scope.launch {
            val pairKey = PhoneNumberUtils.chatPairKey(msg.senderPhone, msg.receiverPhone)
            val payload = buildJsonObject {
                put("id", msg.id)
                put("senderPhone", msg.senderPhone)
                put("receiverPhone", msg.receiverPhone)
                put("text", msg.text)
                put("timestamp", msg.timestamp)
            }
            val ok = runCatching {
                putJson("chats/$pairKey/messages/${msg.id}", payload)
            }.isSuccess
            if (ok) {
                localStore.upsertMessage(msg.copy(syncStatus = "SYNCED"))
                val myThreadUpdate = buildJsonObject {
                    put("peerPhone", msg.receiverPhone)
                    put("lastMessage", msg.text)
                    put("lastTimestamp", msg.timestamp)
                    put("lastSender", myPhone)
                    put("unreadCount", 0)
                }
                val peerThreadUpdate = buildJsonObject {
                    put("peerPhone", myPhone)
                    put("lastMessage", msg.text)
                    put("lastTimestamp", msg.timestamp)
                    put("lastSender", myPhone)
                    put("unreadCount", 1)
                }
                runCatching { putJson("userChats/$myPhone/${msg.receiverPhone}", myThreadUpdate) }
                runCatching { putJson("userChats/${msg.receiverPhone}/$myPhone", peerThreadUpdate) }
            }
        }
    }

    suspend fun flushPendingMessages(myPhone: String) {
        val pending = localStore.getPendingMessages()
        pending.forEach { msg ->
            pushMessageToFirebase(myPhone, msg)
        }
    }

    fun clearUnreadInFirebase(myRawPhone: String, peerRawPhone: String) {
        val myPhone = PhoneNumberUtils.normalize(myRawPhone)
        val peerPhone = PhoneNumberUtils.normalize(peerRawPhone)
        if (myPhone.isBlank() || peerPhone.isBlank()) return
        scope.launch {
            runCatching {
                putJson("userChats/$myPhone/$peerPhone/unreadCount", JsonPrimitive(0))
            }
        }
    }

    // =========================================================================
    // Multi-Party Room Call Signaling (100% compatible with Android app)
    // =========================================================================

    fun observeIncomingCalls(rawPhone: String): Flow<IncomingCallPayload?> = callbackFlow {
        val myPhone = PhoneNumberUtils.normalize(rawPhone)
        if (myPhone.isBlank()) {
            trySend(null)
            close()
            return@callbackFlow
        }
        val job = launch {
            observeRtdbJsonStream("userIncoming/$myPhone").collect { elem ->
                val obj = elem as? JsonObject
                if (obj == null) {
                    trySend(null)
                    return@collect
                }
                trySend(
                    IncomingCallPayload(
                        callId = obj["callId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        callerPhone = obj["callerPhone"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        callerName = obj["callerName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        callType = CallType.fromWire(obj["callType"]?.jsonPrimitive?.contentOrNull),
                        status = obj["status"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        timestamp = obj["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L
                    )
                )
            }
        }
        awaitClose { job.cancel() }
    }

    suspend fun createOutgoingRoomCall(
        callerPhone: String,
        callerName: String,
        calleePhone: String,
        calleeName: String,
        callType: CallType
    ): String = withContext(Dispatchers.IO) {
        val callId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val callData = buildJsonObject {
            put("callId", callId)
            put("hostPhone", callerPhone)
            put("callType", callType.wireValue)
            put("status", "ringing")
            put("createdAt", now)
            put(
                "participants",
                buildJsonObject {
                    put(
                        callerPhone,
                        buildJsonObject {
                            put("phoneNumber", callerPhone)
                            put("displayName", callerName)
                            put("status", ParticipantStatus.JOINED.wireValue)
                            put("updatedAt", now)
                        }
                    )
                    put(
                        calleePhone,
                        buildJsonObject {
                            put("phoneNumber", calleePhone)
                            put("displayName", calleeName)
                            put("status", ParticipantStatus.RINGING.wireValue)
                            put("updatedAt", now)
                        }
                    )
                }
            )
        }
        val incomingData = buildJsonObject {
            put("callId", callId)
            put("callerPhone", callerPhone)
            put("callerName", callerName)
            put("callType", callType.wireValue)
            put("status", "ringing")
            put("timestamp", now)
        }
        putJson("calls/$callId", callData)
        putJson("userIncoming/$calleePhone", incomingData)
        callId
    }

    fun inviteParticipantToRoom(
        callId: String,
        inviterPhone: String,
        inviterName: String,
        targetPhone: String,
        targetName: String,
        callType: CallType
    ) {
        scope.launch {
            val now = System.currentTimeMillis()
            runCatching {
                putJson(
                    "calls/$callId/participants/$targetPhone",
                    buildJsonObject {
                        put("phoneNumber", targetPhone)
                        put("displayName", targetName)
                        put("status", ParticipantStatus.RINGING.wireValue)
                        put("updatedAt", now)
                    }
                )
                putJson(
                    "userIncoming/$targetPhone",
                    buildJsonObject {
                        put("callId", callId)
                        put("callerPhone", inviterPhone)
                        put("callerName", inviterName)
                        put("callType", callType.wireValue)
                        put("status", "ringing")
                        put("timestamp", now)
                    }
                )
            }
        }
    }

    fun updateParticipantStatus(
        callId: String,
        phone: String,
        displayName: String?,
        status: ParticipantStatus
    ) {
        if (callId.isBlank() || phone.isBlank()) return
        scope.launch {
            runCatching {
                val updates = buildJsonObject {
                    put("phoneNumber", phone)
                    put("status", status.wireValue)
                    put("updatedAt", buildJsonObject { put(".sv", "timestamp") })
                    if (!displayName.isNullOrBlank()) {
                        put("displayName", displayName)
                    }
                }
                patchJson("calls/$callId/participants/$phone", updates)
                if (status == ParticipantStatus.JOINED) {
                    putJson("calls/$callId/status", JsonPrimitive("active"))
                }
            }
        }
    }

    fun updateUserIncomingStatus(targetPhone: String, status: String) {
        if (targetPhone.isBlank()) return
        scope.launch {
            runCatching {
                putJson("userIncoming/$targetPhone/status", JsonPrimitive(status))
            }
        }
    }

    fun updateRoomStatus(callId: String, status: String) {
        if (callId.isBlank()) return
        scope.launch {
            runCatching {
                putJson("calls/$callId/status", JsonPrimitive(status))
            }
        }
    }

    fun writePairOffer(callId: String, pairKey: String, sdp: String, type: String) {
        scope.launch {
            runCatching {
                putJson(
                    "calls/$callId/signals/$pairKey/offer",
                    buildJsonObject {
                        put("sdp", sdp)
                        put("type", type)
                    }
                )
            }
        }
    }

    fun writePairAnswer(callId: String, pairKey: String, sdp: String, type: String) {
        scope.launch {
            runCatching {
                putJson(
                    "calls/$callId/signals/$pairKey/answer",
                    buildJsonObject {
                        put("sdp", sdp)
                        put("type", type)
                    }
                )
            }
        }
    }

    fun addPairIceCandidate(
        callId: String,
        pairKey: String,
        isOfferer: Boolean,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidate: String
    ) {
        val node = if (isOfferer) "callerCandidates" else "calleeCandidates"
        scope.launch {
            runCatching {
                postJson(
                    "calls/$callId/signals/$pairKey/$node",
                    buildJsonObject {
                        put("sdpMid", sdpMid)
                        put("sdpMLineIndex", sdpMLineIndex)
                        put("candidate", candidate)
                    }
                )
            }
        }
    }

    fun observeRoomCall(callId: String): Flow<RoomCallSnapshot?> = callbackFlow {
        val job = launch {
            observeRtdbJsonStream("calls/$callId").collect { elem ->
                val obj = elem as? JsonObject
                if (obj == null) {
                    trySend(null)
                    return@collect
                }
                val pObj = obj["participants"] as? JsonObject
                val participants = pObj?.entries?.mapNotNull { (key, value) ->
                    val po = value as? JsonObject ?: return@mapNotNull null
                    val phone = po["phoneNumber"]?.jsonPrimitive?.contentOrNull ?: key
                    val name = po["displayName"]?.jsonPrimitive?.contentOrNull
                        ?.ifBlank { PhoneNumberUtils.formatForDisplay(phone) }
                        ?: PhoneNumberUtils.formatForDisplay(phone)
                    val st = ParticipantStatus.fromWire(po["status"]?.jsonPrimitive?.contentOrNull)
                    CallParticipant(
                        phoneNumber = phone,
                        displayName = name,
                        status = st
                    )
                } ?: emptyList()

                trySend(
                    RoomCallSnapshot(
                        callId = obj["callId"]?.jsonPrimitive?.contentOrNull ?: callId,
                        hostPhone = obj["hostPhone"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        callType = CallType.fromWire(obj["callType"]?.jsonPrimitive?.contentOrNull),
                        status = obj["status"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        participants = participants
                    )
                )
            }
        }
        awaitClose { job.cancel() }
    }

    fun observePairSignal(callId: String, pairKey: String): Flow<PairSignalSnapshot> = callbackFlow {
        val job = launch {
            observeRtdbJsonStream("calls/$callId/signals/$pairKey").collect { elem ->
                val obj = elem as? JsonObject ?: JsonObject(emptyMap())
                val offerObj = obj["offer"] as? JsonObject
                val offer = offerObj?.let {
                    SdpPayload(
                        sdp = it["sdp"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        type = it["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    )
                }
                val answerObj = obj["answer"] as? JsonObject
                val answer = answerObj?.let {
                    SdpPayload(
                        sdp = it["sdp"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        type = it["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    )
                }
                trySend(
                    PairSignalSnapshot(
                        pairKey = pairKey,
                        offer = offer,
                        answer = answer
                    )
                )
            }
        }
        awaitClose { job.cancel() }
    }

    fun observePairIceCandidates(
        callId: String,
        pairKey: String,
        fromOfferer: Boolean
    ): Flow<IceCandidatePayload> = callbackFlow {
        val node = if (fromOfferer) "callerCandidates" else "calleeCandidates"
        val emittedKeys = mutableSetOf<String>()
        val job = launch {
            observeRtdbJsonStream("calls/$callId/signals/$pairKey/$node").collect { elem ->
                val obj = elem as? JsonObject ?: return@collect
                obj.entries.forEach { (key, value) ->
                    if (!emittedKeys.add(key)) return@forEach
                    val co = value as? JsonObject ?: return@forEach
                    val sdpMid = co["sdpMid"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val mLine = co["sdpMLineIndex"]?.jsonPrimitive?.intOrNull ?: 0
                    val cand = co["candidate"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (cand.isNotBlank()) {
                        trySend(IceCandidatePayload(sdpMid, mLine, cand))
                    }
                }
            }
        }
        awaitClose { job.cancel() }
    }

    fun stopSync() {
        val current = syncedPhone
        if (!current.isNullOrBlank()) {
            setOnlinePresence(current, false)
        }
        closePresenceSocket()
        presenceHeartbeatJob?.cancel()
        usersSyncJob?.cancel()
        userChatsSyncJob?.cancel()
        chatMessageJobs.values.forEach { it.cancel() }
        chatMessageJobs.clear()
        seenMessageIds.clear()
        presenceHeartbeatJob = null
        usersSyncJob = null
        userChatsSyncJob = null
        syncedPhone = null
    }

    // =========================================================================
    // Firebase RTDB WebSocket Presence (v=5) + REST + SSE Helpers
    // =========================================================================

    private fun connectPresenceSocket(myPhone: String, hostOverride: String? = null) {
        if (!isNetworkOnline) return
        closePresenceSocket()
        val wsUrl = if (hostOverride.isNullOrBlank()) {
            "wss://data-1bc56-default-rtdb.firebaseio.com/.ws?v=5"
        } else {
            "wss://$hostOverride/.ws?v=5&ns=$RTDB_NAMESPACE"
        }
        val req = Request.Builder().url(wsUrl).build()
        val closed = AtomicBoolean(false)
        presenceSocket = sseClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (closed.get()) return
                    val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
                    val t = root["t"]?.jsonPrimitive?.contentOrNull ?: return
                    if (t == "c") {
                        val d = root["d"] as? JsonObject ?: return
                        val ct = d["t"]?.jsonPrimitive?.contentOrNull
                        if (ct == "r") {
                            val newHost = d["d"]?.jsonPrimitive?.contentOrNull
                            if (!newHost.isNullOrBlank() && isNetworkOnline && syncedPhone == myPhone) {
                                closed.set(true)
                                webSocket.close(1000, "redirect")
                                connectPresenceSocket(myPhone, newHost)
                            }
                        } else if (ct == "h") {
                            sendRtdbWsCommand(webSocket, "o", "users/$myPhone/online", JsonPrimitive(false))
                            sendRtdbWsCommand(
                                webSocket,
                                "o",
                                "users/$myPhone/lastSeen",
                                buildJsonObject { put(".sv", "timestamp") }
                            )
                            sendRtdbWsCommand(webSocket, "p", "users/$myPhone/online", JsonPrimitive(true))
                            sendRtdbWsCommand(
                                webSocket,
                                "p",
                                "users/$myPhone/lastSeen",
                                buildJsonObject { put(".sv", "timestamp") }
                            )
                        }
                    }
                }
            }
        )
    }

    private fun sendRtdbWsCommand(ws: WebSocket, action: String, path: String, data: JsonElement) {
        val frame = buildJsonObject {
            put("t", "d")
            put(
                "d",
                buildJsonObject {
                    put("r", presenceReqId.getAndIncrement())
                    put("a", action)
                    put(
                        "b",
                        buildJsonObject {
                            put("p", path)
                            put("d", data)
                        }
                    )
                }
            )
        }
        ws.send(json.encodeToString(frame))
    }

    private fun closePresenceSocket() {
        runCatching { presenceSocket?.close(1000, "offline") }
        presenceSocket = null
    }

    private fun observeRtdbJsonStream(path: String): Flow<JsonElement?> = callbackFlow {
        var rootState: JsonElement = JsonNull
        while (isActive) {
            if (!isNetworkOnline) {
                delay(1_500L)
                continue
            }
            var activeCall: okhttp3.Call? = null
            try {
                val req = Request.Builder()
                    .url(buildPathUrl(path))
                    .header("Accept", "text/event-stream")
                    .get()
                    .build()
                activeCall = sseClient.newCall(req)
                activeCall.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        delay(2_500L)
                        return@use
                    }
                    val source = resp.body?.source() ?: return@use
                    var eventName = ""
                    val dataBuilder = StringBuilder()

                    while (isActive && !source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        when {
                            line.startsWith("event:") -> {
                                eventName = line.removePrefix("event:").trim()
                            }
                            line.startsWith("data:") -> {
                                if (dataBuilder.isNotEmpty()) dataBuilder.append('\n')
                                dataBuilder.append(line.removePrefix("data:").trim())
                            }
                            line.isEmpty() -> {
                                val dataStr = dataBuilder.toString()
                                dataBuilder.clear()
                                if (eventName == "put" || eventName == "patch") {
                                    val payload = runCatching {
                                        json.parseToJsonElement(dataStr).jsonObject
                                    }.getOrNull()
                                    if (payload != null) {
                                        val relPath = payload["path"]?.jsonPrimitive?.contentOrNull ?: "/"
                                        val eventData = payload["data"] ?: JsonNull
                                        rootState = if (eventName == "put") {
                                            applyPut(rootState, relPath, eventData)
                                        } else {
                                            applyPatch(rootState, relPath, eventData)
                                        }
                                        trySend(rootState)
                                    }
                                } else if (eventName == "cancel" || eventName == "auth_revoked") {
                                    break
                                }
                                eventName = ""
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { activeCall?.cancel() }
            }
            if (isActive) {
                delay(1_800L)
            }
        }
        awaitClose {}
    }

    private fun applyPut(root: JsonElement, path: String, value: JsonElement): JsonElement {
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return value
        return setAtSegments(root, segments, 0, value)
    }

    private fun applyPatch(root: JsonElement, path: String, value: JsonElement): JsonElement {
        val patchObj = value as? JsonObject ?: return root
        val segments = path.split('/').filter { it.isNotEmpty() }
        var updated = root
        patchObj.entries.forEach { (k, v) ->
            updated = setAtSegments(updated, segments + k, 0, v)
        }
        return updated
    }

    private fun setAtSegments(
        current: JsonElement,
        segments: List<String>,
        index: Int,
        value: JsonElement
    ): JsonElement {
        val key = segments[index]
        val objMap = ((current as? JsonObject)?.toMutableMap()) ?: mutableMapOf()
        if (index == segments.lastIndex) {
            if (value is JsonNull) {
                objMap.remove(key)
            } else {
                objMap[key] = value
            }
        } else {
            val child = objMap[key] ?: JsonObject(emptyMap())
            objMap[key] = setAtSegments(child, segments, index + 1, value)
        }
        return JsonObject(objMap)
    }

    private fun buildPathUrl(path: String): String {
        val encodedPath = path.split('/')
            .filter { it.isNotEmpty() }
            .joinToString("/") { segment ->
                URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
            }
        return "$RTDB_URL/$encodedPath.json"
    }

    private fun getJson(path: String): JsonElement? {
        val req = Request.Builder().url(buildPathUrl(path)).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body?.string()?.trim().orEmpty()
            if (body.isEmpty() || body == "null") return null
            return json.parseToJsonElement(body)
        }
    }

    private fun putJson(path: String, element: JsonElement) {
        val req = Request.Builder()
            .url(buildPathUrl(path))
            .put(json.encodeToString(element).toRequestBody(JSON_MEDIA))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("PUT ${resp.code}")
        }
    }

    private fun patchJson(path: String, element: JsonObject) {
        val req = Request.Builder()
            .url(buildPathUrl(path))
            .patch(json.encodeToString(element).toRequestBody(JSON_MEDIA))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("PATCH ${resp.code}")
        }
    }

    private fun postJson(path: String, element: JsonElement) {
        val req = Request.Builder()
            .url(buildPathUrl(path))
            .post(json.encodeToString(element).toRequestBody(JSON_MEDIA))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("POST ${resp.code}")
        }
    }
}
