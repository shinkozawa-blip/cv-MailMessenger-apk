package com.example.data.repository

import android.content.Context
import com.example.R
import com.example.data.contacts.DeviceEmailContact
import com.example.data.crypto.CryptoManager
import com.example.data.crypto.EncryptedPayload
import com.example.data.model.ContactSource
import com.example.data.model.Conversation
import com.example.data.model.DirectoryEntry
import com.example.data.model.EncryptedMessage
import com.example.data.model.MessageType
import com.example.data.model.SyncedContact
import com.example.data.model.UserProfile
import com.example.data.model.buildConversationId
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class MessengerRepository(private val db: FirebaseFirestore) {

    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private val auth = Firebase.auth

    private fun requireUserId(): String =
        auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")

    private fun checkMatchesUser(userId: String) {
        val current = requireUserId()
        check(current == userId) { "Signed-in user changed; refusing cross-user operation." }
    }

    fun observeUserProfile(userId: String): Flow<UserProfile?> = flow {
        val path = "users/$userId"
        emitAll(
            db.collection("users").document(userId)
                .snapshots()
                .map { snap ->
                    if (!snap.exists()) null
                    else snap.toObject(UserProfile::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .catch { error ->
                    logIfActiveFirestoreError(error, OperationType.GET, path, userId)
                    throw error
                }
        )
    }

    fun observeContacts(userId: String): Flow<List<SyncedContact>> = flow {
        val path = "users/$userId/contacts"
        emitAll(
            db.collection("users").document(userId).collection("contacts")
                .snapshots()
                .map { snap ->
                    snap.toObjects(SyncedContact::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedBy { it.displayName.lowercase() }
                }
                .catch { error ->
                    logIfActiveFirestoreError(error, OperationType.LIST, path, userId)
                    throw error
                }
        )
    }

    fun observeConversations(userId: String): Flow<List<Conversation>> = flow {
        val path = "conversations"
        emitAll(
            db.collection("conversations")
                .whereArrayContains("memberUids", userId)
                .snapshots()
                .map { snap ->
                    snap.toObjects(Conversation::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedByDescending { it.lastMessageAt?.toDate()?.time ?: 0L }
                }
                .catch { error ->
                    logIfActiveFirestoreError(error, OperationType.LIST, path, userId)
                    throw error
                }
        )
    }

    fun observeMessages(userId: String, conversationId: String): Flow<List<EncryptedMessage>> = flow {
        val path = "conversations/$conversationId/messages"
        emitAll(
            db.collection("conversations").document(conversationId).collection("messages")
                .whereArrayContains("memberUids", userId)
                .snapshots()
                .map { snap ->
                    snap.toObjects(EncryptedMessage::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedBy { it.createdAt?.toDate()?.time ?: Long.MAX_VALUE }
                }
                .catch { error ->
                    logIfActiveFirestoreError(error, OperationType.LIST, path, userId)
                    throw error
                }
        )
    }

    suspend fun ensureUserProfileAndVault(
        userId: String,
        email: String,
        displayName: String,
        photoUrl: String?,
        crypto: CryptoManager
    ): Result<UserProfile> {
        var path = "users/$userId"
        return try {
            checkMatchesUser(userId)
            val normalizedEmail = email.trim().lowercase().take(254)
            require(normalizedEmail.length >= 3) { "Valid Google email address required" }
            val safeName = displayName.trim().ifEmpty { normalizedEmail.substringBefore("@") }.take(80)
            val safePhoto = photoUrl?.trim()?.take(500)?.takeIf { it.isNotEmpty() }
            val emailHash = CryptoManager.sha256Hex(normalizedEmail)
            val pubKeyB64 = crypto.publicKeyB64
            val fingerprint = crypto.safetyFingerprint

            val userRef = db.collection("users").document(userId)
            val existingUser = userRef.get().await()
            if (!existingUser.exists()) {
                val payload = mapOf(
                    "userId" to userId,
                    "email" to normalizedEmail,
                    "emailHash" to emailHash,
                    "displayName" to safeName,
                    "photoUrl" to safePhoto,
                    "publicKeyB64" to pubKeyB64,
                    "safetyFingerprint" to fingerprint,
                    "notificationsEnabled" to true,
                    "autoSyncContacts" to true,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null } as Map<String, Any>
                userRef.set(payload).await()
            } else {
                val updates = mapOf(
                    "displayName" to safeName,
                    "photoUrl" to safePhoto,
                    "publicKeyB64" to pubKeyB64,
                    "safetyFingerprint" to fingerprint,
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null } as Map<String, Any>
                userRef.update(updates).await()
            }

            // Upsert SHA-256 email-hash directory entry for zero-enumeration contact discovery
            path = "directory/$emailHash"
            val dirRef = db.collection("directory").document(emailHash)
            val dirSnap = dirRef.get().await()
            if (!dirSnap.exists()) {
                val dirPayload = mapOf(
                    "userId" to userId,
                    "emailHash" to emailHash,
                    "displayName" to safeName,
                    "photoUrl" to safePhoto,
                    "publicKeyB64" to pubKeyB64,
                    "safetyFingerprint" to fingerprint,
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null } as Map<String, Any>
                dirRef.set(dirPayload).await()
            } else {
                val existingOwner = dirSnap.getString("userId")
                if (existingOwner == userId) {
                    val dirUpdates = mapOf(
                        "displayName" to safeName,
                        "photoUrl" to safePhoto,
                        "publicKeyB64" to pubKeyB64,
                        "safetyFingerprint" to fingerprint,
                        "updatedAt" to FieldValue.serverTimestamp()
                    ).filterValues { it != null } as Map<String, Any>
                    dirRef.update(dirUpdates).await()
                }
            }

            // Ensure personal encrypted vault conversation exists so users can test E2E text & voice immediately
            val vaultId = buildConversationId(userId, userId)
            path = "conversations/$vaultId"
            val vaultRef = db.collection("conversations").document(vaultId)
            val vaultSnap = vaultRef.get().await()
            val memberNames = mapOf(userId to "My Encrypted Notes")
            val memberPubKeys = mapOf(userId to pubKeyB64)
            val memberFps = mapOf(userId to fingerprint)
            val memberPhotos = safePhoto?.let { mapOf(userId to it) }
            if (!vaultSnap.exists()) {
                val encryptedIntro = crypto.encryptText(
                    "End-to-end encrypted vault ready",
                    pubKeyB64,
                    vaultId
                )
                val vaultPayload = mapOf(
                    "memberUids" to listOf(userId),
                    "memberNames" to memberNames,
                    "memberPublicKeys" to memberPubKeys,
                    "memberFingerprints" to memberFps,
                    "memberPhotos" to memberPhotos,
                    "selfVault" to true,
                    "lastSenderUid" to userId,
                    "lastCiphertextB64" to encryptedIntro.ciphertextB64,
                    "lastIvB64" to encryptedIntro.ivB64,
                    "lastMessageType" to MessageType.TEXT.name,
                    "lastVoiceDurationMs" to 0L,
                    "lastMessageAt" to FieldValue.serverTimestamp(),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null } as Map<String, Any>
                vaultRef.set(vaultPayload).await()
            } else {
                val vaultUpdates = mapOf(
                    "memberPublicKeys" to memberPubKeys,
                    "memberFingerprints" to memberFps,
                    "memberPhotos" to memberPhotos,
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null } as Map<String, Any>
                vaultRef.update(vaultUpdates).await()
            }

            val finalProfile = userRef.get().await()
                .toObject(UserProfile::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                ?: UserProfile(
                    id = userId,
                    userId = userId,
                    email = normalizedEmail,
                    emailHash = emailHash,
                    displayName = safeName,
                    photoUrl = safePhoto,
                    publicKeyB64 = pubKeyB64,
                    safetyFingerprint = fingerprint
                )
            Result.success(finalProfile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun syncDeviceContacts(
        userId: String,
        deviceContacts: List<DeviceEmailContact>
    ): Result<Int> {
        var currentPath = "directory"
        return try {
            checkMatchesUser(userId)
            var matched = 0
            for (deviceContact in deviceContacts) {
                currentPath = "directory/${deviceContact.emailHash}"
                val dirSnap = db.collection("directory").document(deviceContact.emailHash).get().await()
                if (!dirSnap.exists()) continue
                val entry = dirSnap.toObject(DirectoryEntry::class.java) ?: continue
                if (entry.userId.isBlank() || entry.userId == userId) continue

                currentPath = "users/$userId/contacts/${entry.userId}"
                upsertContactInternal(
                    ownerUid = userId,
                    entry = entry,
                    preferredName = deviceContact.displayName,
                    email = deviceContact.normalizedEmail,
                    source = ContactSource.DEVICE_SYNC
                )
                matched++
            }
            Result.success(matched)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, currentPath)
            Result.failure(e)
        }
    }

    suspend fun addContactByEmail(
        userId: String,
        rawEmail: String
    ): Result<SyncedContact> {
        val normalized = rawEmail.trim().lowercase().take(254)
        if (normalized.length < 3 || !normalized.contains("@")) {
            return Result.failure(IllegalArgumentException("Please enter a valid Google email address."))
        }
        val emailHash = CryptoManager.sha256Hex(normalized)
        var path = "directory/$emailHash"
        return try {
            checkMatchesUser(userId)
            val snap = db.collection("directory").document(emailHash).get().await()
            if (!snap.exists()) {
                return Result.failure(
                    NoSuchElementException("No Cipher account found for $normalized yet. Ask them to sign in with Google on Cipher.")
                )
            }
            val entry = snap.toObject(DirectoryEntry::class.java)
                ?: return Result.failure(IllegalStateException("Could not read contact profile."))
            if (entry.userId == userId) {
                return Result.failure(IllegalArgumentException("That's your own account! Use My Encrypted Notes for self-messages."))
            }
            path = "users/$userId/contacts/${entry.userId}"
            val saved = upsertContactInternal(
                ownerUid = userId,
                entry = entry,
                preferredName = entry.displayName,
                email = normalized,
                source = ContactSource.MANUAL
            )
            Result.success(saved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, path)
            Result.failure(e)
        }
    }

    private suspend fun upsertContactInternal(
        ownerUid: String,
        entry: DirectoryEntry,
        preferredName: String,
        email: String?,
        source: ContactSource
    ): SyncedContact {
        val contactRef = db.collection("users").document(ownerUid)
            .collection("contacts").document(entry.userId)
        val existing = contactRef.get().await()
        val safeName = preferredName.trim().ifEmpty { entry.displayName }.take(80)
        val safePhoto = entry.photoUrl?.trim()?.take(500)?.takeIf { it.isNotEmpty() }
        val safeEmail = email?.trim()?.lowercase()?.take(254)?.takeIf { it.isNotEmpty() }

        if (!existing.exists()) {
            val payload = mapOf(
                "contactUid" to entry.userId,
                "displayName" to safeName,
                "email" to safeEmail,
                "emailHash" to entry.emailHash,
                "photoUrl" to safePhoto,
                "publicKeyB64" to entry.publicKeyB64,
                "safetyFingerprint" to entry.safetyFingerprint,
                "source" to source.name,
                "verified" to false,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            ).filterValues { it != null } as Map<String, Any>
            contactRef.set(payload).await()
        } else {
            val existingVerified = existing.getBoolean("verified") ?: false
            val existingKey = existing.getString("publicKeyB64")
            // Reset verification flag automatically if the peer's public key changed (key rotation safety)
            val keepVerified = existingVerified && existingKey == entry.publicKeyB64
            val updates = mapOf(
                "displayName" to safeName,
                "email" to safeEmail,
                "photoUrl" to safePhoto,
                "publicKeyB64" to entry.publicKeyB64,
                "safetyFingerprint" to entry.safetyFingerprint,
                "source" to source.name,
                "verified" to keepVerified,
                "updatedAt" to FieldValue.serverTimestamp()
            ).filterValues { it != null } as Map<String, Any>
            contactRef.update(updates).await()
        }
        return SyncedContact(
            id = entry.userId,
            contactUid = entry.userId,
            displayName = safeName,
            email = safeEmail,
            emailHash = entry.emailHash,
            photoUrl = safePhoto,
            publicKeyB64 = entry.publicKeyB64,
            safetyFingerprint = entry.safetyFingerprint,
            source = source.name
        )
    }

    suspend fun setContactVerified(userId: String, contactUid: String, verified: Boolean): Result<Unit> {
        val path = "users/$userId/contacts/$contactUid"
        return try {
            checkMatchesUser(userId)
            db.collection("users").document(userId).collection("contacts").document(contactUid)
                .update(
                    mapOf(
                        "verified" to verified,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun startOrGetConversation(
        myProfile: UserProfile,
        contact: SyncedContact,
        crypto: CryptoManager
    ): Result<String> {
        val conversationId = buildConversationId(myProfile.userId, contact.contactUid)
        val path = "conversations/$conversationId"
        return try {
            checkMatchesUser(myProfile.userId)
            val convRef = db.collection("conversations").document(conversationId)
            val snap = convRef.get().await()
            if (!snap.exists()) {
                val sorted = listOf(myProfile.userId, contact.contactUid).sorted()
                val names = mapOf(
                    myProfile.userId to myProfile.displayName.take(80),
                    contact.contactUid to contact.displayName.take(80)
                )
                val pubKeys = mapOf(
                    myProfile.userId to myProfile.publicKeyB64,
                    contact.contactUid to contact.publicKeyB64
                )
                val fps = mapOf(
                    myProfile.userId to myProfile.safetyFingerprint,
                    contact.contactUid to contact.safetyFingerprint
                )
                val photos = buildMap<String, String> {
                    myProfile.photoUrl?.takeIf { it.isNotBlank() }?.let { put(myProfile.userId, it) }
                    contact.photoUrl?.takeIf { it.isNotBlank() }?.let { put(contact.contactUid, it) }
                }.takeIf { it.isNotEmpty() }

                val encryptedIntro = crypto.encryptText(
                    "Encrypted chat started",
                    contact.publicKeyB64,
                    conversationId
                )
                val payload = mapOf(
                    "memberUids" to sorted,
                    "memberNames" to names,
                    "memberPublicKeys" to pubKeys,
                    "memberFingerprints" to fps,
                    "memberPhotos" to photos,
                    "selfVault" to false,
                    "lastSenderUid" to myProfile.userId,
                    "lastCiphertextB64" to encryptedIntro.ciphertextB64,
                    "lastIvB64" to encryptedIntro.ivB64,
                    "lastMessageType" to MessageType.NONE.name,
                    "lastVoiceDurationMs" to 0L,
                    "lastMessageAt" to FieldValue.serverTimestamp(),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null } as Map<String, Any>
                convRef.set(payload).await()
            }
            Result.success(conversationId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun sendTextMessage(
        userId: String,
        conversation: Conversation,
        peerPublicKeyB64: String,
        plaintext: String,
        crypto: CryptoManager
    ): Result<Unit> {
        val trimmed = plaintext.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("Message cannot be empty"))
        if (trimmed.length > 4000) return Result.failure(IllegalArgumentException("Message is too long (max 4,000 characters)"))
        val convId = conversation.id
        var path = "conversations/$convId/messages"
        return try {
            checkMatchesUser(userId)
            val encrypted = crypto.encryptText(trimmed, peerPublicKeyB64, convId)
            val previewCipher = if (trimmed.length > 120) {
                crypto.encryptText(trimmed.take(120) + "…", peerPublicKeyB64, convId)
            } else {
                encrypted
            }
            writeMessageAndUpdateConversation(
                userId = userId,
                conversation = conversation,
                type = MessageType.TEXT,
                payload = encrypted,
                previewPayload = previewCipher,
                voiceDurationMs = 0L,
                voiceMime = null,
                waveform = null
            ) { updatedPath -> path = updatedPath }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun sendVoiceMessage(
        userId: String,
        conversation: Conversation,
        peerPublicKeyB64: String,
        audioBytes: ByteArray,
        durationMs: Long,
        waveform: List<Int>,
        mimeType: String,
        crypto: CryptoManager
    ): Result<Unit> {
        val convId = conversation.id
        var path = "conversations/$convId/messages"
        return try {
            checkMatchesUser(userId)
            val encryptedAudio = crypto.encryptVoiceBytes(audioBytes, peerPublicKeyB64, convId)
            if (encryptedAudio.ciphertextB64.length > 590_000) {
                return Result.failure(IllegalArgumentException("Voice note is too large for an encrypted envelope."))
            }
            val encryptedPreview = crypto.encryptText("Voice message", peerPublicKeyB64, convId)
            writeMessageAndUpdateConversation(
                userId = userId,
                conversation = conversation,
                type = MessageType.VOICE,
                payload = encryptedAudio,
                previewPayload = encryptedPreview,
                voiceDurationMs = durationMs.coerceIn(1L, 120_000L),
                voiceMime = mimeType.take(64),
                waveform = waveform.take(48).map { it.toLong() }
            ) { updatedPath -> path = updatedPath }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    private suspend fun writeMessageAndUpdateConversation(
        userId: String,
        conversation: Conversation,
        type: MessageType,
        payload: EncryptedPayload,
        previewPayload: EncryptedPayload,
        voiceDurationMs: Long,
        voiceMime: String?,
        waveform: List<Long>?,
        onPath: (String) -> Unit
    ) {
        val convRef = db.collection("conversations").document(conversation.id)
        val msgRef = convRef.collection("messages").document()
        onPath(msgRef.path)

        val msgData = mapOf(
            "senderUid" to userId,
            "memberUids" to conversation.memberUids,
            "type" to type.name,
            "ciphertextB64" to payload.ciphertextB64,
            "ivB64" to payload.ivB64,
            "encryptionScheme" to EncryptedMessage.ENCRYPTION_SCHEME,
            "voiceDurationMs" to voiceDurationMs,
            "voiceMime" to voiceMime,
            "waveform" to waveform,
            "createdAt" to FieldValue.serverTimestamp()
        ).filterValues { it != null } as Map<String, Any>

        val convUpdates = mapOf(
            "lastSenderUid" to userId,
            "lastCiphertextB64" to previewPayload.ciphertextB64.take(4096),
            "lastIvB64" to previewPayload.ivB64.take(64),
            "lastMessageType" to type.name,
            "lastVoiceDurationMs" to voiceDurationMs,
            "lastMessageAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        )

        val batch = db.batch()
        batch.set(msgRef, msgData)
        batch.update(convRef, convUpdates)
        batch.commit().await()
    }

    suspend fun deleteMessage(userId: String, conversationId: String, messageId: String): Result<Unit> {
        val path = "conversations/$conversationId/messages/$messageId"
        return try {
            checkMatchesUser(userId)
            db.collection("conversations").document(conversationId)
                .collection("messages").document(messageId)
                .delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun updatePreferences(
        userId: String,
        notificationsEnabled: Boolean,
        autoSyncContacts: Boolean
    ): Result<Unit> {
        val path = "users/$userId"
        return try {
            checkMatchesUser(userId)
            db.collection("users").document(userId).update(
                mapOf(
                    "notificationsEnabled" to notificationsEnabled,
                    "autoSyncContacts" to autoSyncContacts,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    private fun logIfActiveFirestoreError(
        error: Throwable,
        operationType: OperationType,
        path: String,
        expectedUid: String
    ) {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) return
        val exceptionToLog = firestoreError ?: (error as? Exception)
        if (exceptionToLog != null && auth.currentUser?.uid == expectedUid) {
            handleFirestoreError(exceptionToLog, operationType, path)
        }
    }
}
