package com.example.data.voice

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.PlaybackParams
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min

data class RecordingUiState(
    val isRecording: Boolean = false,
    val elapsedMs: Long = 0L,
    val liveAmplitudes: List<Int> = emptyList(),
    val maxDurationMs: Long = MAX_VOICE_DURATION_MS
)

data class PlaybackUiState(
    val playingMessageId: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1.0f
)

const val MAX_VOICE_DURATION_MS = 60_000L // ~180 KB raw @ 24 kbps AAC, safely under Firestore 1 MiB limit

data class RecordedVoiceClip(
    val bytes: ByteArray,
    val durationMs: Long,
    val waveform: List<Int>,
    val mimeType: String = "audio/mp4"
)

class VoiceEngine(private val context: Context) {

    private val appContext = context.applicationContext
    private val cacheDir = File(appContext.cacheDir, "voice_cache").apply { mkdirs() }

    private var recorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var recordingStartedAtMs: Long = 0L
    private val rawAmplitudes = mutableListOf<Int>()
    private var amplitudeJob: Job? = null

    private var mediaPlayer: MediaPlayer? = null
    private var progressJob: Job? = null
    private var currentPlaybackFile: File? = null

    private val _recordingState = MutableStateFlow(RecordingUiState())
    val recordingState: StateFlow<RecordingUiState> = _recordingState.asStateFlow()

    private val _playbackState = MutableStateFlow(PlaybackUiState())
    val playbackState: StateFlow<PlaybackUiState> = _playbackState.asStateFlow()

    fun startRecording(scope: CoroutineScope, onMaxReached: () -> Unit = {}): Result<Unit> = try {
        stopPlayback()
        cancelRecording()

        val output = File(cacheDir, "rec_${System.currentTimeMillis()}.m4a")
        recordingFile = output
        rawAmplitudes.clear()
        recordingStartedAtMs = System.currentTimeMillis()

        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(appContext)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        mr.apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioChannels(1)
            setAudioSamplingRate(16_000)
            setAudioEncodingBitRate(24_000)
            setMaxDuration(MAX_VOICE_DURATION_MS.toInt())
            setOutputFile(output.absolutePath)
            prepare()
            start()
        }
        recorder = mr

        _recordingState.value = RecordingUiState(
            isRecording = true,
            elapsedMs = 0L,
            liveAmplitudes = emptyList()
        )

