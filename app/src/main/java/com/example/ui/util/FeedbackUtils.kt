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
import com.example.domain.RestTimerRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

object FeedbackUtils {

    private const val CHIME_TAG = "RepDayChime"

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
     * Plays a ~1.05 s three-tone rising chime (48 kHz, peak ~0.8 full scale) using
     * USAGE_ASSISTANCE_NAVIGATION_GUIDANCE + CONTENT_TYPE_SONIFICATION so it follows media volume,
     * routes through Bluetooth/wired headphones, ducks music via AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
     * and stays audible when the ringer is on vibrate or silent. Falls back to MODE_STREAM if
     * MODE_STATIC reports an error.
     *
     * Returns a short status string (e.g. "played: focus granted, playState=PLAYING, 50400/50400 samples"
     * or "failed: <reason>") so the Settings test button can surface what happened on screen.
     */
    suspend fun playRestCompleteChime(context: Context): String = withContext(Dispatchers.IO) {
        val sampleRate = RestTimerRules.CHIME_SAMPLE_RATE
        val pcm = RestTimerRules.synthesizeRestChimePcm(sampleRate)
        val durationMs = (pcm.size * 1000L) / sampleRate
        Log.i(CHIME_TAG, "playRestCompleteChime enter: sampleRate=$sampleRate samples=${pcm.size} durationMs=$durationMs")

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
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
                    val focusResult = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(audioAttributes)
                            .setAcceptsDelayedFocusGain(false)
                            .build()
                        focusRequest = req
                        audioManager.requestAudioFocus(req)
                    } else {
                        @Suppress("DEPRECATION")
                        audioManager.requestAudioFocus(
                            null,
                            AudioManager.STREAM_MUSIC,
                            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                        )
                    }
                    focusLabel = focusResultLabel(focusResult)
                    Log.i(CHIME_TAG, "requestAudioFocus result=$focusResult (granted=${AudioManager.AUDIOFOCUS_REQUEST_GRANTED})")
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
            Log.w(CHIME_TAG, "playRestCompleteChime failed", e)
            "failed: ${e.javaClass.simpleName}: ${e.message ?: "unknown"} (focus $focusLabel)"
        } finally {
            if (audioManager != null) {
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
