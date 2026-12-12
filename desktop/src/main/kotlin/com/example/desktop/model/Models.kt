package com.example.desktop.model

enum class CountryOption(
    val code: String,
    val titleUz: String,
    val dialPrefix: String,
    val flagEmoji: String,
    val sampleHint: String
) {
    UZB(
        code = "UZB",
        titleUz = "Oʻzbekiston",
        dialPrefix = "+998",
        flagEmoji = "🇺🇿",
        sampleHint = "1234567"
    ),
    USA(
        code = "USA",
        titleUz = "AQSH",
        dialPrefix = "+1",
        flagEmoji = "🇺🇸",
        sampleHint = "5551234567"
    ),
    RUS(
        code = "RUS",
        titleUz = "Rossiya",
        dialPrefix = "+7",
        flagEmoji = "🇷🇺",
        sampleHint = "9001234567"
    );

    companion object {
        fun fromPhone(phone: String): CountryOption {
            return when {
                phone.startsWith("+998") -> UZB
                phone.startsWith("+1") -> USA
                phone.startsWith("+7") -> RUS
                else -> UZB
            }
        }
    }
}

enum class CallType(val wireValue: String) {
    AUDIO("audio"),
    VIDEO("video");

    companion object {
        fun fromWire(value: String?): CallType =
            if (value == VIDEO.wireValue) VIDEO else AUDIO
    }
}

enum class CallDirection {
    OUTGOING,
    INCOMING,
    MISSED
}

enum class CallPhase {
    IDLE,
    DIALING,
    RINGING,
    INCOMING,
    CONNECTING,
    CONNECTED,
    ENDED
}

enum class ParticipantStatus(val wireValue: String) {
    RINGING("ringing"),
    JOINED("joined"),
    DECLINED("declined"),
    LEFT("left");

    companion object {
        fun fromWire(value: String?): ParticipantStatus {
            return entries.firstOrNull { it.wireValue == value } ?: RINGING
        }
    }
}

data class CallParticipant(
    val phoneNumber: String,
    val displayName: String,
    val status: ParticipantStatus,
    val isConnectedMedia: Boolean = false
)

data class UserProfile(
    val phoneNumber: String = "",
    val country: String = "UZB",
    val displayName: String = "",
    val online: Boolean = false,
    val lastSeen: Long = 0L
)

data class ActiveCallState(
    val callId: String = "",
    val myPhone: String = "",
    val peerPhone: String = "",
    val peerName: String = "",
    val callType: CallType = CallType.AUDIO,
    val isOutgoing: Boolean = true,
    val phase: CallPhase = CallPhase.IDLE,
    val participants: List<CallParticipant> = emptyList(),
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val isCameraEnabled: Boolean = true,
    val isFrontCamera: Boolean = true,
    val elapsedSeconds: Long = 0L,
    val statusMessage: String = ""
) {
    val activeParticipantCount: Int
        get() = participants.count {
            it.status == ParticipantStatus.JOINED || it.status == ParticipantStatus.RINGING
        }.coerceAtLeast(if (phase == CallPhase.IDLE) 0 else 1)

    val joinedRemoteParticipants: List<CallParticipant>
        get() = participants.filter {
            it.phoneNumber != myPhone && it.status == ParticipantStatus.JOINED
        }

    val ringingRemoteParticipants: List<CallParticipant>
        get() = participants.filter {
            it.phoneNumber != myPhone && it.status == ParticipantStatus.RINGING
        }
}

object PhoneNumberUtils {
    const val MAX_GROUP_PARTICIPANTS = 10

    fun normalize(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^+0-9]"), "")
        if (cleaned.isEmpty()) return ""
        return if (cleaned.startsWith("+")) {
            "+" + cleaned.drop(1).replace("+", "")
        } else {
            "+$cleaned"
        }
    }

    fun buildFullNumber(country: CountryOption, localDigits: String): String {
        val digitsOnly = localDigits.filter { it.isDigit() }
        return if (digitsOnly.isEmpty()) "" else "${country.dialPrefix}$digitsOnly"
    }

    fun isValidNumber(normalizedPhone: String): Boolean {
        if (!normalizedPhone.startsWith("+")) return false
        val digits = normalizedPhone.drop(1)
        return digits.length in 6..15 && digits.all { it.isDigit() }
    }

    fun formatForDisplay(phone: String): String {
        val norm = normalize(phone)
        return when {
            norm.startsWith("+998") && norm.length > 4 -> {
                val rest = norm.removePrefix("+998")
                "+998 $rest"
            }
            norm.startsWith("+1") && norm.length > 2 -> {
                val rest = norm.removePrefix("+1")
                "+1 $rest"
            }
            norm.startsWith("+7") && norm.length > 2 -> {
                val rest = norm.removePrefix("+7")
                "+7 $rest"
            }
            else -> norm
        }
    }

    fun chatPairKey(phoneA: String, phoneB: String): String {
        val a = normalize(phoneA)
        val b = normalize(phoneB)
        return if (a <= b) "${a}_${b}" else "${b}_${a}"
    }
}
