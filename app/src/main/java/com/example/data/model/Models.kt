package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

@Keep
@IgnoreExtraProperties
data class UserProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val email: String = "",
    val emailHash: String = "",
    val displayName: String = "",
    val photoUrl: String? = null,
    val publicKeyB64: String = "",
    val safetyFingerprint: String = "",
    val notificationsEnabled: Boolean = true,
    val autoSyncContacts: Boolean = true,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class DirectoryEntry(
    @DocumentId val id: String = "",
    val userId: String = "",
    val emailHash: String = "",
    val displayName: String = "",
    val photoUrl: String? = null,
    val publicKeyB64: String = "",
    val safetyFingerprint: String = "",
    @ServerTimestamp val updatedAt: Timestamp? = null
)

enum class ContactSource {
    DEVICE_SYNC,
    MANUAL,
    INCOMING;

    companion object {
        fun fromRaw(raw: String?): ContactSource =
            entries.firstOrNull { it.name == raw } ?: DEVICE_SYNC
    }
}

@Keep
@IgnoreExtraProperties
data class SyncedContact(
    @DocumentId val id: String = "",
    val contactUid: String = "",
    val displayName: String = "",
    val email: String? = null,
    val emailHash: String = "",
    val photoUrl: String? = null,
    val publicKeyB64: String = "",
    val safetyFingerprint: String = "",
    val source: String = ContactSource.DEVICE_SYNC.name,
    val verified: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

enum class MessageType {
    TEXT,
    VOICE,
    NONE;

    companion object {
        fun fromRaw(raw: String?): MessageType =
            entries.firstOrNull { it.name == raw } ?: NONE
    }
}

@Keep
@IgnoreExtraProperties
data class Conversation(
    @DocumentId val id: String = "",
    val memberUids: List<String> = emptyList(),
    val memberNames: Map<String, String> = emptyMap(),
    val memberPublicKeys: Map<String, String> = emptyMap(),
    val memberFingerprints: Map<String, String> = emptyMap(),
    val memberPhotos: Map<String, String>? = null,
    val selfVault: Boolean = false,
    val lastSenderUid: String = "",
    val lastCiphertextB64: String = "",
    val lastIvB64: String = "",
    val lastMessageType: String = MessageType.NONE.name,
    val lastVoiceDurationMs: Long = 0L,
    @ServerTimestamp val lastMessageAt: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class EncryptedMessage(
    @DocumentId val id: String = "",
    val senderUid: String = "",
    val memberUids: List<String> = emptyList(),
    val type: String = MessageType.TEXT.name,
    val ciphertextB64: String = "",
    val ivB64: String = "",
    val encryptionScheme: String = ENCRYPTION_SCHEME,
    val voiceDurationMs: Long = 0L,
    val voiceMime: String? = null,
    val waveform: List<Long>? = null,
    @ServerTimestamp val createdAt: Timestamp? = null
) {
    companion object {
        const val ENCRYPTION_SCHEME = "ECDH-P256-AES256-GCM"
    }
}

data class ConversationItem(
    val conversation: Conversation,
    val peerUid: String,
    val title: String,
    val photoUrl: String?,
    val peerPublicKeyB64: String,
    val peerFingerprint: String,
    val safetyNumber: String,
    val decryptedPreview: String,
    val isUnread: Boolean,
    val isVerified: Boolean
)

data class DecryptedMessage(
    val id: String,
    val senderUid: String,
    val isMine: Boolean,
    val type: MessageType,
    val textContent: String,
    val voiceDurationMs: Long,
    val waveform: List<Int>,
    val ciphertextB64: String,
    val ivB64: String,
    val decryptionFailed: Boolean,
    val createdAt: Timestamp?
)

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

sealed interface SyncState {
    data object Idle : SyncState
    data object Syncing : SyncState
    data class Done(val matchedCount: Int, val scannedCount: Int, val timestampMs: Long) : SyncState
    data class Error(val message: String) : SyncState
}

fun buildConversationId(uidA: String, uidB: String): String {
    if (uidA == uidB) return "vault_$uidA"
    val sorted = listOf(uidA, uidB).sorted()
    return "${sorted[0]}_${sorted[1]}"
}