        amplitudeJob = scope.launch(Dispatchers.Main) {
            while (isActive && recorder != null) {
                val elapsed = System.currentTimeMillis() - recordingStartedAtMs
                val amp = try {
                    recorder?.maxAmplitude ?: 0
                } catch (_: Exception) {
                    0
                }
                val normalized = ((amp / 32767.0) * 100.0).toInt().coerceIn(6, 100)
                rawAmplitudes.add(normalized)
                _recordingState.value = RecordingUiState(
                    isRecording = true,
                    elapsedMs = min(elapsed, MAX_VOICE_DURATION_MS),
                    liveAmplitudes = rawAmplitudes.takeLast(32)
                )
                if (elapsed >= MAX_VOICE_DURATION_MS) {
                    onMaxReached()
                    break
                }
                delay(80L)
            }
        }
        Result.success(Unit)
    } catch (e: Exception) {
        cancelRecording()
        Result.failure(e)
    }

    fun stopRecordingAndCollect(): Result<RecordedVoiceClip> {
        val started = recordingStartedAtMs
        val output = recordingFile
        val mr = recorder
        amplitudeJob?.cancel()
        amplitudeJob = null
        recorder = null
        recordingFile = null
        _recordingState.value = RecordingUiState()

        if (mr == null || output == null) {
            return Result.failure(IllegalStateException("No active voice recording"))
        }

        return try {
            try {
                mr.stop()
            } catch (_: Exception) {
                // Short recording stop errors handled cleanly below
            } finally {
                try {
                    mr.release()
                } catch (_: Exception) {
                }
            }
            val duration = (System.currentTimeMillis() - started).coerceAtLeast(350L)
            if (!output.exists() || output.length() < 64L) {
                output.delete()
                return Result.failure(IllegalStateException("Voice recording was too short. Hold or wait a moment longer."))
            }
            val bytes = output.readBytes()
            output.delete()
            if (bytes.size > 440_000) {
                return Result.failure(IllegalStateException("Voice note exceeded the 440 KB encrypted message limit."))
            }
            val waveform = downsampleWaveform(rawAmplitudes, 32)
            rawAmplitudes.clear()
            Result.success(RecordedVoiceClip(bytes = bytes, durationMs = duration, waveform = waveform))
        } catch (e: Exception) {
            output.delete()
            Result.failure(e)
        }
    }

    fun cancelRecording() {
        amplitudeJob?.cancel()
        amplitudeJob = null
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
        recordingFile?.delete()
        recordingFile = null
        rawAmplitudes.clear()
        _recordingState.value = RecordingUiState()
    }

    fun playOrToggle(
        messageId: String,
        decryptedAudioBytes: ByteArray,
        scope: CoroutineScope
    ): Result<Unit> {
        val current = _playbackState.value
        if (current.playingMessageId == messageId && mediaPlayer != null) {
            return try {
                if (current.isPlaying) {
                    mediaPlayer?.pause()
                    _playbackState.value = current.copy(isPlaying = false)
                } else {
                    mediaPlayer?.start()
                    _playbackState.value = current.copy(isPlaying = true)
                    startProgressPolling(scope, messageId)
                }
                Result.success(Unit)
            } catch (e: Exception) {
                stopPlayback()
                Result.failure(e)
            }
        }

        stopPlayback()
        return try {
            val tempFile = File(cacheDir, "play_${messageId.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.m4a")
            FileOutputStream(tempFile).use { it.write(decryptedAudioBytes) }
            currentPlaybackFile = tempFile

            val speed = _playbackState.value.speed
            val mp = MediaPlayer().apply {
                setDataSource(tempFile.absolutePath)
                prepare()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && speed != 1.0f) {
                    playbackParams = PlaybackParams().setSpeed(speed)
                }
                setOnCompletionListener {
                    _playbackState.value = _playbackState.value.copy(
                        isPlaying = false,
                        positionMs = duration.toLong().coerceAtLeast(0L)
                    )
                    progressJob?.cancel()
                    progressJob = null
                }
                start()
            }
            mediaPlayer = mp
            _playbackState.value = PlaybackUiState(
                playingMessageId = messageId,
                isPlaying = true,
                positionMs = 0L,
                durationMs = mp.duration.toLong().coerceAtLeast(1L),
                speed = speed
            )
            startProgressPolling(scope, messageId)
            Result.success(Unit)
        } catch (e: Exception) {
            stopPlayback()
            Result.failure(e)
        }
    }

    fun seekTo(messageId: String, fraction: Float) {
        val current = _playbackState.value
        if (current.playingMessageId != messageId) return
        val mp = mediaPlayer ?: return
        val target = (current.durationMs * fraction.coerceIn(0f, 1f)).toInt()
        try {
            mp.seekTo(target)
            _playbackState.value = current.copy(positionMs = target.toLong())
        } catch (_: Exception) {
        }
    }

    fun cyclePlaybackSpeed() {
        val next = when (_playbackState.value.speed) {
            1.0f -> 1.5f
            1.5f -> 2.0f
            else -> 1.0f
        }
        _playbackState.value = _playbackState.value.copy(speed = next)
        val mp = mediaPlayer ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val wasPlaying = mp.isPlaying
                mp.playbackParams = PlaybackParams().setSpeed(next)
                if (!wasPlaying) mp.pause()
            } catch (_: Exception) {
            }
        }
    }

    private fun startProgressPolling(scope: CoroutineScope, messageId: String) {
        progressJob?.cancel()
        progressJob = scope.launch(Dispatchers.Main) {
            while (isActive && mediaPlayer != null && _playbackState.value.playingMessageId == messageId) {
                val mp = mediaPlayer ?: break
                val pos = try {
                    mp.currentPosition.toLong()
                } catch (_: Exception) {
                    break
                }
                val dur = try {
                    mp.duration.toLong().coerceAtLeast(1L)
                } catch (_: Exception) {
                    _playbackState.value.durationMs
                }
                val playing = try {
                    mp.isPlaying
                } catch (_: Exception) {
                    false
                }
                _playbackState.value = _playbackState.value.copy(
                    positionMs = pos,
                    durationMs = dur,
                    isPlaying = playing
                )
                if (!playing) break
                delay(50L)
            }
        }
    }

    fun stopPlayback() {
        progressJob?.cancel()
        progressJob = null
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        currentPlaybackFile?.delete()
        currentPlaybackFile = null
        _playbackState.value = PlaybackUiState(speed = _playbackState.value.speed)
    }

    fun releaseAndClearCache() {
        cancelRecording()
        stopPlayback()
        try {
            cacheDir.listFiles()?.forEach { it.delete() }
        } catch (_: Exception) {
        }
    }

    private fun downsampleWaveform(samples: List<Int>, targetBars: Int): List<Int> {
        if (samples.isEmpty()) {
            return List(targetBars) { idx ->
                val center = targetBars / 2
                (18 + (center - kotlin.math.abs(idx - center)) * 3).coerceIn(10, 72)
            }
        }
        if (samples.size <= targetBars) {
            return samples.map { it.coerceIn(8, 100) }
        }
        val chunkSize = samples.size.toFloat() / targetBars.toFloat()
        return List(targetBars) { i ->
            val start = (i * chunkSize).toInt().coerceIn(0, samples.lastIndex)
            val end = (((i + 1) * chunkSize).toInt()).coerceIn(start + 1, samples.size)
            val avg = samples.subList(start, end).average().toInt()
            avg.coerceIn(8, 100)
        }
    }
}

fun formatDurationMs(durationMs: Long): String {
    val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return "%d:%02d".format(mins, secs)
}
