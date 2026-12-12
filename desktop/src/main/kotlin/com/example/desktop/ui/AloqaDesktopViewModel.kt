package com.example.desktop.ui

import com.example.desktop.call.DesktopCallController
import com.example.desktop.data.local.CallHistoryEntity
import com.example.desktop.data.local.ChatMessageEntity
import com.example.desktop.data.local.ChatThreadEntity
import com.example.desktop.data.local.DesktopLocalStore
import com.example.desktop.data.local.SavedContactEntity
import com.example.desktop.data.local.UserSession
import com.example.desktop.data.remote.AuthResult
import com.example.desktop.data.remote.DesktopFirebaseRepository
import com.example.desktop.data.remote.NumberCheckResult
import com.example.desktop.model.ActiveCallState
import com.example.desktop.model.CallType
import com.example.desktop.model.CountryOption
import com.example.desktop.model.PhoneNumberUtils
import com.example.desktop.model.UserProfile
import com.example.desktop.network.DesktopNetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class AuthStep {
    ENTER_NUMBER,
    CHECKING_NUMBER,
    CREATE_PASSWORD,
    ENTER_PASSWORD
}

data class AuthUiState(
    val selectedCountry: CountryOption = CountryOption.UZB,
    val localDigits: String = "",
    val fullPhonePreview: String = "+998",
    val step: AuthStep = AuthStep.ENTER_NUMBER,
    val password: String = "",
    val confirmPassword: String = "",
    val displayName: String = "",
    val existingAccountName: String = "",
    val errorMessage: String? = null,
    val isSubmitting: Boolean = false
)

