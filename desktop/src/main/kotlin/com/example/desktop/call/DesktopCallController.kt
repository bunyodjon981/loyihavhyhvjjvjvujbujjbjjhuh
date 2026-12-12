package com.example.desktop.call

import com.example.desktop.data.local.CallHistoryEntity
import com.example.desktop.data.local.DesktopLocalStore
import com.example.desktop.data.local.SavedContactEntity
import com.example.desktop.data.remote.DesktopFirebaseRepository
import com.example.desktop.data.remote.IncomingCallPayload
import com.example.desktop.model.ActiveCallState
import com.example.desktop.model.CallDirection
import com.example.desktop.model.CallPhase
import com.example.desktop.model.CallType
import com.example.desktop.model.CountryOption
import com.example.desktop.model.ParticipantStatus
import com.example.desktop.model.PhoneNumberUtils
import com.example.desktop.network.DesktopNetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class DesktopCallController(
    private val localStore: DesktopLocalStore,
    private val firebaseRepository: DesktopFirebaseRepository,
    private val networkMonitor: DesktopNetworkMonitor,
    val webRtcEngine: DesktopWebRtcEngine,
    private val tonePlayer: DesktopTonePlayer
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _callState = MutableStateFlow(ActiveCallState())
    val callState: StateFlow<ActiveCallState> = _callState.asStateFlow()

    private val _uiMessage = MutableSharedFlow<String>(extraBufferCapacity = 6)
    val uiMessage: SharedFlow<String> = _uiMessage.asSharedFlow()

    private val _incomingAttention = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val incomingAttention: SharedFlow<Unit> = _incomingAttention.asSharedFlow()

    private var incomingListenerJob: Job? = null
    private var listeningPhone: String? = null
    private var currentIncomingCallId: String = ""

    private var roomObserverJob: Job? = null
    private var timerJob: Job? = null
    private var ringTimeoutJob: Job? = null

    private data class PeerSignalingJobs(
        val signalJob: Job,
        val iceJob: Job
    )

    private val peerJobs = ConcurrentHashMap<String, PeerSignalingJobs>()
    private val sentOffers = ConcurrentHashMap.newKeySet<String>()
    private val handledOffers = ConcurrentHashMap.newKeySet<String>()
    private val handledAnswers = ConcurrentHashMap.newKeySet<String>()

    private var lastEndedCallId: String = ""
    private var callStartedAtMs: Long = 0L

    fun startIncomingCallListener(rawPhone: String) {
        val myPhone = PhoneNumberUtils.normalize(rawPhone)
        if (myPhone.isBlank()) return
        if (listeningPhone == myPhone && incomingListenerJob?.isActive == true) return
        listeningPhone = myPhone

        incomingListenerJob?.cancel()
        incomingListenerJob = scope.launch {
            firebaseRepository.observeIncomingCalls(myPhone).collectLatest { payload ->
                if (payload == null) return@collectLatest
                val ageMs = System.currentTimeMillis() - payload.timestamp
                if (payload.status == "ringing" && ageMs in -30_000L..90_000L) {
                    currentIncomingCallId = payload.callId
                    onIncomingCallReceived(payload)
                } else if (
                    payload.callId == currentIncomingCallId &&
                    (payload.status == "ended" || payload.status == "missed" || payload.status == "declined")
                ) {
                    onIncomingCallCancelledRemotely(payload.callId)
                }
            }
        }
    }

    fun stopIncomingCallListener() {
        incomingListenerJob?.cancel()
        incomingListenerJob = null
        listeningPhone = null
    }

    fun startOutgoingCall(rawTargetPhone: String, callType: CallType) {
        if (_callState.value.phase != CallPhase.IDLE) {
            _uiMessage.tryEmit("Hozir boshqa qoʻngʻiroq faol")
            return
        }
        val targetPhone = PhoneNumberUtils.normalize(rawTargetPhone)
        if (!PhoneNumberUtils.isValidNumber(targetPhone)) {
            _uiMessage.tryEmit("Toʻgʻri telefon raqamini kiriting")
            return
        }
        if (!networkMonitor.checkCurrentConnectivity()) {
            _uiMessage.tryEmit("Internet aloqasi yoʻq. Qoʻngʻiroq qilish uchun internetni yoqing.")
            return
        }

        scope.launch {
            val session = localStore.getSession()
            if (!session.isLoggedIn) {
                _uiMessage.tryEmit("Avval raqam bilan tizimga kiring")
                return@launch
            }
            if (targetPhone == session.phoneNumber) {
                _uiMessage.tryEmit("Oʻzingizning raqamingizga qoʻngʻiroq qila olmaysiz")
                return@launch
            }

            val savedContact = localStore.getSavedContact(targetPhone)
            _callState.value = ActiveCallState(
                myPhone = session.phoneNumber,
                peerPhone = targetPhone,
                peerName = savedContact?.displayName ?: PhoneNumberUtils.formatForDisplay(targetPhone),
                callType = callType,
                isOutgoing = true,
                phase = CallPhase.DIALING,
                isSpeakerOn = callType == CallType.VIDEO,
                isCameraEnabled = callType == CallType.VIDEO,
                statusMessage = "Raqam tekshirilmoqda…"
            )

            val peerProfile = firebaseRepository.getUserProfile(targetPhone)
            if (peerProfile == null) {
                _callState.value = ActiveCallState()
                _uiMessage.tryEmit("Bu raqam hali Aloqa tizimida ochilmagan")
                return@launch
            }

            val peerDisplay = savedContact?.displayName ?: peerProfile.displayName
            val myName = session.displayName.ifBlank { session.phoneNumber }

            autoSaveContactIfMissing(targetPhone, peerDisplay)

            webRtcEngine.startMediaSession(
                callType = callType,
                speakerInitiallyOn = callType == CallType.VIDEO
            )

            val callId = firebaseRepository.createOutgoingRoomCall(
                callerPhone = session.phoneNumber,
                callerName = myName,
                calleePhone = targetPhone,
                calleeName = peerDisplay,
                callType = callType
            )

            clearPeerTracking()
            callStartedAtMs = System.currentTimeMillis()

            _callState.value = ActiveCallState(
                callId = callId,
                myPhone = session.phoneNumber,
                peerPhone = targetPhone,
                peerName = peerDisplay,
                callType = callType,
                isOutgoing = true,
                phase = CallPhase.RINGING,
                isSpeakerOn = callType == CallType.VIDEO,
                isCameraEnabled = callType == CallType.VIDEO,
                statusMessage = "Chaqirilmoqda…"
            )

            tonePlayer.startRingback()
            observeRoomAndPeers(callId = callId, myPhone = session.phoneNumber, isHost = true)
            startRingTimeout(callId = callId, calleePhone = targetPhone)
        }
    }

    fun addParticipantToCall(rawTargetPhone: String) {
        val current = _callState.value
        if (current.phase == CallPhase.IDLE || current.phase == CallPhase.INCOMING || current.callId.isBlank()) {
            return
        }
        val targetPhone = PhoneNumberUtils.normalize(rawTargetPhone)
        if (!PhoneNumberUtils.isValidNumber(targetPhone)) {
            _uiMessage.tryEmit("Toʻgʻri telefon raqamini kiriting")
            return
        }
        if (targetPhone == current.myPhone) {
            _uiMessage.tryEmit("Siz allaqachon ushbu qoʻngʻiroqdasiz")
            return
        }
        val alreadyActive = current.participants.any {
            it.phoneNumber == targetPhone &&
                (it.status == ParticipantStatus.JOINED || it.status == ParticipantStatus.RINGING)
        }
        if (alreadyActive) {
            _uiMessage.tryEmit("Bu raqam allaqachon qoʻngʻiroqqa qoʻshilgan")
            return
        }
        if (current.activeParticipantCount >= PhoneNumberUtils.MAX_GROUP_PARTICIPANTS) {
            _uiMessage.tryEmit("Eng koʻpi bilan 10 tagacha odam qoʻshish mumkin")
            return
        }
        if (!networkMonitor.checkCurrentConnectivity()) {
            _uiMessage.tryEmit("Internet aloqasi yoʻq")
            return
        }

        scope.launch {
            val session = localStore.getSession()
            val peerProfile = firebaseRepository.getUserProfile(targetPhone)
            if (peerProfile == null) {
                _uiMessage.tryEmit("Bu raqam hali Aloqa tizimida ochilmagan")
                return@launch
            }
            val saved = localStore.getSavedContact(targetPhone)
            val targetName = saved?.displayName ?: peerProfile.displayName
            val myName = session.displayName.ifBlank { session.phoneNumber }

            firebaseRepository.inviteParticipantToRoom(
                callId = current.callId,
                inviterPhone = session.phoneNumber,
                inviterName = myName,
                targetPhone = targetPhone,
                targetName = targetName,
                callType = current.callType
            )
            _uiMessage.tryEmit("${PhoneNumberUtils.formatForDisplay(targetPhone)} chaqirilmoqda…")
        }
    }

    fun onIncomingCallReceived(payload: IncomingCallPayload) {
        if (payload.callId.isBlank() || payload.callId == lastEndedCallId) return
        val current = _callState.value
        if (current.callId == payload.callId && current.phase != CallPhase.IDLE) return

        if (current.phase != CallPhase.IDLE) {
            scope.launch {
                val myPhone = localStore.getSession().phoneNumber
                firebaseRepository.updateParticipantStatus(
                    callId = payload.callId,
                    phone = myPhone,
                    displayName = null,
                    status = ParticipantStatus.DECLINED
                )
                firebaseRepository.updateUserIncomingStatus(myPhone, "declined")
            }
            return
        }

        scope.launch {
            val session = localStore.getSession()
            val savedContact = localStore.getSavedContact(payload.callerPhone)
            val peerDisplay = savedContact?.displayName
                ?: payload.callerName.ifBlank { PhoneNumberUtils.formatForDisplay(payload.callerPhone) }

            autoSaveContactIfMissing(payload.callerPhone, peerDisplay)

            clearPeerTracking()
            callStartedAtMs = System.currentTimeMillis()

            _callState.value = ActiveCallState(
                callId = payload.callId,
                myPhone = session.phoneNumber,
                peerPhone = payload.callerPhone,
                peerName = peerDisplay,
                callType = payload.callType,
                isOutgoing = false,
                phase = CallPhase.INCOMING,
                isSpeakerOn = payload.callType == CallType.VIDEO,
                isCameraEnabled = payload.callType == CallType.VIDEO,
                statusMessage = if (payload.callType == CallType.VIDEO) {
                    "Kiruvchi video qoʻngʻiroq"
                } else {
                    "Kiruvchi oddiy qoʻngʻiroq"
                }
            )

            tonePlayer.startIncomingRingtone()
            _incomingAttention.tryEmit(Unit)
            watchIncomingCancellation(payload.callId, session.phoneNumber)
        }
    }

    private fun watchIncomingCancellation(callId: String, myPhone: String) {
        roomObserverJob?.cancel()
        roomObserverJob = scope.launch {
            firebaseRepository.observeRoomCall(callId).collect { snapshot ->
                if (snapshot == null) return@collect
                val current = _callState.value
                if (current.callId != callId || current.phase != CallPhase.INCOMING) return@collect

                val myParticipant = snapshot.participants.firstOrNull { it.phoneNumber == myPhone }
                val cancelled = snapshot.status == "ended" ||
                    snapshot.status == "missed" ||
                    snapshot.status == "declined" ||
                    (myParticipant != null && myParticipant.status != ParticipantStatus.RINGING)

                if (cancelled) {
                    onIncomingCallCancelledRemotely(callId)
                }
            }
        }
    }

    fun onIncomingCallCancelledRemotely(callId: String) {
        val current = _callState.value
        if (current.callId == callId && current.phase == CallPhase.INCOMING) {
            lastEndedCallId = callId
            tonePlayer.stopAll()
            saveHistoryRecord(current, CallDirection.MISSED, 0L)
            resetCallState()
        }
    }

    fun answerIncomingCall() {
        val current = _callState.value
        if (current.phase != CallPhase.INCOMING || current.callId.isBlank()) return

        scope.launch {
            val session = localStore.getSession()
            val myPhone = session.phoneNumber
            val myName = session.displayName.ifBlank { PhoneNumberUtils.formatForDisplay(myPhone) }
            tonePlayer.stopAll()

            _callState.value = current.copy(
                myPhone = myPhone,
                phase = CallPhase.CONNECTING,
                statusMessage = "Ulanmoqda…"
            )

            webRtcEngine.startMediaSession(
                callType = current.callType,
                speakerInitiallyOn = current.callType == CallType.VIDEO
            )

            firebaseRepository.updateParticipantStatus(
                callId = current.callId,
                phone = myPhone,
                displayName = myName,
                status = ParticipantStatus.JOINED
            )
            firebaseRepository.updateUserIncomingStatus(myPhone, "accepted")

            observeRoomAndPeers(callId = current.callId, myPhone = myPhone, isHost = false)
        }
    }

    fun declineIncomingCall() {
        val current = _callState.value
        if (current.callId.isBlank()) return
        scope.launch {
            val session = localStore.getSession()
            lastEndedCallId = current.callId
            tonePlayer.stopAll()
            firebaseRepository.updateParticipantStatus(
                callId = current.callId,
                phone = session.phoneNumber,
                displayName = null,
                status = ParticipantStatus.DECLINED
            )
            firebaseRepository.updateUserIncomingStatus(session.phoneNumber, "declined")
            saveHistoryRecord(current, CallDirection.MISSED, 0L)
            resetCallState()
        }
    }

    fun endCurrentCall(reason: String = "Qoʻngʻiroq tugatildi") {
        val current = _callState.value
        if (current.phase == CallPhase.IDLE) return

        scope.launch {
            val session = localStore.getSession()
            val myPhone = session.phoneNumber
            val callId = current.callId

            if (callId.isNotBlank()) {
                lastEndedCallId = callId
                firebaseRepository.updateParticipantStatus(
                    callId = callId,
                    phone = myPhone,
                    displayName = null,
                    status = ParticipantStatus.LEFT
                )

                val remainingActive = current.participants.filter {
                    it.phoneNumber != myPhone &&
                        (it.status == ParticipantStatus.JOINED || it.status == ParticipantStatus.RINGING)
                }

                val anyOtherJoined = remainingActive.any { it.status == ParticipantStatus.JOINED }
                if (!anyOtherJoined) {
                    val roomStatus = if (current.phase == CallPhase.RINGING || current.phase == CallPhase.DIALING) {
                        "missed"
                    } else {
                        "ended"
                    }
                    firebaseRepository.updateRoomStatus(callId, roomStatus)
                    remainingActive.filter { it.status == ParticipantStatus.RINGING }.forEach { p ->
                        firebaseRepository.updateUserIncomingStatus(p.phoneNumber, roomStatus)
                    }
                    if (current.isOutgoing && current.peerPhone.isNotBlank()) {
                        firebaseRepository.updateUserIncomingStatus(current.peerPhone, roomStatus)
                    }
                }
            }

            val direction = if (current.isOutgoing) CallDirection.OUTGOING else CallDirection.INCOMING
            saveHistoryRecord(current, direction, current.elapsedSeconds)
            if (reason.isNotBlank()) {
                _uiMessage.tryEmit(reason)
            }
            resetCallState()
        }
    }

    fun toggleMute() {
        val current = _callState.value
        val nextMuted = !current.isMuted
        webRtcEngine.setMuted(nextMuted)
        _callState.value = current.copy(isMuted = nextMuted)
    }

    fun toggleSpeakerphone() {
        val current = _callState.value
        val nextSpeaker = !current.isSpeakerOn
        webRtcEngine.setSpeakerphoneEnabled(nextSpeaker)
        _callState.value = current.copy(isSpeakerOn = nextSpeaker)
    }

    fun toggleCamera() {
        val current = _callState.value
        if (current.callType != CallType.VIDEO) return
        val nextEnabled = !current.isCameraEnabled
        webRtcEngine.setCameraEnabled(nextEnabled)
        _callState.value = current.copy(isCameraEnabled = nextEnabled)
    }

    fun switchCamera() {
        val current = _callState.value
        if (current.callType != CallType.VIDEO) return
        webRtcEngine.switchCamera()
        _callState.value = current.copy(isFrontCamera = !current.isFrontCamera)
    }

    private fun observeRoomAndPeers(callId: String, myPhone: String, isHost: Boolean) {
        roomObserverJob?.cancel()
        roomObserverJob = scope.launch {
            firebaseRepository.observeRoomCall(callId).collect { snapshot ->
                if (snapshot == null) return@collect
                val current = _callState.value
                if (current.callId != callId) return@collect

                val participants = snapshot.participants
                val otherActiveOrRinging = participants.filter {
                    it.phoneNumber != myPhone &&
                        (it.status == ParticipantStatus.JOINED || it.status == ParticipantStatus.RINGING)
                }
                val joinedRemotes = participants.filter {
                    it.phoneNumber != myPhone && it.status == ParticipantStatus.JOINED
                }

                val connectedSet = webRtcEngine.connectedPeers.value
                val enrichedParticipants = participants.map { p ->
                    p.copy(isConnectedMedia = connectedSet.contains(p.phoneNumber))
                }
                _callState.update { it.copy(participants = enrichedParticipants) }

                if (joinedRemotes.isNotEmpty()) {
                    ringTimeoutJob?.cancel()
                    tonePlayer.stopAll()
                    if (_callState.value.phase == CallPhase.RINGING) {
                        _callState.update {
                            it.copy(
                                phase = CallPhase.CONNECTING,
                                statusMessage = "Ulanmoqda…"
                            )
                        }
                    }
                }

                joinedRemotes.forEach { remote ->
                    connectToPeer(callId = callId, myPhone = myPhone, peerPhone = remote.phoneNumber)
                }

                participants.filter {
                    it.phoneNumber != myPhone &&
                        (it.status == ParticipantStatus.LEFT || it.status == ParticipantStatus.DECLINED)
                }.forEach { departed ->
                    cleanupPeer(departed.phoneNumber)
                }

                val roomClosed = snapshot.status == "ended" ||
                    snapshot.status == "missed" ||
                    snapshot.status == "declined"

                if (roomClosed || (participants.size >= 2 && otherActiveOrRinging.isEmpty())) {
                    lastEndedCallId = callId
                    val wasAnswered = current.elapsedSeconds > 0 || joinedRemotes.isNotEmpty()
                    val msg = when {
                        snapshot.status == "missed" -> "Javob berilmadi"
                        !wasAnswered && isHost -> "Qoʻngʻiroq rad etildi"
                        else -> "Qoʻngʻiroq yakunlandi"
                    }
                    val dir = if (current.isOutgoing) CallDirection.OUTGOING else CallDirection.INCOMING
                    saveHistoryRecord(current, dir, current.elapsedSeconds)
                    _uiMessage.tryEmit(msg)
                    resetCallState()
                }
            }
        }
    }

    private fun connectToPeer(callId: String, myPhone: String, peerPhone: String) {
        if (peerJobs.containsKey(peerPhone)) return

        val pairKey = PhoneNumberUtils.chatPairKey(myPhone, peerPhone)
        val isOfferer = myPhone < peerPhone

        webRtcEngine.ensurePeerConnection(
            peerPhone = peerPhone,
            onIceCandidate = { candidate ->
                firebaseRepository.addPairIceCandidate(
                    callId = callId,
                    pairKey = pairKey,
                    isOfferer = isOfferer,
                    sdpMid = candidate.sdpMid ?: "",
                    sdpMLineIndex = candidate.sdpMLineIndex,
                    candidate = candidate.sdp
                )
            },
            onPeerConnected = { onAnyPeerConnected(peerPhone) },
            onPeerDisconnected = {
                _callState.update { state ->
                    state.copy(
                        participants = state.participants.map {
                            if (it.phoneNumber == peerPhone) it.copy(isConnectedMedia = false) else it
                        }
                    )
                }
            }
        )

        if (isOfferer && sentOffers.add(peerPhone)) {
            webRtcEngine.createOfferForPeer(peerPhone) { offerSdp ->
                firebaseRepository.writePairOffer(
                    callId = callId,
                    pairKey = pairKey,
                    sdp = offerSdp.sdp,
                    type = "offer"
                )
            }
        }

        val signalJob = scope.launch {
            firebaseRepository.observePairSignal(callId, pairKey).collect { signal ->
                if (!isOfferer && signal.offer != null && signal.offer.sdp.isNotBlank()) {
                    if (handledOffers.add(peerPhone)) {
                        webRtcEngine.setRemoteOfferAndCreateAnswerForPeer(
                            peerPhone = peerPhone,
                            sdpType = signal.offer.type,
                            sdpText = signal.offer.sdp
                        ) { answerSdp ->
                            firebaseRepository.writePairAnswer(
                                callId = callId,
                                pairKey = pairKey,
                                sdp = answerSdp.sdp,
                                type = "answer"
                            )
                        }
                    }
                }

                if (isOfferer && signal.answer != null && signal.answer.sdp.isNotBlank()) {
                    if (handledAnswers.add(peerPhone)) {
                        webRtcEngine.setRemoteAnswerForPeer(
                            peerPhone = peerPhone,
                            sdpType = signal.answer.type,
                            sdpText = signal.answer.sdp
                        )
                    }
                }
            }
        }

        val iceJob = scope.launch {
            firebaseRepository.observePairIceCandidates(
                callId = callId,
                pairKey = pairKey,
                fromOfferer = !isOfferer
            ).collect { payload ->
                webRtcEngine.addRemoteIceCandidateForPeer(
                    peerPhone = peerPhone,
                    sdpMid = payload.sdpMid,
                    sdpMLineIndex = payload.sdpMLineIndex,
                    candidateStr = payload.candidate
                )
            }
        }

        peerJobs[peerPhone] = PeerSignalingJobs(signalJob = signalJob, iceJob = iceJob)
    }

    private fun cleanupPeer(peerPhone: String) {
        peerJobs.remove(peerPhone)?.let {
            it.signalJob.cancel()
            it.iceJob.cancel()
        }
        sentOffers.remove(peerPhone)
        handledOffers.remove(peerPhone)
        handledAnswers.remove(peerPhone)
        webRtcEngine.removePeer(peerPhone)
    }

    private fun clearPeerTracking() {
        peerJobs.values.forEach {
            it.signalJob.cancel()
            it.iceJob.cancel()
        }
        peerJobs.clear()
        sentOffers.clear()
        handledOffers.clear()
        handledAnswers.clear()
    }

    private fun onAnyPeerConnected(peerPhone: String) {
        scope.launch {
            ringTimeoutJob?.cancel()
            tonePlayer.stopAll()
            val current = _callState.value
            if (current.phase == CallPhase.IDLE) return@launch
            val updatedParticipants = current.participants.map {
                if (it.phoneNumber == peerPhone) it.copy(isConnectedMedia = true) else it
            }
            val wasAlreadyConnected = current.phase == CallPhase.CONNECTED
            _callState.value = current.copy(
                phase = CallPhase.CONNECTED,
                participants = updatedParticipants,
                statusMessage = "Aloqa oʻrnatildi"
            )
            if (!wasAlreadyConnected) {
                webRtcEngine.setSpeakerphoneEnabled(current.isSpeakerOn)
                startCallTimer()
            }
        }
    }

    private fun startCallTimer() {
        timerJob?.cancel()
        timerJob = scope.launch {
            var seconds = _callState.value.elapsedSeconds
            while (isActive && _callState.value.phase == CallPhase.CONNECTED) {
                delay(1000L)
                seconds++
                _callState.update { it.copy(elapsedSeconds = seconds) }
            }
        }
    }

    private fun startRingTimeout(callId: String, calleePhone: String) {
        ringTimeoutJob?.cancel()
        ringTimeoutJob = scope.launch {
            delay(45_000L)
            val current = _callState.value
            if (current.callId == callId &&
                (current.phase == CallPhase.RINGING || current.phase == CallPhase.DIALING)
            ) {
                lastEndedCallId = callId
                firebaseRepository.updateRoomStatus(callId, "missed")
                firebaseRepository.updateUserIncomingStatus(calleePhone, "missed")
                saveHistoryRecord(current, CallDirection.OUTGOING, 0L)
                _uiMessage.tryEmit("Abonent javob bermadi")
                resetCallState()
            }
        }
    }

    private suspend fun autoSaveContactIfMissing(rawPhone: String, preferredName: String) {
        val phone = PhoneNumberUtils.normalize(rawPhone)
        if (!PhoneNumberUtils.isValidNumber(phone)) return
        val existing = localStore.getSavedContact(phone)
        if (existing == null) {
            val cleanName = preferredName.trim().ifBlank { PhoneNumberUtils.formatForDisplay(phone) }
            localStore.upsertSavedContact(
                SavedContactEntity(
                    phoneNumber = phone,
                    displayName = cleanName,
                    countryCode = CountryOption.fromPhone(phone).code,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    private fun saveHistoryRecord(
        state: ActiveCallState,
        direction: CallDirection,
        durationSeconds: Long
    ) {
        if (state.callId.isBlank() || state.peerPhone.isBlank()) return
        scope.launch(Dispatchers.IO) {
            val display = state.peerName.ifBlank { PhoneNumberUtils.formatForDisplay(state.peerPhone) }
            autoSaveContactIfMissing(state.peerPhone, display)
            localStore.upsertCallHistory(
                CallHistoryEntity(
                    callId = state.callId,
                    peerPhone = state.peerPhone,
                    peerName = display,
                    direction = direction.name,
                    callType = state.callType.wireValue,
                    timestamp = if (callStartedAtMs > 0L) callStartedAtMs else System.currentTimeMillis(),
                    durationSeconds = durationSeconds
                )
            )
        }
    }

    private fun resetCallState() {
        roomObserverJob?.cancel()
        timerJob?.cancel()
        ringTimeoutJob?.cancel()
        roomObserverJob = null
        timerJob = null
        ringTimeoutJob = null
        clearPeerTracking()
        tonePlayer.stopAll()
        webRtcEngine.releaseSession()
        _callState.value = ActiveCallState()
    }
}
