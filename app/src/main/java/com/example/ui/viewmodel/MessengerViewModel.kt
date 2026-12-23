package com.example.ui.viewmodel

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.contacts.ContactSyncService
import com.example.data.crypto.CryptoManager
import com.example.data.crypto.EncryptedPayload
import com.example.data.model.Conversation
import com.example.data.model.ConversationItem
import com.example.data.model.DecryptedMessage
import com.example.data.model.MessageType
import com.example.data.model.SyncState
import com.example.data.model.SyncedContact
import com.example.data.model.UiState
import com.example.data.model.UserProfile
import com.example.data.notifications.NotificationHelper
import com.example.data.repository.MessengerRepository
import com.example.data.voice.PlaybackUiState
import com.example.data.voice.RecordingUiState
import com.example.data.voice.VoiceEngine
import com.example.data.voice.formatDurationMs
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class MessengerViewModel(
    private val appContext: Context,
    private val repository: MessengerRepository,
    val cryptoManager: CryptoManager,
    private val contactSyncService: ContactSyncService,
    val voiceEngine: VoiceEngine,
    val currentUserId: String,
    private val initialEmail: String,
    private val initialDisplayName: String,
    private val initialPhotoUrl: String?
) : ViewModel() {

    private val _selectedConversationId = MutableStateFlow<String?>(null)
    val selectedConversationId: StateFlow<String?> = _selectedConversationId.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _syncState = MutableStateFlow<SyncState>(SyncState.Idle)
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    private val _isBootstrapping = MutableStateFlow(true)
    val isBootstrapping: StateFlow<Boolean> = _isBootstrapping.asStateFlow()

    private val _bootstrapError = MutableStateFlow<String?>(null)
    val bootstrapError: StateFlow<String?> = _bootstrapError.asStateFlow()

    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    private val lastReadTimestamps = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val lastNotifiedMessageAt = mutableMapOf<String, Long>()
    private var notificationsPrimed = false

    val recordingState: StateFlow<RecordingUiState> = voiceEngine.recordingState
    val playbackState: StateFlow<PlaybackUiState> = voiceEngine.playbackState

    val userProfile: StateFlow<UiState<UserProfile?>> = repository.observeUserProfile(currentUserId)
        .map<UserProfile?, UiState<UserProfile?>> { UiState.Success(it) }
        .catch { error ->
            handleStreamError("profile", error) { emit(UiState.Error(it)) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Loading)

    val contacts: StateFlow<UiState<List<SyncedContact>>> = repository.observeContacts(currentUserId)
        .map<List<SyncedContact>, UiState<List<SyncedContact>>> { UiState.Success(it) }
        .catch { error ->
            handleStreamError("contacts", error) { emit(UiState.Error(it)) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Loading)

    private val rawConversations: StateFlow<UiState<List<Conversation>>> =
        repository.observeConversations(currentUserId)
            .map<List<Conversation>, UiState<List<Conversation>>> { UiState.Success(it) }
            .catch { error ->
                handleStreamError("conversations", error) { emit(UiState.Error(it)) }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Loading)

    val conversations: StateFlow<UiState<List<ConversationItem>>> = combine(
        rawConversations,
        contacts,
        lastReadTimestamps,
        searchQuery
    ) { convState, contactState, readMap, query ->
        when (convState) {
            is UiState.Loading -> UiState.Loading
            is UiState.Error -> UiState.Error(convState.message)
            is UiState.Success -> {
                val contactMap = (contactState as? UiState.Success)?.data
                    ?.associateBy { it.contactUid }.orEmpty()
                val mapped = convState.data.map { conv ->
                    mapAndDecryptConversation(conv, contactMap, readMap)
                }
                dispatchNotificationsIfNeeded(mapped)
                val q = query.trim().lowercase()
                val filtered = if (q.isEmpty()) mapped else mapped.filter {
                    it.title.lowercase().contains(q) || it.decryptedPreview.lowercase().contains(q)
                }
                // Keep personal vault pinned subtly if user has few chats, else strictly recency
                UiState.Success(
                    filtered.sortedWith(
                        compareByDescending<ConversationItem> { it.conversation.selfVault && q.isEmpty() }
                            .thenByDescending { it.conversation.lastMessageAt?.toDate()?.time ?: 0L }
                    )
                )
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Loading)

    val activeConversation: StateFlow<ConversationItem?> = combine(
        conversations,
        selectedConversationId
    ) { state, selectedId ->
        if (selectedId == null) null
        else (state as? UiState.Success)?.data?.firstOrNull { it.conversation.id == selectedId }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    val activeMessages: StateFlow<UiState<List<DecryptedMessage>>> = combine(
        selectedConversationId,
        rawConversations
    ) { convId, convState ->
        if (convId == null) null
        else {
            val conv = (convState as? UiState.Success)?.data?.firstOrNull { it.id == convId }
            convId to conv
        }
    }.flatMapLatest { pair ->
        if (pair == null) {
            flowOf(UiState.Success(emptyList()))
        } else {
            val (convId, conv) = pair
            val peerUid = conv?.memberUids?.firstOrNull { it != currentUserId } ?: currentUserId
            val peerPubKey = conv?.memberPublicKeys?.get(peerUid) ?: cryptoManager.publicKeyB64
            repository.observeMessages(currentUserId, convId)
                .map<List<com.example.data.model.EncryptedMessage>, UiState<List<DecryptedMessage>>> { list ->
                    val decrypted = list.map { msg ->
                        val type = MessageType.fromRaw(msg.type)
                        var text = ""
                        var failed = false
                        if (type == MessageType.TEXT) {
                            try {
                                text = cryptoManager.decryptText(
                                    EncryptedPayload(msg.ciphertextB64, msg.ivB64),
                                    peerPubKey,
                                    convId
                                )
                            } catch (_: Exception) {
                                failed = true
                                text = "Encrypted message (unable to decrypt with current device key)"
                            }
                        }
                        DecryptedMessage(
                            id = msg.id,
                            senderUid = msg.senderUid,
                            isMine = msg.senderUid == currentUserId,
                            type = type,
                            textContent = text,
                            voiceDurationMs = msg.voiceDurationMs,
                            waveform = msg.waveform?.map { it.toInt().coerceIn(8, 100) } ?: emptyList(),
                            ciphertextB64 = msg.ciphertextB64,
                            ivB64 = msg.ivB64,
                            decryptionFailed = failed,
                            createdAt = msg.createdAt
                        )
                    }
                    UiState.Success(decrypted)
                }
                .catch { error ->
                    handleStreamError("messages", error) { emit(UiState.Error(it)) }
                }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Loading)

    init {
        bootstrapAccount()
    }

    fun bootstrapAccount() {
        viewModelScope.launch {
            _isBootstrapping.value = true
            _bootstrapError.value = null
            val result = withContext(Dispatchers.IO) {
                cryptoManager.ensureKeyPair()
                repository.ensureUserProfileAndVault(
                    userId = currentUserId,
                    email = initialEmail,
                    displayName = initialDisplayName,
                    photoUrl = initialPhotoUrl,
                    crypto = cryptoManager
                )
            }
            result.onFailure { err ->
                _bootstrapError.value = err.localizedMessage ?: "Failed to initialize encrypted account."
                _snackbarEvents.tryEmit(_bootstrapError.value ?: "Setup error")
            }
            _isBootstrapping.value = false
        }
    }

    fun selectConversation(conversationId: String?) {
        _selectedConversationId.value = conversationId
        voiceEngine.stopPlayback()
        voiceEngine.cancelRecording()
        if (conversationId != null) {
            markConversationRead(conversationId)
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    private fun markConversationRead(conversationId: String) {
        val updated = lastReadTimestamps.value.toMutableMap()
        updated[conversationId] = System.currentTimeMillis() + 5000L
        lastReadTimestamps.value = updated
    }

    fun syncGoogleContacts() {
        if (_syncState.value is SyncState.Syncing) return
        viewModelScope.launch {
            _syncState.value = SyncState.Syncing
            val deviceContacts = contactSyncService.readDeviceEmailContacts()
            val result = repository.syncDeviceContacts(currentUserId, deviceContacts)
            result.onSuccess { matched ->
                _syncState.value = SyncState.Done(
                    matchedCount = matched,
                    scannedCount = deviceContacts.size,
                    timestampMs = System.currentTimeMillis()
                )
                val msg = if (matched > 0) {
                    "Synced $matched Cipher contact${if (matched == 1) "" else "s"} from ${deviceContacts.size} emails"
                } else {
                    "Scanned ${deviceContacts.size} emails — no new Cipher contacts found yet"
                }
                _snackbarEvents.tryEmit(msg)
            }.onFailure { err ->
                val msg = err.localizedMessage ?: "Contact sync failed"
                _syncState.value = SyncState.Error(msg)
                _snackbarEvents.tryEmit(msg)
            }
        }
    }

    fun addContactByEmail(email: String, onSuccess: (SyncedContact) -> Unit = {}) {
        viewModelScope.launch {
            val result = repository.addContactByEmail(currentUserId, email)
            result.onSuccess { contact ->
                _snackbarEvents.tryEmit("Added ${contact.displayName} with verified E2E key")
                onSuccess(contact)
            }.onFailure { err ->
                _snackbarEvents.tryEmit(err.localizedMessage ?: "Could not add contact")
            }
        }
    }

    fun openChatWithContact(contact: SyncedContact) {
        val profile = (userProfile.value as? UiState.Success)?.data ?: UserProfile(
            id = currentUserId,
            userId = currentUserId,
            email = initialEmail,
            displayName = initialDisplayName,
            photoUrl = initialPhotoUrl,
            publicKeyB64 = cryptoManager.publicKeyB64,
            safetyFingerprint = cryptoManager.safetyFingerprint
        )
        viewModelScope.launch {
            val result = repository.startOrGetConversation(profile, contact, cryptoManager)
            result.onSuccess { convId ->
                selectConversation(convId)
            }.onFailure { err ->
                _snackbarEvents.tryEmit(err.localizedMessage ?: "Could not open chat")
            }
        }
    }

    fun toggleContactVerified(contactUid: String, currentVerified: Boolean) {
        viewModelScope.launch {
            val result = repository.setContactVerified(currentUserId, contactUid, !currentVerified)
            result.onSuccess {
                _snackbarEvents.tryEmit(
                    if (!currentVerified) "Safety number marked verified" else "Verification cleared"
                )
            }.onFailure { err ->
                _snackbarEvents.tryEmit(err.localizedMessage ?: "Failed to update verification")
            }
        }
    }

    fun sendTextMessage(text: String) {
        val item = activeConversation.value ?: return
        viewModelScope.launch {
            val result = repository.sendTextMessage(
                userId = currentUserId,
                conversation = item.conversation,
                peerPublicKeyB64 = item.peerPublicKeyB64,
                plaintext = text,
                crypto = cryptoManager
            )
            result.onSuccess {
                markConversationRead(item.conversation.id)
            }.onFailure { err ->
                _snackbarEvents.tryEmit(err.localizedMessage ?: "Failed to send encrypted message")
            }
        }
    }

    fun startVoiceRecording() {
        val res = voiceEngine.startRecording(viewModelScope) {
            stopAndSendVoiceRecording()
        }
        res.onFailure { err ->
            _snackbarEvents.tryEmit(err.localizedMessage ?: "Could not start microphone recording")
        }
    }

    fun cancelVoiceRecording() {
        voiceEngine.cancelRecording()
    }

    fun stopAndSendVoiceRecording() {
        val item = activeConversation.value ?: run {
            voiceEngine.cancelRecording()
            return
        }
        val clipResult = voiceEngine.stopRecordingAndCollect()
        clipResult.onSuccess { clip ->
            viewModelScope.launch {
                val result = repository.sendVoiceMessage(
                    userId = currentUserId,
                    conversation = item.conversation,
                    peerPublicKeyB64 = item.peerPublicKeyB64,
                    audioBytes = clip.bytes,
                    durationMs = clip.durationMs,
                    waveform = clip.waveform,
                    mimeType = clip.mimeType,
                    crypto = cryptoManager
                )
                result.onSuccess {
                    markConversationRead(item.conversation.id)
                }.onFailure { err ->
                    _snackbarEvents.tryEmit(err.localizedMessage ?: "Failed to send voice note")
                }
            }
        }.onFailure { err ->
            _snackbarEvents.tryEmit(err.localizedMessage ?: "Voice note discarded")
        }
    }

    fun playOrToggleVoiceMessage(message: DecryptedMessage) {
        val item = activeConversation.value ?: return
        viewModelScope.launch {
            val current = voiceEngine.playbackState.value
            if (current.playingMessageId == message.id) {
                voiceEngine.playOrToggle(message.id, ByteArray(0), viewModelScope)
                return@launch
            }
            val decryptedBytes = withContext(Dispatchers.Default) {
                try {
                    cryptoManager.decryptVoiceBytes(
                        EncryptedPayload(message.ciphertextB64, message.ivB64),
                        item.peerPublicKeyB64,
                        item.conversation.id
                    )
                } catch (_: Exception) {
                    null
                }
            }
            if (decryptedBytes == null) {
                _snackbarEvents.tryEmit("Unable to decrypt voice note with current key")
                return@launch
            }
            val playResult = voiceEngine.playOrToggle(message.id, decryptedBytes, viewModelScope)
            playResult.onFailure { err ->
                _snackbarEvents.tryEmit(err.localizedMessage ?: "Playback failed")
            }
        }
    }

    fun seekVoiceMessage(messageId: String, fraction: Float) {
        voiceEngine.seekTo(messageId, fraction)
    }

    fun cyclePlaybackSpeed() {
        voiceEngine.cyclePlaybackSpeed()
    }

    fun deleteMessage(messageId: String) {
        val convId = _selectedConversationId.value ?: return
        viewModelScope.launch {
            val result = repository.deleteMessage(currentUserId, convId, messageId)
            result.onFailure { err ->
                _snackbarEvents.tryEmit(err.localizedMessage ?: "Could not delete message")
            }
        }
    }

    fun updatePreferences(notificationsEnabled: Boolean, autoSyncContacts: Boolean) {
        viewModelScope.launch {
            val result = repository.updatePreferences(currentUserId, notificationsEnabled, autoSyncContacts)
            result.onFailure { err ->
                _snackbarEvents.tryEmit(err.localizedMessage ?: "Failed to save preference")
            }
        }
    }

    fun notifyMessage(text: String) {
        _snackbarEvents.tryEmit(text)
    }

    fun cleanupBeforeSignOut() {
        voiceEngine.releaseAndClearCache()
    }

    override fun onCleared() {
        super.onCleared()
        voiceEngine.releaseAndClearCache()
    }

    private fun mapAndDecryptConversation(
        conv: Conversation,
        contactMap: Map<String, SyncedContact>,
        readMap: Map<String, Long>
    ): ConversationItem {
        val isSelf = conv.selfVault || conv.memberUids.size == 1
        val peerUid = if (isSelf) currentUserId else conv.memberUids.firstOrNull { it != currentUserId } ?: currentUserId
        val matchedContact = contactMap[peerUid]
        val title = when {
            isSelf -> "My Encrypted Notes"
            matchedContact != null -> matchedContact.displayName
            else -> conv.memberNames[peerUid] ?: "Cipher Contact"
        }
        val photo = if (isSelf) {
            conv.memberPhotos?.get(currentUserId) ?: initialPhotoUrl
        } else {
            matchedContact?.photoUrl ?: conv.memberPhotos?.get(peerUid)
        }
        val peerPubKey = if (isSelf) {
            cryptoManager.publicKeyB64
        } else {
            matchedContact?.publicKeyB64 ?: conv.memberPublicKeys[peerUid].orEmpty()
        }
        val peerFingerprint = if (isSelf) {
            cryptoManager.safetyFingerprint
        } else {
            matchedContact?.safetyFingerprint ?: conv.memberFingerprints[peerUid].orEmpty()
        }
        val safetyNumber = if (isSelf) {
            cryptoManager.safetyFingerprint
        } else {
            cryptoManager.computeSafetyNumber(peerPubKey)
        }

        val lastType = MessageType.fromRaw(conv.lastMessageType)
        val preview = when {
            lastType == MessageType.VOICE -> "Voice message · ${formatDurationMs(conv.lastVoiceDurationMs)}"
            conv.lastCiphertextB64.isBlank() || conv.lastIvB64.isBlank() -> "Encrypted chat ready"
            else -> try {
                cryptoManager.decryptText(
                    EncryptedPayload(conv.lastCiphertextB64, conv.lastIvB64),
                    peerPubKey,
                    conv.id
                )
            } catch (_: Exception) {
                "Encrypted message"
            }
        }

        val lastTime = conv.lastMessageAt?.toDate()?.time ?: 0L
        val lastRead = readMap[conv.id] ?: 0L
        val isUnread = !isSelf &&
            conv.lastSenderUid.isNotBlank() &&
            conv.lastSenderUid != currentUserId &&
            lastTime > lastRead &&
            _selectedConversationId.value != conv.id

        return ConversationItem(
            conversation = conv,
            peerUid = peerUid,
            title = title,
            photoUrl = photo,
            peerPublicKeyB64 = peerPubKey,
            peerFingerprint = peerFingerprint,
            safetyNumber = safetyNumber,
            decryptedPreview = preview,
            isUnread = isUnread,
            isVerified = isSelf || (matchedContact?.verified == true)
        )
    }

    private fun dispatchNotificationsIfNeeded(items: List<ConversationItem>) {
        val prefs = (userProfile.value as? UiState.Success)?.data
        val enabled = prefs?.notificationsEnabled ?: true
        if (!notificationsPrimed) {
            items.forEach { item ->
                val ts = item.conversation.lastMessageAt?.toDate()?.time ?: 0L
                lastNotifiedMessageAt[item.conversation.id] = ts
            }
            notificationsPrimed = true
            return
        }
        if (!enabled) return
        items.forEach { item ->
            val convId = item.conversation.id
            val ts = item.conversation.lastMessageAt?.toDate()?.time ?: 0L
            val prev = lastNotifiedMessageAt[convId] ?: 0L
            val fromOther = item.conversation.lastSenderUid.isNotBlank() &&
                item.conversation.lastSenderUid != currentUserId
            if (fromOther && ts > prev && _selectedConversationId.value != convId) {
                lastNotifiedMessageAt[convId] = ts
                NotificationHelper.showIncomingMessageNotification(
                    context = appContext,
                    conversationId = convId,
                    senderName = item.title,
                    decryptedPreview = item.decryptedPreview
                )
            } else if (ts > prev) {
                lastNotifiedMessageAt[convId] = ts
            }
        }
    }

    private suspend fun handleStreamError(
        stream: String,
        error: Throwable,
        emitError: suspend (String) -> Unit
    ) {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val rootError = firestoreError ?: error
        Log.w(TAG, "Error observing $stream", rootError)
        emitError(rootError.localizedMessage ?: "Failed to load $stream")
    }

    companion object {
        private const val TAG = "MessengerVM"
        private const val STOP_TIMEOUT_MS = 5000L
    }
}
