package com.example.ui.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import com.example.data.model.RestSound
import com.example.domain.RestTimerRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

object FeedbackUtils {

    private const val CHIME_TAG = "RepDayChime"
    private val LEGACY_CUSTOM_SOUND_PATHS = listOf(
        "rest_sound",
        "custom_rest_sound.audio",
        "custom_rest_sound.audio.tmp"
    )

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

    /**
     * Removes any leftover custom rest-sound files from earlier builds in app-private storage.
     */
    fun deleteLegacyCustomRestSound(context: Context) {
        for (name in LEGACY_CUSTOM_SOUND_PATHS) {
            runCatching {
                val target = File(context.filesDir, name)
                if (target.exists()) {
                    if (target.isDirectory) target.deleteRecursively() else target.delete()
                }
            }
        }
    }

    /**
     * Plays the configured rest-complete sound (chime or countdown final/preview).
     * When [isTestPreview] is true and [RestSound.COUNTDOWN] is selected, plays the full 3-2-1-GO
     * sequence; during an actual rest-end alert, plays only the 0:00 final tone (the 3-2-1 beeps
     * were scheduled ahead of time by the foreground service).
     * Returns true if playback succeeded.
     */
    suspend fun playRestCompleteSound(
        context: Context,
        restSound: RestSound,
        isTestPreview: Boolean = false
    ): Boolean {
        return when (restSound.normalized()) {
            RestSound.COUNTDOWN -> if (isTestPreview) {
                playCountdownPreview(context)
            } else {
                playCountdownFinalTone(context)
            }
            RestSound.CHIME,
            RestSound.CUSTOM -> playRestCompleteChime(context)
        }
    }

    private val chimePcm: ShortArray by lazy {
        RestTimerRules.synthesizeRestChimePcm(RestTimerRules.CHIME_SAMPLE_RATE)
    }
    private val countdownFinalTonePcm: ShortArray by lazy {
        RestTimerRules.synthesizeCountdownFinalTonePcm(RestTimerRules.CHIME_SAMPLE_RATE)
    }
    private val countdownPreviewPcm: ShortArray by lazy {
        RestTimerRules.synthesizeCountdownPreviewPcm(RestTimerRules.CHIME_SAMPLE_RATE)
    }
    private val countdownBeepsPcmByCount: Map<Int, ShortArray> by lazy {
        (1..3).associateWith { count ->
            RestTimerRules.synthesizeCountdownBeepsPcm(count, RestTimerRules.CHIME_SAMPLE_RATE)
        }
    }

    /**
     * Plays a ~1.05 s three-tone rising chime (48 kHz, peak ~0.8 full scale).
     */
    suspend fun playRestCompleteChime(context: Context): Boolean =
        playPcmWithFocus(
            context = context,
            pcm = chimePcm,
            sampleRate = RestTimerRules.CHIME_SAMPLE_RATE,
            label = "chime"
        )

    /**
     * Plays [beepCount] (1..3) countdown beeps spaced at exact 1.000 s sample intervals on a
     * single pre-warmed AudioTrack so the 3-2-1 rhythm is exact and audio focus stays steady.
     * Pre-builds and writes the track before [startAtMs], then calls `play()` right at [startAtMs].
     */
    suspend fun playCountdownBeeps(
        context: Context,
        beepCount: Int,
        startAtMs: Long
    ): Boolean {
        val pcm = countdownBeepsPcmByCount[beepCount.coerceIn(1, 3)] ?: return false
        return playPcmWithFocus(
            context = context,
            pcm = pcm,
            sampleRate = RestTimerRules.CHIME_SAMPLE_RATE,
            label = "countdown_beeps_$beepCount",
            startAtMs = startAtMs,
            maxTailWaitMs = 300L
        )
    }

    /**
     * Plays the ~500 ms higher final countdown tone at 0:00.
     */
    suspend fun playCountdownFinalTone(context: Context): Boolean =
        playPcmWithFocus(
            context = context,
            pcm = countdownFinalTonePcm,
            sampleRate = RestTimerRules.CHIME_SAMPLE_RATE,
            label = "countdown_final"
        )

    /**
     * Plays the full 3-2-1-GO countdown preview for Settings "Play test sound".
     */
    suspend fun playCountdownPreview(context: Context): Boolean =
        playPcmWithFocus(
            context = context,
            pcm = countdownPreviewPcm,
            sampleRate = RestTimerRules.CHIME_SAMPLE_RATE,
            label = "countdown_preview"
        )

