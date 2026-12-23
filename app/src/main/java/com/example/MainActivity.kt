package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.data.contacts.ContactSyncService
import com.example.data.crypto.CryptoManager
import com.example.data.notifications.NotificationHelper
import com.example.data.repository.MessengerRepository
import com.example.data.repository.signOutUser
import com.example.data.voice.VoiceEngine
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.ChatScreen
import com.example.ui.screens.ChatsScreen
import com.example.ui.screens.ContactsScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.CipherTheme
import com.example.ui.theme.CipherVerifiedEmerald
import com.example.ui.viewmodel.MessengerViewModel
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.flow.MutableStateFlow

private enum class MainTab(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String
) {
    CHATS("Chats", Icons.Rounded.ChatBubble, Icons.Outlined.ChatBubbleOutline, "nav_chats"),
    CONTACTS("Contacts", Icons.Rounded.Contacts, Icons.Outlined.Contacts, "nav_contacts"),
    SETTINGS("Settings", Icons.Rounded.Settings, Icons.Outlined.Settings, "nav_settings")
}

class MainActivity : ComponentActivity() {

    private val pendingConversationId = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        NotificationHelper.ensureChannel(this)
        pendingConversationId.value = intent?.getStringExtra(NotificationHelper.EXTRA_CONVERSATION_ID)

