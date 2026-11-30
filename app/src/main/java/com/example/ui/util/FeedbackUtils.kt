package com.example.ui.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import com.example.data.model.RestSound
import com.example.domain.RestTimerRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

object FeedbackUtils {

    private const val CHIME_TAG = "RepDayChime"
    private const val CUSTOM_SOUND_FILE_NAME = "custom_rest_sound.audio"
    private const val MAX_CUSTOM_SOUND_BYTES = 10L * 1024L * 1024L
    private const val MAX_CUSTOM_SOUND_DURATION_MS = 5_000L

    private fun resolveVibrator(context: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val mgr = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            mgr?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    fun triggerLightTick(context: Context) {
        runCatching {
            val vibrator = resolveVibrator(context)
            if (vibrator?.hasVibrator() == true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(
                        VibrationEffect.createOneShot(12L, VibrationEffect.DEFAULT_AMPLITUDE)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(12L)
                }
            }
        }
    }

    /**
     * Strong two-pulse pattern (300 ms buzz, 180 ms gap, 300 ms buzz) designed to be felt
     * in a pocket when a rest timer ends.
     */
    fun triggerRestCompleteVibration(context: Context) {
        runCatching {
            val vibrator = resolveVibrator(context) ?: return
            if (!vibrator.hasVibrator()) return
            val timings = longArrayOf(0L, 300L, 180L, 300L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val amplitudes = intArrayOf(0, 255, 0, 255)
                val effect = if (vibrator.hasAmplitudeControl()) {
                    VibrationEffect.createWaveform(timings, amplitudes, -1)
                } else {
                    VibrationEffect.createWaveform(timings, -1)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val attrs = VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_ALARM)
                        .build()
                    vibrator.vibrate(effect, attrs)
                } else {
                    vibrator.vibrate(effect)
                }
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(timings, -1)
            }
        }
    }

