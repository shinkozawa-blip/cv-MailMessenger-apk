package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.EnhancedEncryption
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.data.model.ConversationItem
import com.example.data.model.DecryptedMessage
import com.example.data.model.MessageType
import com.example.data.model.UiState
import com.example.data.voice.PlaybackUiState
import com.example.data.voice.RecordingUiState
import com.example.data.voice.formatDurationMs
import com.example.ui.components.AvatarBadge
import com.example.ui.components.MessagePayloadSheet
import com.example.ui.components.SafetyNumberSheet
import com.example.ui.components.VoiceWaveformBars
import com.example.ui.theme.CipherIncomingDark
import com.example.ui.theme.CipherIncomingLight
import com.example.ui.theme.CipherOutgoingDark
import com.example.ui.theme.CipherOutgoingLight
import com.example.ui.theme.CipherRecordRed
import com.example.ui.theme.CipherVerifiedEmerald
import com.example.ui.theme.JetBrainsMono
import java.text.SimpleDateFormat
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    conversation: ConversationItem,
    messagesState: UiState<List<DecryptedMessage>>,
    recordingState: RecordingUiState,
    playbackState: PlaybackUiState,
    showBackButton: Boolean,
    onBack: () -> Unit,
    onSendText: (String) -> Unit,
    onStartRecording: () -> Unit,
    onCancelRecording: () -> Unit,
    onSendRecording: () -> Unit,
    onPlayVoice: (DecryptedMessage) -> Unit,
    onSeekVoice: (String, Float) -> Unit,
    onCycleSpeed: () -> Unit,
    onDeleteMessage: (String) -> Unit,
    onToggleVerified: () -> Unit,
    onCopyFeedback: (String) -> Unit,
    onPermissionDeniedMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var draft by remember(conversation.conversation.id) { mutableStateOf("") }
    var showSafetySheet by remember { mutableStateOf(false) }
    var inspectedMessage by remember { mutableStateOf<DecryptedMessage?>(null) }
    val listState = rememberLazyListState()

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) onStartRecording()
        else onPermissionDeniedMessage("Microphone permission is required to record voice messages.")
    }

    val startVoiceWithPermission = {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) onStartRecording()
        else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    if (showBackButton) {
        BackHandler(onBack = onBack)
    }

    if (showSafetySheet) {
        SafetyNumberSheet(
            title = conversation.title,
            safetyNumber = conversation.safetyNumber,
            fingerprint = conversation.peerFingerprint,
            isSelfVault = conversation.conversation.selfVault,
            isVerified = conversation.isVerified,
            onToggleVerified = if (conversation.conversation.selfVault) null else onToggleVerified,
            onCopy = onCopyFeedback,
            onDismiss = { showSafetySheet = false }
        )
    }

    inspectedMessage?.let { msg ->
        MessagePayloadSheet(
            message = msg,
            onDismiss = { inspectedMessage = null }
        )
    }

    val messagesList = (messagesState as? UiState.Success)?.data.orEmpty()
    LaunchedEffect(messagesList.size) {
        if (messagesList.isNotEmpty()) {
            listState.animateScrollToItem(messagesList.lastIndex)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        TopAppBar(
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest
            ),
            navigationIcon = {
                if (showBackButton) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("chat_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back to chats"
                        )
                    }
                }
            },
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    AvatarBadge(
                        name = conversation.title,
                        photoUrl = conversation.photoUrl,
                        size = 40.dp,
                        isVault = conversation.conversation.selfVault,
                        isVerified = conversation.isVerified
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = conversation.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = CipherVerifiedEmerald,
                                modifier = Modifier.size(11.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (conversation.isVerified) "Encrypted · Verified" else "End-to-end encrypted",
                                style = MaterialTheme.typography.labelMedium,
                                color = CipherVerifiedEmerald,
                                maxLines = 1
                            )
                        }
                    }
                }
            },
            actions = {
                IconButton(
                    onClick = { showSafetySheet = true },
                    modifier = Modifier.testTag("verify_safety_number_button")
                ) {
                    Icon(
                        imageVector = if (conversation.isVerified) Icons.Rounded.VerifiedUser else Icons.Outlined.Shield,
                        contentDescription = "Verify safety number",
                        tint = if (conversation.isVerified) CipherVerifiedEmerald else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        )

        // Messages area
        Box(modifier = Modifier.weight(1f)) {
            when (messagesState) {
                is UiState.Loading -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                is UiState.Error -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = messagesState.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                is UiState.Success -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item(key = "e2e_notice") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Lock,
                                            contentDescription = null,
                                            tint = CipherVerifiedEmerald,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Text(
                                            text = if (conversation.conversation.selfVault) {
                                                "Your notes & voice memos are encrypted on-device before syncing."
                                            } else {
                                                "Messages and voice notes are end-to-end encrypted."
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }

                        items(messagesList, key = { it.id }) { msg ->
                            MessageBubbleRow(
                                message = msg,
                                playbackState = playbackState,
                                onPlayVoice = { onPlayVoice(msg) },
                                onSeekVoice = { frac -> onSeekVoice(msg.id, frac) },
                                onCycleSpeed = onCycleSpeed,
                                onInspect = { inspectedMessage = msg },
                                onDelete = { onDeleteMessage(msg.id) }
                            )
                        }
                    }
                }
            }
        }

        // Composer / Live Voice Recorder Bar
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            tonalElevation = 2.dp,
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
        ) {
            AnimatedContent(
                targetState = recordingState.isRecording,
                label = "composer_switch"
            ) { isRecording ->
                if (isRecording) {
                    VoiceRecordingBar(
                        recordingState = recordingState,
                        onCancel = onCancelRecording,
                        onSend = onSendRecording
                    )
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            TextField(
                                value = draft,
                                onValueChange = { if (it.length <= 4000) draft = it },
                                placeholder = {
                                    Text(
                                        "Encrypted message…",
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                },
                                maxLines = 4,
                                colors = TextFieldDefaults.colors(
                                    focusedContainerColor = Color.Transparent,
                                    unfocusedContainerColor = Color.Transparent,
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("message_input")
                            )
                        }

                        if (draft.isNotBlank()) {
                            IconButton(
                                onClick = {
                                    val text = draft
                                    draft = ""
                                    onSendText(text)
                                },
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                                    .testTag("send_message_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.Send,
                                    contentDescription = "Send encrypted message",
                                    tint = MaterialTheme.colorScheme.onPrimary
                                )
                            }
                        } else {
                            IconButton(
                                onClick = startVoiceWithPermission,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer)
                                    .testTag("record_voice_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Mic,
                                    contentDescription = "Record voice note",
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubbleRow(
    message: DecryptedMessage,
    playbackState: PlaybackUiState,
    onPlayVoice: () -> Unit,
    onSeekVoice: (Float) -> Unit,
    onCycleSpeed: () -> Unit,
    onInspect: () -> Unit,
    onDelete: () -> Unit
) {
    val isDark = isSystemInDarkTheme()
    val bubbleColor = if (message.isMine) {
        if (isDark) CipherOutgoingDark else CipherOutgoingLight
    } else {
        if (isDark) CipherIncomingDark else CipherIncomingLight
    }
    val textColor = if (message.isMine) Color.White else MaterialTheme.colorScheme.onSurface
    val metaColor = if (message.isMine) Color.White.copy(alpha = 0.72f) else MaterialTheme.colorScheme.onSurfaceVariant
    val bubbleShape = if (message.isMine) {
        RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp)
    } else {
        RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 6.dp, bottomEnd = 20.dp)
    }
    var menuExpanded by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = if (message.isMine) Alignment.CenterEnd else Alignment.CenterStart
    ) {
        Box {
            Surface(
                shape = bubbleShape,
                color = bubbleColor,
                shadowElevation = if (!message.isMine && !isDark) 1.dp else 0.dp,
                modifier = Modifier
                    .widthIn(max = 310.dp)
                    .clip(bubbleShape)
                    .combinedClickable(
                        onClick = {},
                        onLongClick = { menuExpanded = true }
                    )
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    if (message.type == MessageType.VOICE) {
                        val isThisActive = playbackState.playingMessageId == message.id
                        val isPlaying = isThisActive && playbackState.isPlaying
                        val durationMs = if (isThisActive && playbackState.durationMs > 0L) {
                            playbackState.durationMs
                        } else message.voiceDurationMs
                        val progress = if (isThisActive && playbackState.durationMs > 0L) {
                            (playbackState.positionMs.toFloat() / playbackState.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else 0f

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.width(230.dp)
                        ) {
                            IconButton(
                                onClick = onPlayVoice,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (message.isMine) Color.White.copy(alpha = 0.2f)
                                        else MaterialTheme.colorScheme.primaryContainer
                                    )
                                    .testTag("play_voice_${message.id}")
                            ) {
                                Icon(
                                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = if (isPlaying) "Pause voice note" else "Play voice note",
                                    tint = if (message.isMine) Color.White else MaterialTheme.colorScheme.primary
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                VoiceWaveformBars(
                                    amplitudes = message.waveform,
                                    progress = progress,
                                    activeColor = if (message.isMine) Color.White else MaterialTheme.colorScheme.primary,
                                    inactiveColor = if (message.isMine) Color.White.copy(alpha = 0.35f)
                                    else MaterialTheme.colorScheme.outline,
                                    onSeek = onSeekVoice,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (isThisActive) {
                                            formatDurationMs(playbackState.positionMs)
                                        } else {
                                            formatDurationMs(durationMs)
                                        },
                                        fontFamily = JetBrainsMono,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = metaColor
                                    )
                                    if (isThisActive) {
                                        Surface(
                                            onClick = onCycleSpeed,
                                            shape = RoundedCornerShape(8.dp),
                                            color = if (message.isMine) Color.White.copy(alpha = 0.18f)
                                            else MaterialTheme.colorScheme.surfaceContainerHigh
                                        ) {
                                            Text(
                                                text = if (playbackState.speed == 1.0f) "1x"
                                                else "${playbackState.speed}x",
                                                fontFamily = JetBrainsMono,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = textColor,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Text(
                            text = message.textContent,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (message.decryptionFailed) metaColor else textColor
                        )
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.align(Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val timeText = message.createdAt?.toDate()?.let {
                            SimpleDateFormat("h:mm a", Locale.getDefault()).format(it)
                        } ?: "Sending…"
                        Text(
                            text = timeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = metaColor
                        )
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = "End-to-end encrypted",
                            tint = metaColor,
                            modifier = Modifier.size(10.dp)
                        )
                        if (message.isMine) {
                            Icon(
                                imageVector = Icons.Rounded.DoneAll,
                                contentDescription = "Sent",
                                tint = metaColor,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }
                }
            }

            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false }
            ) {
                DropdownMenuItem(
                    text = { Text("Inspect encrypted payload") },
                    leadingIcon = { Icon(Icons.Outlined.EnhancedEncryption, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onInspect()
                    }
                )
                if (message.isMine) {
                    DropdownMenuItem(
                        text = { Text("Delete message") },
                        leadingIcon = { Icon(Icons.Outlined.DeleteOutline, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onDelete()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun VoiceRecordingBar(
    recordingState: RecordingUiState,
    onCancel: () -> Unit,
    onSend: () -> Unit
) {
    val pulseTransition = rememberInfiniteTransition(label = "rec_pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.25f,
        animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse),
        label = "rec_dot"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        IconButton(
            onClick = onCancel,
            modifier = Modifier
                .size(48.dp)
                .testTag("cancel_recording_button")
        ) {
            Icon(
                imageVector = Icons.Outlined.DeleteOutline,
                contentDescription = "Cancel recording",
                tint = CipherRecordRed
            )
        }

        Surface(
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(24.dp),
            color = CipherRecordRed.copy(alpha = 0.1f)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .alpha(pulseAlpha)
                        .clip(CircleShape)
                        .background(CipherRecordRed)
                )
                Text(
                    text = formatDurationMs(recordingState.elapsedMs),
                    fontFamily = JetBrainsMono,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                VoiceWaveformBars(
                    amplitudes = recordingState.liveAmplitudes.ifEmpty { List(16) { 14 } },
                    progress = 1f,
                    activeColor = CipherRecordRed,
                    inactiveColor = CipherRecordRed.copy(alpha = 0.3f),
                    modifier = Modifier.weight(1f)
                )
            }
        }

        IconButton(
            onClick = onSend,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
                .testTag("send_voice_button")
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.Send,
                contentDescription = "Send encrypted voice note",
                tint = MaterialTheme.colorScheme.onPrimary
            )
        }
    }
}