        setContent {
            CipherTheme {
                val deepLinkConvId by pendingConversationId.collectAsStateWithLifecycle()
                CipherAppRoot(
                    deepLinkConversationId = deepLinkConvId,
                    onConsumeDeepLink = { pendingConversationId.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(NotificationHelper.EXTRA_CONVERSATION_ID)?.let {
            pendingConversationId.value = it
        }
    }
}

@Composable
private fun CipherAppRoot(
    deepLinkConversationId: String?,
    onConsumeDeepLink: () -> Unit
) {
    var currentUser by remember { mutableStateOf(Firebase.auth.currentUser) }

    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener { auth ->
            currentUser = auth.currentUser
        }
        Firebase.auth.addAuthStateListener(listener)
        onDispose {
            Firebase.auth.removeAuthStateListener(listener)
        }
    }

    val user = currentUser
    if (user == null) {
        AuthScreen(onAuthSuccess = { currentUser = Firebase.auth.currentUser })
    } else {
        key(user.uid) {
            val email = user.email.orEmpty().ifBlank { "${user.uid}@cipher.local" }
            val displayName = user.displayName.orEmpty().ifBlank { email.substringBefore("@") }
            val photoUrl = user.photoUrl?.toString()

            val viewModel: MessengerViewModel = viewModel(
                key = user.uid,
                factory = viewModelFactory {
                    initializer {
                        val app = checkNotNull(this[APPLICATION_KEY]) {
                            "APPLICATION_KEY missing from CreationExtras"
                        }
                        val databaseId = app.getString(R.string.firestore_database_id)
                        val db = FirebaseFirestore.getInstance(databaseId)
                        MessengerViewModel(
                            appContext = app,
                            repository = MessengerRepository(db),
                            cryptoManager = CryptoManager(app, user.uid),
                            contactSyncService = ContactSyncService(app),
                            voiceEngine = VoiceEngine(app),
                            currentUserId = user.uid,
                            initialEmail = email,
                            initialDisplayName = displayName,
                            initialPhotoUrl = photoUrl
                        )
                    }
                }
            )

            CipherMainShell(
                viewModel = viewModel,
                fallbackEmail = email,
                fallbackName = displayName,
                fallbackPhoto = photoUrl,
                deepLinkConversationId = deepLinkConversationId,
                onConsumeDeepLink = onConsumeDeepLink
            )
        }
    }
}

@Composable
private fun CipherMainShell(
    viewModel: MessengerViewModel,
    fallbackEmail: String,
    fallbackName: String,
    fallbackPhoto: String?,
    deepLinkConversationId: String?,
    onConsumeDeepLink: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val snackbarHostState = remember { SnackbarHostState() }

    var activeTab by remember { mutableStateOf(MainTab.CHATS) }
    val conversationsState by viewModel.conversations.collectAsStateWithLifecycle()
    val contactsState by viewModel.contacts.collectAsStateWithLifecycle()
    val profileState by viewModel.userProfile.collectAsStateWithLifecycle()
    val selectedConversationId by viewModel.selectedConversationId.collectAsStateWithLifecycle()
    val activeConversation by viewModel.activeConversation.collectAsStateWithLifecycle()
    val activeMessages by viewModel.activeMessages.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val isBootstrapping by viewModel.isBootstrapping.collectAsStateWithLifecycle()
    val bootstrapError by viewModel.bootstrapError.collectAsStateWithLifecycle()
    val recordingState by viewModel.recordingState.collectAsStateWithLifecycle()
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel) {
        viewModel.snackbarEvents.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    LaunchedEffect(deepLinkConversationId) {
        if (!deepLinkConversationId.isNullOrBlank() && deepLinkConversationId != "cipher_test") {
            activeTab = MainTab.CHATS
            viewModel.selectConversation(deepLinkConversationId)
            onConsumeDeepLink()
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpanded = maxWidth >= 720.dp
        val isChatOpenFullScreen = !isExpanded && activeConversation != null

        if (isChatOpenFullScreen) {
            val conv = activeConversation!!
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                contentWindowInsets = WindowInsets(0, 0, 0, 0)
            ) { innerPadding ->
                ChatScreen(
                    conversation = conv,
                    messagesState = activeMessages,
                    recordingState = recordingState,
                    playbackState = playbackState,
                    showBackButton = true,
                    onBack = { viewModel.selectConversation(null) },
                    onSendText = viewModel::sendTextMessage,
                    onStartRecording = viewModel::startVoiceRecording,
                    onCancelRecording = viewModel::cancelVoiceRecording,
                    onSendRecording = viewModel::stopAndSendVoiceRecording,
                    onPlayVoice = viewModel::playOrToggleVoiceMessage,
                    onSeekVoice = viewModel::seekVoiceMessage,
                    onCycleSpeed = viewModel::cyclePlaybackSpeed,
                    onDeleteMessage = viewModel::deleteMessage,
                    onToggleVerified = { viewModel.toggleContactVerified(conv.peerUid, conv.isVerified) },
                    onCopyFeedback = viewModel::notifyMessage,
                    onPermissionDeniedMessage = viewModel::notifyMessage,
                    modifier = Modifier.padding(innerPadding)
                )
            }
        } else {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                contentWindowInsets = WindowInsets.safeDrawing,
                bottomBar = {
                    if (!isExpanded) {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                            windowInsets = WindowInsets.navigationBars
                        ) {
                            MainTab.entries.forEach { tab ->
                                val selected = activeTab == tab
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { activeTab = tab },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.label
                                        )
                                    },
                                    label = { Text(tab.label) },
                                    modifier = Modifier.testTag(tab.tag)
                                )
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    if (isExpanded) {
                        NavigationRail(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                            modifier = Modifier
                                .fillMaxHeight()
                                .windowInsetsPadding(WindowInsets.navigationBars)
                        ) {
                            MainTab.entries.forEach { tab ->
                                val selected = activeTab == tab
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = { activeTab = tab },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.label
                                        )
                                    },
                                    label = { Text(tab.label) },
                                    modifier = Modifier.testTag(tab.tag)
                                )
                            }
                        }
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }

                    val listPaneModifier = if (isExpanded && activeTab == MainTab.CHATS) {
                        Modifier.width(360.dp).fillMaxHeight()
                    } else {
                        Modifier.weight(1f).fillMaxHeight()
                    }

                    Box(modifier = listPaneModifier) {
                        when (activeTab) {
                            MainTab.CHATS -> ChatsScreen(
                                conversationsState = conversationsState,
                                selectedConversationId = selectedConversationId,
                                searchQuery = searchQuery,
                                isBootstrapping = isBootstrapping,
                                bootstrapError = bootstrapError,
                                onSearchChange = viewModel::updateSearchQuery,
                                onSelectConversation = { id -> viewModel.selectConversation(id) },
                                onNewChatClick = { activeTab = MainTab.CONTACTS },
                                onRetryBootstrap = viewModel::bootstrapAccount
                            )

                            MainTab.CONTACTS -> ContactsScreen(
                                contactsState = contactsState,
                                syncState = syncState,
                                onSyncContacts = viewModel::syncGoogleContacts,
                                onAddByEmail = { email ->
                                    viewModel.addContactByEmail(email) { contact ->
                                        viewModel.openChatWithContact(contact)
                                        activeTab = MainTab.CHATS
                                    }
                                },
                                onOpenChat = { contact ->
                                    viewModel.openChatWithContact(contact)
                                    activeTab = MainTab.CHATS
                                },
                                onPermissionDeniedMessage = viewModel::notifyMessage
                            )

                            MainTab.SETTINGS -> SettingsScreen(
                                profileState = profileState,
                                fallbackEmail = fallbackEmail,
                                fallbackName = fallbackName,
                                fallbackPhoto = fallbackPhoto,
                                myFingerprint = viewModel.cryptoManager.safetyFingerprint,
                                onUpdatePreferences = viewModel::updatePreferences,
                                onSignOut = {
                                    signOutUser(
                                        credentialManager = credentialManager,
                                        scope = scope,
                                        onBeforeSignOut = { viewModel.cleanupBeforeSignOut() }
                                    )
                                },
                                onFeedback = viewModel::notifyMessage
                            )
                        }
                    }

                    // Expanded List-Detail Split View for Chats
                    if (isExpanded && activeTab == MainTab.CHATS) {
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            val conv = activeConversation
                            if (conv != null) {
                                ChatScreen(
                                    conversation = conv,
                                    messagesState = activeMessages,
                                    recordingState = recordingState,
                                    playbackState = playbackState,
                                    showBackButton = false,
                                    onBack = { viewModel.selectConversation(null) },
                                    onSendText = viewModel::sendTextMessage,
                                    onStartRecording = viewModel::startVoiceRecording,
                                    onCancelRecording = viewModel::cancelVoiceRecording,
                                    onSendRecording = viewModel::stopAndSendVoiceRecording,
                                    onPlayVoice = viewModel::playOrToggleVoiceMessage,
                                    onSeekVoice = viewModel::seekVoiceMessage,
                                    onCycleSpeed = viewModel::cyclePlaybackSpeed,
                                    onDeleteMessage = viewModel::deleteMessage,
                                    onToggleVerified = { viewModel.toggleContactVerified(conv.peerUid, conv.isVerified) },
                                    onCopyFeedback = viewModel::notifyMessage,
                                    onPermissionDeniedMessage = viewModel::notifyMessage
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(MaterialTheme.colorScheme.background),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(
                                            imageVector = Icons.Rounded.Lock,
                                            contentDescription = null,
                                            tint = CipherVerifiedEmerald
                                        )
                                        Text(
                                            text = "Select an encrypted conversation",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.padding(top = 8.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