    fun isReducedMotionEnabled(context: Context): Boolean {
        return runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        }.getOrDefault(false)
    }

    private data class ChimePlayAttempt(
        val played: Boolean,
        val summary: String
    )

    private fun focusResultLabel(result: Int?): String = when (result) {
        AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> "granted"
        AudioManager.AUDIOFOCUS_REQUEST_FAILED -> "denied"
        AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> "delayed"
        null -> "unavailable"
        else -> "code=$result"
    }

    private fun trackStateLabel(state: Int): String = when (state) {
        AudioTrack.STATE_INITIALIZED -> "INITIALIZED"
        AudioTrack.STATE_UNINITIALIZED -> "UNINITIALIZED"
        AudioTrack.STATE_NO_STATIC_DATA -> "NO_STATIC_DATA"
        else -> state.toString()
    }

    private fun playStateLabel(playState: Int): String = when (playState) {
        AudioTrack.PLAYSTATE_PLAYING -> "PLAYING"
        AudioTrack.PLAYSTATE_PAUSED -> "PAUSED"
        AudioTrack.PLAYSTATE_STOPPED -> "STOPPED"
        else -> playState.toString()
    }

    /**
     * Copies a user-picked audio file into app-private storage so playback stays offline and
     * survives reboots or moves without requiring storage permissions.
     * Returns `(fileUriString, displayName)` or `null` if the file could not be read.
     */
    fun importCustomRestSound(context: Context, sourceUri: Uri): Pair<String, String>? {
        return runCatching {
            val resolver = context.contentResolver
            val displayName = resolver.query(
                sourceUri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
                } else null
            } ?: sourceUri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "Custom sound"

            val tmpFile = File(context.filesDir, "$CUSTOM_SOUND_FILE_NAME.tmp")
            val destFile = File(context.filesDir, CUSTOM_SOUND_FILE_NAME)
            var totalBytes = 0L
            resolver.openInputStream(sourceUri)?.use { input ->
                tmpFile.outputStream().use { output ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        totalBytes += read
                        if (totalBytes > MAX_CUSTOM_SOUND_BYTES) {
                            error("Audio file exceeds 10 MB limit")
                        }
                        output.write(buf, 0, read)
                    }
                    output.flush()
                }
            } ?: error("Could not open audio file")
            if (totalBytes <= 0L) {
                tmpFile.delete()
                error("Selected audio file is empty")
            }
            if (destFile.exists()) destFile.delete()
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
            Uri.fromFile(destFile).toString() to displayName
        }.onFailure { e ->
            Log.w(CHIME_TAG, "importCustomRestSound failed", e)
        }.getOrNull()
    }

    /**
     * Plays the configured rest-complete sound (chime, countdown final/preview, or user audio).
     * When [isTestPreview] is true and [RestSound.COUNTDOWN] is selected, plays the full 3-2-1-GO
     * sequence; during an actual rest-end alert, plays only the 0:00 final tone (the 3-2-1 beeps
     * were scheduled ahead of time by the foreground service).
     */
    suspend fun playRestCompleteSound(
        context: Context,
        restSound: RestSound,
        customSoundUri: String? = null,
        isTestPreview: Boolean = false
    ): String {
        return when (restSound) {
            RestSound.CHIME -> playRestCompleteChime(context)
            RestSound.COUNTDOWN -> if (isTestPreview) {
                playCountdownPreview(context)
            } else {
                playCountdownFinalTone(context)
            }
            RestSound.CUSTOM -> {
                val res = playCustomRestSound(context, customSoundUri)
                if (!isTestPreview && res.startsWith("failed:")) {
                    Log.w(CHIME_TAG, "Custom rest sound failed ($res); falling back to chime")
                    playRestCompleteChime(context)
                } else {
                    res
                }
            }
        }
    }

    /**
     * Plays a ~1.05 s three-tone rising chime (48 kHz, peak ~0.8 full scale).
     */
    suspend fun playRestCompleteChime(context: Context): String =
        playPcmWithFocus(
            context = context,
            pcm = RestTimerRules.synthesizeRestChimePcm(RestTimerRules.CHIME_SAMPLE_RATE),
            sampleRate = RestTimerRules.CHIME_SAMPLE_RATE,
            label = "chime"
        )

    /**
     * Plays one ~120 ms countdown beep (3, 2, or 1 seconds before rest ends).
     */
    suspend fun playCountdownBeep(context: Context): String =
        playPcmWithFocus(
            context = context,
            pcm = RestTimerRules.synthesizeCountdownBeepPcm(RestTimerRules.CHIME_SAMPLE_RATE),
            sampleRate = RestTimerRules.CHIME_SAMPLE_RATE,
            label = "countdown_beep"
        )

    /**
     * Plays the ~500 ms higher final countdown tone at 0:00.
     */
    suspend fun playCountdownFinalTone(context: Context): String =
        playPcmWithFocus(
            context = context,
            pcm = RestTimerRules.synthesizeCountdownFinalTonePcm(RestTimerRules.CHIME_SAMPLE_RATE),
            sampleRate = RestTimerRules.CHIME_SAMPLE_RATE,
            label = "countdown_final"
        )

    /**
     * Plays the full 3-2-1-GO countdown preview for Settings "Play test sound".
     */
    suspend fun playCountdownPreview(context: Context): String =
        playPcmWithFocus(
            context = context,
            pcm = RestTimerRules.synthesizeCountdownPreviewPcm(RestTimerRules.CHIME_SAMPLE_RATE),
            sampleRate = RestTimerRules.CHIME_SAMPLE_RATE,
            label = "countdown_preview"
        )

    private suspend fun playPcmWithFocus(
        context: Context,
        pcm: ShortArray,
        sampleRate: Int,
        label: String
    ): String = withContext(Dispatchers.IO) {
        val durationMs = (pcm.size * 1000L) / sampleRate
        Log.i(CHIME_TAG, "playRestCompleteChime($label) enter: sampleRate=$sampleRate samples=${pcm.size} durationMs=$durationMs")

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val audioAttributes = buildRestAudioAttributes()
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        var focusRequest: AudioFocusRequest? = null
        var focusLabel = "unavailable"
        try {
            if (audioManager != null) {
                try {
                    val (req, res) = requestTransientDuckFocus(audioManager, audioAttributes)
                    focusRequest = req
                    focusLabel = focusResultLabel(res)
                    Log.i(CHIME_TAG, "requestAudioFocus result=$res (granted=${AudioManager.AUDIOFOCUS_REQUEST_GRANTED})")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    focusLabel = "error(${e.javaClass.simpleName})"
                    Log.w(CHIME_TAG, "requestAudioFocus failed", e)
                }
            } else {
                Log.w(CHIME_TAG, "AudioManager unavailable")
            }

            val staticResult = playChimeStatic(audioAttributes, audioFormat, pcm, durationMs, focusLabel)
            if (staticResult.played) {
                staticResult.summary
            } else {
                Log.w(CHIME_TAG, "MODE_STATIC unsuccessful; retrying with MODE_STREAM")
                val streamResult = playChimeStream(audioAttributes, audioFormat, sampleRate, pcm, durationMs, focusLabel)
                if (streamResult.played) {
                    streamResult.summary
                } else {
                    "failed: static(${staticResult.summary}); stream(${streamResult.summary})"
                }
            }
        } catch (e: CancellationException) {
            Log.w(CHIME_TAG, "RepDayChime: chime cancelled")
            throw e
        } catch (e: Exception) {
            Log.w(CHIME_TAG, "playRestCompleteChime($label) failed", e)
            "failed: ${e.javaClass.simpleName}: ${e.message ?: "unknown"} (focus $focusLabel)"
        } finally {
            abandonTransientFocus(audioManager, focusRequest)
        }
    }

    /**
     * Plays a user-selected audio file with USAGE_ASSISTANCE_NAVIGATION_GUIDANCE and transient
     * ducking audio focus, capped at [MAX_CUSTOM_SOUND_DURATION_MS] so long tracks don't linger.
     */
    suspend fun playCustomRestSound(context: Context, uriString: String?): String = withContext(Dispatchers.IO) {
        if (uriString.isNullOrBlank()) {
            Log.w(CHIME_TAG, "playCustomRestSound: no custom sound URI configured")
            return@withContext "failed: choose a sound file first"
        }
        Log.i(CHIME_TAG, "playCustomRestSound enter: uri=$uriString")

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val audioAttributes = buildRestAudioAttributes()
        var focusRequest: AudioFocusRequest? = null
        var focusLabel = "unavailable"
        var player: MediaPlayer? = null
        try {
            if (audioManager != null) {
                try {
                    val (req, res) = requestTransientDuckFocus(audioManager, audioAttributes)
                    focusRequest = req
                    focusLabel = focusResultLabel(res)
                    Log.i(CHIME_TAG, "requestAudioFocus(custom) result=$res (granted=${AudioManager.AUDIOFOCUS_REQUEST_GRANTED})")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    focusLabel = "error(${e.javaClass.simpleName})"
                    Log.w(CHIME_TAG, "requestAudioFocus(custom) failed", e)
                }
            }

            val completed = CompletableDeferred<Unit>()
            val mp = MediaPlayer().apply {
                setAudioAttributes(audioAttributes)
                setDataSource(context, Uri.parse(uriString))
                setOnCompletionListener { completed.complete(Unit) }
                setOnErrorListener { _, what, extra ->
                    Log.w(CHIME_TAG, "MediaPlayer error what=$what extra=$extra")
                    completed.complete(Unit)
                    true
                }
                prepare()
            }
            player = mp
            val reportedDurationMs = mp.duration.takeIf { it > 0 } ?: 0
            val waitCapMs = if (reportedDurationMs > 0) {
                minOf(reportedDurationMs.toLong() + 300L, MAX_CUSTOM_SOUND_DURATION_MS)
            } else {
                MAX_CUSTOM_SOUND_DURATION_MS
            }
            mp.start()
            Log.i(CHIME_TAG, "MediaPlayer started: durationMs=$reportedDurationMs waitCapMs=$waitCapMs")
            withTimeoutOrNull(waitCapMs) {
                completed.await()
            }
            if (mp.isPlaying) {
                mp.stop()
            }
            "played (custom): focus $focusLabel, ${reportedDurationMs}ms"
        } catch (e: CancellationException) {
            Log.w(CHIME_TAG, "RepDayChime: chime cancelled")
            throw e
        } catch (e: Exception) {
            Log.w(CHIME_TAG, "playCustomRestSound failed", e)
            "failed: ${e.javaClass.simpleName}: ${e.message ?: "could not play file"} (focus $focusLabel)"
        } finally {
            runCatching {
                player?.apply {
                    if (isPlaying) stop()
                    release()
                }
            }
            abandonTransientFocus(audioManager, focusRequest)
        }
    }

    private fun buildRestAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

    private fun requestTransientDuckFocus(
        audioManager: AudioManager,
        audioAttributes: AudioAttributes
    ): Pair<AudioFocusRequest?, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(audioAttributes)
                .setAcceptsDelayedFocusGain(false)
                .build()
            req to audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            val res = audioManager.requestAudioFocus(
                null,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
            null to res
        }
    }

    private fun abandonTransientFocus(
        audioManager: AudioManager?,
        focusRequest: AudioFocusRequest?
    ) {
        if (audioManager == null) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(CHIME_TAG, "abandonAudioFocus failed", e)
        }
    }

    private suspend fun playChimeStatic(
        audioAttributes: AudioAttributes,
        audioFormat: AudioFormat,
        pcm: ShortArray,
        durationMs: Long,
        focusLabel: String
    ): ChimePlayAttempt {
        var audioTrack: AudioTrack? = null
        return try {
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(audioFormat)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            val state = audioTrack.state
            Log.i(CHIME_TAG, "AudioTrack(MODE_STATIC) state=$state (initialized=${AudioTrack.STATE_INITIALIZED})")
            if (state != AudioTrack.STATE_INITIALIZED) {
                return ChimePlayAttempt(false, "state=${trackStateLabel(state)}, focus $focusLabel")
            }

            val written = audioTrack.write(pcm, 0, pcm.size)
            Log.i(CHIME_TAG, "AudioTrack(MODE_STATIC) write=$written/${pcm.size}")
            if (written != pcm.size) {
                return ChimePlayAttempt(false, "write=$written/${pcm.size}, focus $focusLabel")
            }

            audioTrack.play()
            val playStartedAtMs = System.currentTimeMillis()
            val playState = audioTrack.playState
            Log.i(CHIME_TAG, "AudioTrack(MODE_STATIC) playState=$playState (playing=${AudioTrack.PLAYSTATE_PLAYING})")
            if (playState != AudioTrack.PLAYSTATE_PLAYING) {
                return ChimePlayAttempt(false, "playState=${playStateLabel(playState)}, focus $focusLabel")
            }

            waitForPlaybackToFinish(audioTrack, pcm.size, durationMs, playStartedAtMs)
            audioTrack.stop()
            ChimePlayAttempt(
                played = true,
                summary = "played: focus $focusLabel, playState=${playStateLabel(playState)}, $written/${pcm.size} samples"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(CHIME_TAG, "AudioTrack(MODE_STATIC) failed", e)
            ChimePlayAttempt(false, "${e.javaClass.simpleName}: ${e.message ?: "error"}")
        } finally {
            try {
                audioTrack?.release()
            } catch (e: Exception) {
                Log.w(CHIME_TAG, "AudioTrack(MODE_STATIC) release failed", e)
            }
        }
    }

    private suspend fun playChimeStream(
        audioAttributes: AudioAttributes,
        audioFormat: AudioFormat,
        sampleRate: Int,
        pcm: ShortArray,
        durationMs: Long,
        focusLabel: String
    ): ChimePlayAttempt {
        var audioTrack: AudioTrack? = null
        return try {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferBytes = maxOf(if (minBuf > 0) minBuf else 0, 8192)
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(audioFormat)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufferBytes)
                .build()
            val state = audioTrack.state
            Log.i(CHIME_TAG, "AudioTrack(MODE_STREAM) state=$state (initialized=${AudioTrack.STATE_INITIALIZED}) bufferBytes=$bufferBytes")
            if (state != AudioTrack.STATE_INITIALIZED) {
                return ChimePlayAttempt(false, "state=${trackStateLabel(state)}, focus $focusLabel")
            }

            audioTrack.play()
            val playStartedAtMs = System.currentTimeMillis()
            val playState = audioTrack.playState
            Log.i(CHIME_TAG, "AudioTrack(MODE_STREAM) playState=$playState (playing=${AudioTrack.PLAYSTATE_PLAYING})")
            if (playState != AudioTrack.PLAYSTATE_PLAYING) {
                return ChimePlayAttempt(false, "playState=${playStateLabel(playState)}, focus $focusLabel")
            }

            var offset = 0
            while (offset < pcm.size) {
                val res = audioTrack.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                Log.i(CHIME_TAG, "AudioTrack(MODE_STREAM) write=$res (offset=$offset/${pcm.size})")
                if (res <= 0) {
                    return ChimePlayAttempt(false, "write=$res at $offset/${pcm.size}, focus $focusLabel")
                }
                offset += res
            }

            waitForPlaybackToFinish(audioTrack, offset, durationMs, playStartedAtMs)
            audioTrack.stop()
            ChimePlayAttempt(
                played = true,
                summary = "played (stream): focus $focusLabel, playState=${playStateLabel(playState)}, $offset/${pcm.size} samples"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(CHIME_TAG, "AudioTrack(MODE_STREAM) failed", e)
            ChimePlayAttempt(false, "${e.javaClass.simpleName}: ${e.message ?: "error"}")
        } finally {
            try {
                audioTrack?.release()
            } catch (e: Exception) {
                Log.w(CHIME_TAG, "AudioTrack(MODE_STREAM) release failed", e)
            }
        }
    }

    private suspend fun waitForPlaybackToFinish(
        audioTrack: AudioTrack,
        totalFrames: Int,
        durationMs: Long,
        playStartedAtMs: Long
    ) {
        val minFinishMs = playStartedAtMs + durationMs + 150L
        val maxFinishMs = playStartedAtMs + durationMs + 600L
        while (true) {
            val now = System.currentTimeMillis()
            val head = try {
                audioTrack.playbackHeadPosition
            } catch (_: Exception) {
                totalFrames
            }
            if ((now >= minFinishMs && head >= totalFrames) || now >= maxFinishMs) {
                break
            }
            delay(30L)
        }
    }
}