class AloqaDesktopViewModel(
    private val localStore: DesktopLocalStore,
    private val firebaseRepository: DesktopFirebaseRepository,
    private val networkMonitor: DesktopNetworkMonitor,
    val callController: DesktopCallController
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val session: StateFlow<UserSession> = localStore.sessionFlow
    val isOnline: StateFlow<Boolean> = networkMonitor.isOnline
    val callState: StateFlow<ActiveCallState> = callController.callState

    val registeredUsers: StateFlow<List<UserProfile>> = combine(
        firebaseRepository.registeredUsers,
        isOnline
    ) { users, localOnline ->
        if (localOnline) users else users.map { it.copy(online = false) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val callHistory: StateFlow<List<CallHistoryEntity>> = localStore.callHistory
    val savedContacts: StateFlow<List<SavedContactEntity>> = localStore.savedContacts
    val chatThreads: StateFlow<List<ChatThreadEntity>> = localStore.chatThreads

    private val _authState = MutableStateFlow(AuthUiState())
    val authState: StateFlow<AuthUiState> = _authState.asStateFlow()

    private val _dialerDigits = MutableStateFlow("+998")
    val dialerDigits: StateFlow<String> = _dialerDigits.asStateFlow()

    private val _pendingCallTarget = MutableStateFlow<String?>(null)
    val pendingCallTarget: StateFlow<String?> = _pendingCallTarget.asStateFlow()

    private val _activeChatPeer = MutableStateFlow<String?>(null)
    val activeChatPeer: StateFlow<String?> = _activeChatPeer.asStateFlow()

    init {
        scope.launch {
            session.collect { currentSession ->
                if (currentSession.isLoggedIn) {
                    firebaseRepository.startSyncForUser(currentSession.phoneNumber)
                    callController.startIncomingCallListener(currentSession.phoneNumber)
                    val defaultPrefix = CountryOption.fromPhone(currentSession.phoneNumber).dialPrefix
                    if (_dialerDigits.value == "+998" && defaultPrefix != "+998") {
                        _dialerDigits.value = defaultPrefix
                    }
                }
            }
        }

        scope.launch {
            networkMonitor.isOnline.collect { online ->
                firebaseRepository.setDatabaseOnline(online)
                val currentSession = localStore.getSession()
                if (online && currentSession.isLoggedIn) {
                    firebaseRepository.startSyncForUser(currentSession.phoneNumber)
                    firebaseRepository.setOnlinePresence(currentSession.phoneNumber, true)
                    firebaseRepository.flushPendingMessages(currentSession.phoneNumber)
                    callController.startIncomingCallListener(currentSession.phoneNumber)
                }
            }
        }
    }

    fun selectAuthCountry(country: CountryOption) {
        val current = _authState.value
        _authState.value = current.copy(
            selectedCountry = country,
            fullPhonePreview = if (current.localDigits.isBlank()) {
                country.dialPrefix
            } else {
                "${country.dialPrefix}${current.localDigits}"
            },
            errorMessage = null
        )
    }

    fun updateAuthDigits(input: String) {
        val digits = input.filter { it.isDigit() }.take(12)
        val current = _authState.value
        _authState.value = current.copy(
            localDigits = digits,
            fullPhonePreview = "${current.selectedCountry.dialPrefix}$digits",
            errorMessage = null
        )
    }

    fun updateAuthPassword(password: String) {
        _authState.value = _authState.value.copy(password = password, errorMessage = null)
    }

    fun updateAuthConfirmPassword(confirm: String) {
        _authState.value = _authState.value.copy(confirmPassword = confirm, errorMessage = null)
    }

    fun updateAuthDisplayName(name: String) {
        _authState.value = _authState.value.copy(displayName = name, errorMessage = null)
    }

    fun backToNumberEntry() {
        _authState.value = _authState.value.copy(
            step = AuthStep.ENTER_NUMBER,
            password = "",
            confirmPassword = "",
            errorMessage = null,
            isSubmitting = false
        )
    }

    fun checkNumberAndProceed() {
        val current = _authState.value
        val fullPhone = PhoneNumberUtils.buildFullNumber(current.selectedCountry, current.localDigits)
        if (!PhoneNumberUtils.isValidNumber(fullPhone)) {
            _authState.value = current.copy(
                errorMessage = "Kamida 5 ta raqam kiriting (masalan: ${current.selectedCountry.dialPrefix} ${current.selectedCountry.sampleHint})"
            )
            return
        }
        if (!networkMonitor.checkCurrentConnectivity()) {
            _authState.value = current.copy(
                errorMessage = "Raqamni tekshirish va saqlash uchun internet kerak"
            )
            return
        }

        _authState.value = current.copy(
            step = AuthStep.CHECKING_NUMBER,
            fullPhonePreview = fullPhone,
            errorMessage = null
        )

        scope.launch {
            when (val result = firebaseRepository.checkNumberAvailability(fullPhone)) {
                is NumberCheckResult.Available -> {
                    _authState.value = _authState.value.copy(
                        step = AuthStep.CREATE_PASSWORD,
                        password = "",
                        confirmPassword = "",
                        errorMessage = null
                    )
                }
                is NumberCheckResult.Registered -> {
                    _authState.value = _authState.value.copy(
                        step = AuthStep.ENTER_PASSWORD,
                        existingAccountName = result.displayName,
                        password = "",
                        errorMessage = null
                    )
                }
                is NumberCheckResult.Error -> {
                    _authState.value = _authState.value.copy(
                        step = AuthStep.ENTER_NUMBER,
                        errorMessage = "Firebase bilan bogʻlanib boʻlmadi: ${result.message}"
                    )
                }
            }
        }
    }

    fun submitPasswordAndEnter() {
        val current = _authState.value
        val fullPhone = PhoneNumberUtils.buildFullNumber(current.selectedCountry, current.localDigits)
        if (current.password.length < 4) {
            _authState.value = current.copy(errorMessage = "Parol kamida 4 ta belgidan iborat boʻlsin")
            return
        }
        if (current.step == AuthStep.CREATE_PASSWORD &&
            current.confirmPassword.isNotEmpty() &&
            current.password != current.confirmPassword
        ) {
            _authState.value = current.copy(errorMessage = "Parollar bir-biriga mos kelmadi")
            return
        }

        _authState.value = current.copy(isSubmitting = true, errorMessage = null)
        scope.launch {
            val result = if (current.step == AuthStep.CREATE_PASSWORD) {
                firebaseRepository.registerNumber(
                    rawPhone = fullPhone,
                    country = current.selectedCountry,
                    password = current.password,
                    displayName = current.displayName
                )
            } else {
                firebaseRepository.loginWithPassword(
                    rawPhone = fullPhone,
                    password = current.password
                )
            }

            when (result) {
                is AuthResult.Success -> {
                    localStore.saveSession(
                        phone = result.profile.phoneNumber,
                        country = result.profile.country,
                        displayName = result.profile.displayName
                    )
                    firebaseRepository.startSyncForUser(result.profile.phoneNumber)
                    _authState.value = AuthUiState()
                }
                is AuthResult.Error -> {
                    _authState.value = _authState.value.copy(
                        isSubmitting = false,
                        errorMessage = result.message
                    )
                }
            }
        }
    }

    fun logout() {
        scope.launch {
            val currentPhone = session.value.phoneNumber
            if (currentPhone.isNotBlank()) {
                firebaseRepository.setOnlinePresence(currentPhone, false)
            }
            callController.stopIncomingCallListener()
            firebaseRepository.stopSync()
            localStore.clearSession()
            _activeChatPeer.value = null
            _pendingCallTarget.value = null
        }
    }

    fun onAppClosing() {
        val currentPhone = session.value.phoneNumber
        if (currentPhone.isNotBlank()) {
            firebaseRepository.setOnlinePresenceBlocking(currentPhone, false)
        }
        firebaseRepository.stopSync()
    }

    fun appendDialChar(char: String) {
        val current = _dialerDigits.value
        if (current.length >= 16) return
        val next = when {
            char == "+" && current.isEmpty() -> "+"
            char == "+" -> current
            current.isEmpty() -> "+$char"
            else -> current + char
        }
        _dialerDigits.value = next
    }

    fun setDialerPrefix(prefix: String) {
        val current = _dialerDigits.value
        val stripped = when {
            current.startsWith("+998") -> current.removePrefix("+998")
            current.startsWith("+1") -> current.removePrefix("+1")
            current.startsWith("+7") -> current.removePrefix("+7")
            current.startsWith("+") -> current.drop(1)
            else -> current
        }
        _dialerDigits.value = prefix + stripped
    }

    fun setDialerNumber(phone: String) {
        _dialerDigits.value = PhoneNumberUtils.normalize(phone)
    }

    fun backspaceDialer() {
        val current = _dialerDigits.value
        _dialerDigits.value = if (current.length <= 1) "+" else current.dropLast(1)
    }

    fun clearDialer() {
        _dialerDigits.value = "+"
    }

    fun requestCallModePicker(rawPhone: String) {
        val normalized = PhoneNumberUtils.normalize(rawPhone)
        if (!PhoneNumberUtils.isValidNumber(normalized)) return
        _pendingCallTarget.value = normalized
    }

    fun dismissCallModePicker() {
        _pendingCallTarget.value = null
    }

    fun startCall(targetPhone: String, callType: CallType) {
        _pendingCallTarget.value = null
        callController.startOutgoingCall(targetPhone, callType)
    }

    fun addParticipantToCall(targetPhone: String) {
        callController.addParticipantToCall(targetPhone)
    }

    fun saveContact(rawPhone: String, displayName: String) {
        val phone = PhoneNumberUtils.normalize(rawPhone)
        if (!PhoneNumberUtils.isValidNumber(phone)) return
        val name = displayName.trim().ifEmpty { PhoneNumberUtils.formatForDisplay(phone) }
        val country = CountryOption.fromPhone(phone).code
        scope.launch {
            localStore.upsertSavedContact(
                SavedContactEntity(
                    phoneNumber = phone,
                    displayName = name,
                    countryCode = country,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    fun deleteContact(phone: String) {
        scope.launch {
            localStore.deleteSavedContact(phone)
        }
    }

    fun deleteCallHistory(callId: String) {
        scope.launch {
            localStore.deleteCallHistory(callId)
        }
    }

    fun openChat(rawPeerPhone: String) {
        val peerPhone = PhoneNumberUtils.normalize(rawPeerPhone)
        if (!PhoneNumberUtils.isValidNumber(peerPhone)) return
        val myPhone = session.value.phoneNumber
        if (myPhone.isNotBlank()) {
            firebaseRepository.attachMessagesListener(myPhone, peerPhone)
            firebaseRepository.clearUnreadInFirebase(myPhone, peerPhone)
        }
        scope.launch {
            localStore.markThreadRead(peerPhone)
        }
        _activeChatPeer.value = peerPhone
    }

    fun closeChat() {
        _activeChatPeer.value = null
    }

    fun observeMessages(peerPhone: String): Flow<List<ChatMessageEntity>> {
        return localStore.observeMessagesForPeer(PhoneNumberUtils.normalize(peerPhone))
    }

    fun sendMessage(peerPhone: String, text: String) {
        val myPhone = session.value.phoneNumber
        if (myPhone.isBlank() || text.isBlank()) return
        scope.launch {
            firebaseRepository.sendMessage(myPhone, peerPhone, text)
        }
    }
}