    private suspend fun playPcmWithFocus(
        context: Context,
        pcm: ShortArray,
        sampleRate: Int,
        label: String,
        startAtMs: Long? = null,
        maxTailWaitMs: Long = 600L
    ): Boolean = withContext(Dispatchers.IO) {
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
        try {
            if (audioManager != null) {
                try {
                    val (req, res) = requestTransientDuckFocus(audioManager, audioAttributes)
                    focusRequest = req
                    Log.i(CHIME_TAG, "requestAudioFocus result=$res (granted=${AudioManager.AUDIOFOCUS_REQUEST_GRANTED})")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(CHIME_TAG, "requestAudioFocus failed", e)
                }
            } else {
                Log.w(CHIME_TAG, "AudioManager unavailable")
            }

            if (playChimeStatic(audioAttributes, audioFormat, pcm, durationMs, startAtMs, maxTailWaitMs)) {
                true
            } else {
                Log.w(CHIME_TAG, "MODE_STATIC unsuccessful; retrying with MODE_STREAM")
                playChimeStream(audioAttributes, audioFormat, sampleRate, pcm, durationMs, startAtMs, maxTailWaitMs)
            }
        } catch (e: CancellationException) {
            Log.w(CHIME_TAG, "RepDayChime: chime cancelled")
            throw e
        } catch (e: Exception) {
            Log.w(CHIME_TAG, "playRestCompleteChime($label) failed", e)
            false
        } finally {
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

    private suspend fun waitUntilStartAtMs(startAtMs: Long?) {
        if (startAtMs == null) return
        while (true) {
            val remaining = startAtMs - System.currentTimeMillis()
            if (remaining <= 0L) break
            delay(remaining)
        }
    }

    private suspend fun playChimeStatic(
        audioAttributes: AudioAttributes,
        audioFormat: AudioFormat,
        pcm: ShortArray,
        durationMs: Long,
        startAtMs: Long? = null,
        maxTailWaitMs: Long = 600L
    ): Boolean {
        var audioTrack: AudioTrack? = null
        return try {
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(audioFormat)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            val state = audioTrack.state
            Log.i(
                CHIME_TAG,
                "AudioTrack(MODE_STATIC) state=$state (initialized=${AudioTrack.STATE_INITIALIZED}, noStaticData=${AudioTrack.STATE_NO_STATIC_DATA})"
            )
            if (state != AudioTrack.STATE_NO_STATIC_DATA && state != AudioTrack.STATE_INITIALIZED) {
                return false
            }

            val written = audioTrack.write(pcm, 0, pcm.size)
            Log.i(CHIME_TAG, "AudioTrack(MODE_STATIC) write=$written/${pcm.size}")
            if (written != pcm.size) {
                return false
            }

            val stateAfterWrite = audioTrack.state
            Log.i(
                CHIME_TAG,
                "AudioTrack(MODE_STATIC) stateAfterWrite=$stateAfterWrite (initialized=${AudioTrack.STATE_INITIALIZED})"
            )
            if (stateAfterWrite != AudioTrack.STATE_INITIALIZED) {
                return false
            }

            waitUntilStartAtMs(startAtMs)
            audioTrack.play()
            val playStartedAtMs = System.currentTimeMillis()
            val playState = audioTrack.playState
            Log.i(CHIME_TAG, "AudioTrack(MODE_STATIC) playState=$playState (playing=${AudioTrack.PLAYSTATE_PLAYING})")
            if (playState != AudioTrack.PLAYSTATE_PLAYING) {
                return false
            }

            waitForPlaybackToFinish(audioTrack, pcm.size, durationMs, playStartedAtMs, maxTailWaitMs)
            audioTrack.stop()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(CHIME_TAG, "AudioTrack(MODE_STATIC) failed", e)
            false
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
        startAtMs: Long? = null,
        maxTailWaitMs: Long = 600L
    ): Boolean {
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
                return false
            }

            waitUntilStartAtMs(startAtMs)
            audioTrack.play()
            val playStartedAtMs = System.currentTimeMillis()
            val playState = audioTrack.playState
            Log.i(CHIME_TAG, "AudioTrack(MODE_STREAM) playState=$playState (playing=${AudioTrack.PLAYSTATE_PLAYING})")
            if (playState != AudioTrack.PLAYSTATE_PLAYING) {
                return false
            }

            var offset = 0
            while (offset < pcm.size) {
                val res = audioTrack.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                Log.i(CHIME_TAG, "AudioTrack(MODE_STREAM) write=$res (offset=$offset/${pcm.size})")
                if (res <= 0) {
                    return false
                }
                offset += res
            }

            waitForPlaybackToFinish(audioTrack, offset, durationMs, playStartedAtMs, maxTailWaitMs)
            audioTrack.stop()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(CHIME_TAG, "AudioTrack(MODE_STREAM) failed", e)
            false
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
        playStartedAtMs: Long,
        maxTailWaitMs: Long = 600L
    ) {
        val minFinishMs = playStartedAtMs + durationMs + 150L
        val maxFinishMs = playStartedAtMs + durationMs + maxTailWaitMs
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
