package com.example.domain

import com.example.data.model.ActiveWorkout
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

enum class RestCompletionOutcome {
    INACTIVE,
    STILL_RUNNING,
    COMPLETE_WITH_ALERT,
    COMPLETE_SILENT_STALE
}

data class NextSetHint(
    val setNumber: Int,
    val exerciseName: String
)

data class AdjustedRestTimer(
    val endTimeMs: Long?,
    val totalDurationSec: Int,
    val completed: Boolean
)

object RestTimerRules {

    const val STALE_ALERT_GRACE_MS = 5_000L
    const val SERVICE_STARTUP_GRACE_MS = 5_000L
    const val WAKE_LOCK_BUFFER_MS = 10_000L
    const val ALERT_WAKE_LOCK_TIMEOUT_MS = 3_000L
    const val COUNTDOWN_PRE_WARM_MS = 250L
    const val MAX_REST_DURATION_SEC = 600
    const val MAX_WAKE_LOCK_TIMEOUT_MS = MAX_REST_DURATION_SEC * 1000L + WAKE_LOCK_BUFFER_MS
    const val CHIME_SAMPLE_RATE = 48_000

    /**
     * Evaluates the rest timer against [nowMs] using the stored [endTimeMs] as the single
     * source of truth. If the timer ended more than [STALE_ALERT_GRACE_MS] (5 s) ago,
     * returns [RestCompletionOutcome.COMPLETE_SILENT_STALE] so UI shows "Done" without
     * playing a late chime or vibration.
     */
    fun evaluateRestTimer(
        endTimeMs: Long?,
        completed: Boolean,
        nowMs: Long
    ): RestCompletionOutcome {
        if (completed) return RestCompletionOutcome.COMPLETE_SILENT_STALE
        if (endTimeMs == null || endTimeMs <= 0L) return RestCompletionOutcome.INACTIVE
        val remainingMs = endTimeMs - nowMs
        if (remainingMs > 0L) return RestCompletionOutcome.STILL_RUNNING
        val overdueMs = -remainingMs
        return if (overdueMs <= STALE_ALERT_GRACE_MS) {
            RestCompletionOutcome.COMPLETE_WITH_ALERT
        } else {
            RestCompletionOutcome.COMPLETE_SILENT_STALE
        }
    }

    /**
     * Returns the partial wake lock timeout in milliseconds for an active countdown:
     * remaining time + 10 s, capped at 10:00 + 10 s. Returns null when no countdown is active.
     */
    fun computeWakeLockTimeoutMs(
        endTimeMs: Long?,
        completed: Boolean,
        nowMs: Long
    ): Long? {
        if (completed || endTimeMs == null || endTimeMs <= nowMs) return null
        val remainingMs = endTimeMs - nowMs
        return (remainingMs + WAKE_LOCK_BUFFER_MS).coerceAtMost(MAX_WAKE_LOCK_TIMEOUT_MS)
    }

    /**
     * Computes the updated rest end timestamp when adjusting by [deltaSeconds] (e.g. +30s, -15s).
     */
    fun adjustRestEndTime(
        currentEndTimeMs: Long?,
        currentTotalDurationSec: Int,
        completed: Boolean,
        deltaSeconds: Int,
        nowMs: Long
    ): AdjustedRestTimer {
        if (completed || currentEndTimeMs == null || currentEndTimeMs <= 0L) {
            if (deltaSeconds > 0) {
                val sec = deltaSeconds.coerceIn(5, MAX_REST_DURATION_SEC)
                return AdjustedRestTimer(
                    endTimeMs = nowMs + sec * 1000L,
                    totalDurationSec = sec,
                    completed = false
                )
            }
            return AdjustedRestTimer(
                endTimeMs = null,
                totalDurationSec = currentTotalDurationSec.coerceAtLeast(1),
                completed = false
            )
        }
        val maxEndMs = nowMs + MAX_REST_DURATION_SEC * 1000L
        val newEndMs = (currentEndTimeMs + deltaSeconds * 1000L).coerceAtMost(maxEndMs)
        if (newEndMs <= nowMs) {
            return AdjustedRestTimer(
                endTimeMs = null,
                totalDurationSec = currentTotalDurationSec.coerceAtLeast(1),
                completed = false
            )
        }
        val newRem = RepDayRules.remainingRestSeconds(newEndMs, nowMs)
        val newTotal = maxOf(currentTotalDurationSec.coerceAtLeast(1), newRem)
        return AdjustedRestTimer(
            endTimeMs = newEndMs,
            totalDurationSec = newTotal,
            completed = false
        )
    }

    /**
     * Finds the next incomplete set in [workout], prioritizing [preferredExerciseName] first,
     * then scanning forward and wrapping from the top.
     */
    fun findNextIncompleteSet(
        workout: ActiveWorkout?,
        preferredExerciseName: String? = null
    ): NextSetHint? {
        if (workout == null || workout.exercises.isEmpty()) return null
        val prefKey = preferredExerciseName?.let { RepDayRules.exerciseKey(it) }.orEmpty()
        val prefIndex = if (prefKey.isNotEmpty()) {
            workout.exercises.indexOfFirst { RepDayRules.exerciseKey(it.name) == prefKey }
        } else {
            -1
        }

        if (prefIndex >= 0) {
            val ex = workout.exercises[prefIndex]
            val nextSetIdx = ex.sets.indexOfFirst { !it.completed }
            if (nextSetIdx >= 0) {
                return NextSetHint(setNumber = nextSetIdx + 1, exerciseName = ex.name)
            }
            // Exercise finished: scan forward, then wrap from top
            for (i in (prefIndex + 1) until workout.exercises.size) {
                val candidate = workout.exercises[i]
                val idx = candidate.sets.indexOfFirst { !it.completed }
                if (idx >= 0) return NextSetHint(setNumber = idx + 1, exerciseName = candidate.name)
            }
            for (i in 0 until prefIndex) {
                val candidate = workout.exercises[i]
                val idx = candidate.sets.indexOfFirst { !it.completed }
                if (idx >= 0) return NextSetHint(setNumber = idx + 1, exerciseName = candidate.name)
            }
            return null
        }

        for (ex in workout.exercises) {
            val idx = ex.sets.indexOfFirst { !it.completed }
            if (idx >= 0) return NextSetHint(setNumber = idx + 1, exerciseName = ex.name)
        }
        return null
    }

    /**
     * Formats the heads-up notification text when rest ends:
     * "Rest done · next: Set N, Exercise"
     */
    fun formatRestDoneNotificationText(
        nextSet: NextSetHint?,
        fallbackExerciseName: String = ""
    ): String {
        return when {
            nextSet != null -> "Rest done · next: Set ${nextSet.setNumber}, ${nextSet.exerciseName}"
            fallbackExerciseName.isNotBlank() -> "Rest done · $fallbackExerciseName"
            else -> "Rest done · Ready for next set"
        }
    }

    /**
     * Pure lifecycle decision for [com.example.service.WorkoutForegroundService].
     *
     * - While an active workout is present, never stop.
     * - Once a non-null workout has been observed, stop immediately when it clears to null.
     * - Before any workout has been observed (e.g. cold startup while DataStore is still
     *   committing), allow a grace window of [startupGraceMs] before stopping.
     */
    fun shouldStopWorkoutService(
        sawNonNullWorkout: Boolean,
        hasActiveWorkout: Boolean,
        elapsedSinceStartMs: Long,
        startupGraceMs: Long = SERVICE_STARTUP_GRACE_MS
    ): Boolean {
        if (hasActiveWorkout) return false
        if (sawNonNullWorkout) return true
        return elapsedSinceStartMs >= startupGraceMs
    }

    /**
     * Timestamp passed to `NotificationCompat.Builder.setWhen(...)` (or converted to an
     * elapsedRealtime base via [restChronometerBaseElapsedMs]) for a countdown chronometer.
     *
     * The app's [RepDayRules.remainingRestSeconds] rounds up (`ceil`) so 0:00 appears exactly at
     * [endTimeMs], whereas Android's countdown chronometer rounds down (`floor((when - now) / 1000)`).
     * Adding 999 ms makes Android's floored display match the app's ceiled display across the
     * entire countdown while actual rest completion (chime, vibration, heads-up) still triggers
     * strictly at [endTimeMs].
     */
    fun notificationCountdownWhenMs(endTimeMs: Long): Long = endTimeMs + 999L

    /**
     * Computes the `SystemClock.elapsedRealtime()` base for a countdown `Chronometer` in a
     * `RemoteViews` notification so its floored countdown matches [RepDayRules.remainingRestSeconds].
     */
    fun restChronometerBaseElapsedMs(
        endTimeMs: Long,
        nowWallMs: Long,
        nowElapsedMs: Long
    ): Long = nowElapsedMs + (notificationCountdownWhenMs(endTimeMs) - nowWallMs)

    /**
     * Computes the `SystemClock.elapsedRealtime()` base for a count-up session `Chronometer` in a
     * `RemoteViews` notification so its floored elapsed seconds match the in-app session clock
     * (`((nowWallMs - startedAtMs) / 1000L).coerceAtLeast(0L)`).
     */
    fun sessionChronometerBaseElapsedMs(
        startedAtMs: Long,
        nowWallMs: Long,
        nowElapsedMs: Long
    ): Long {
        val elapsedMs = (nowWallMs - startedAtMs).coerceAtLeast(0L)
        return nowElapsedMs - elapsedMs
    }

    /**
     * Delay before the next in-app clock tick. While a rest countdown is actively running,
     * aligns to the exact moment the displayed ceil second changes and ticks at least every
     * 100 ms so the UI never visibly lags the notification chronometer.
     */
    fun nextClockTickDelayMs(
        restEndTimeMs: Long?,
        restCompleted: Boolean,
        nowMs: Long
    ): Long {
        if (!restCompleted && restEndTimeMs != null && restEndTimeMs > nowMs) {
            val remainingMs = restEndTimeMs - nowMs
            val msToNextSecond = ((remainingMs - 1L) % 1000L) + 1L
            return msToNextSecond.coerceIn(10L, 100L)
        }
        return 250L
    }

    /**
     * Synthesizes a ~1.05 s, 48 kHz mono 16-bit PCM three-tone rising chime (A5 -> C#6 -> E6)
     * with a crisp second harmonic, slower exponential decay, smooth end fade-out, and peak
     * normalized to ~0.8 of full scale so it cuts cleanly through gym noise.
     */
    fun synthesizeRestChimePcm(sampleRate: Int = CHIME_SAMPLE_RATE): ShortArray {
        val totalDurationSec = 1.05
        val numSamples = (sampleRate * totalDurationSec).roundToInt()
        val mix = DoubleArray(numSamples)

        // Three rising tones (A5, C#6, E6) staggered at 0 ms, 220 ms, 440 ms
        val startsSec = doubleArrayOf(0.0, 0.22, 0.44)
        val freqsHz = doubleArrayOf(880.0, 1108.73, 1318.51)
        val decayTauSec = doubleArrayOf(0.20, 0.22, 0.28)
        val gains = doubleArrayOf(0.85, 0.92, 1.0)
        val attackSec = 0.008
        val endFadeSec = 0.025

        var peakAbs = 0.0
        for (i in 0 until numSamples) {
            val t = i.toDouble() / sampleRate
            var sample = 0.0
            for (n in startsSec.indices) {
                val dt = t - startsSec[n]
                if (dt >= 0.0) {
                    val attack = if (dt < attackSec) dt / attackSec else 1.0
                    val decay = exp(-dt / decayTauSec[n])
                    val f = freqsHz[n]
                    val tone = sin(2.0 * PI * f * dt) + 0.18 * sin(2.0 * PI * (2.0 * f) * dt)
                    sample += gains[n] * attack * decay * tone
                }
            }
            val remainingSec = totalDurationSec - t
            if (remainingSec < endFadeSec) {
                sample *= (remainingSec / endFadeSec).coerceIn(0.0, 1.0)
            }
            mix[i] = sample
            val a = abs(sample)
            if (a > peakAbs) peakAbs = a
        }

        val targetPeak = 0.80 * Short.MAX_VALUE
        val scale = if (peakAbs > 0.0) targetPeak / peakAbs else 0.0
        return ShortArray(numSamples) { idx ->
            (mix[idx] * scale).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
    }

    /**
     * Returns the wall-clock timestamps (ms) for the 3-2-1 countdown beeps before [endTimeMs].
     *
     * - A rest shorter than 3 seconds ([totalDurationSec] < 3) plays only the final 0:00 tone.
     * - Normal rests schedule beeps at `endTimeMs - 3000`, `endTimeMs - 2000`, `endTimeMs - 1000`.
     * - Any beep timestamp already in the past (`<= nowMs`) is skipped.
     */
    fun countdownBeepTimes(
        endTimeMs: Long,
        nowMs: Long,
        totalDurationSec: Int = Int.MAX_VALUE
    ): List<Long> {
        if (totalDurationSec < 3 || endTimeMs <= nowMs) return emptyList()
        return listOf(
            endTimeMs - 3_000L,
            endTimeMs - 2_000L,
            endTimeMs - 1_000L
        ).filter { it > nowMs }
    }

    /**
     * Timestamp at which to wake up and pre-warm the AudioTrack (allocate, write PCM, request
     * audio focus) so that `audioTrack.play()` fires right at [firstBeepAtMs] without cold-start
     * audio pipeline jitter.
     */
    fun countdownPreWarmTimeMs(firstBeepAtMs: Long, nowMs: Long): Long =
        (firstBeepAtMs - COUNTDOWN_PRE_WARM_MS).coerceAtLeast(nowMs)

    /**
     * Synthesizes a crisp ~120 ms countdown beep (A5, 880 Hz + light 2nd harmonic) normalized to
     * 0.80 of full scale — the same loudness as [synthesizeRestChimePcm].
     */
    fun synthesizeCountdownBeepPcm(sampleRate: Int = CHIME_SAMPLE_RATE): ShortArray {
        val durationSec = 0.12
        val numSamples = (sampleRate * durationSec).roundToInt()
        val mix = DoubleArray(numSamples)
        val freqHz = 880.0
        val attackSec = 0.005
        val endFadeSec = 0.020

        var peakAbs = 0.0
        for (i in 0 until numSamples) {
            val t = i.toDouble() / sampleRate
            val attack = if (t < attackSec) t / attackSec else 1.0
            val remaining = durationSec - t
            val release = if (remaining < endFadeSec) (remaining / endFadeSec).coerceIn(0.0, 1.0) else 1.0
            val tone = sin(2.0 * PI * freqHz * t) + 0.15 * sin(2.0 * PI * (2.0 * freqHz) * t)
            val sample = attack * release * tone
            mix[i] = sample
            val a = abs(sample)
            if (a > peakAbs) peakAbs = a
        }

        val targetPeak = 0.80 * Short.MAX_VALUE
        val scale = if (peakAbs > 0.0) targetPeak / peakAbs else 0.0
        return ShortArray(numSamples) { idx ->
            (mix[idx] * scale).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
    }

    /**
     * Synthesizes a ~500 ms higher final countdown tone (E6, 1318.51 Hz + light 2nd harmonic)
     * normalized to 0.80 of full scale — the same loudness as [synthesizeRestChimePcm].
     */
    fun synthesizeCountdownFinalTonePcm(sampleRate: Int = CHIME_SAMPLE_RATE): ShortArray {
        val durationSec = 0.50
        val numSamples = (sampleRate * durationSec).roundToInt()
        val mix = DoubleArray(numSamples)
        val freqHz = 1318.51
        val attackSec = 0.006
        val decayTauSec = 0.35
        val endFadeSec = 0.025

        var peakAbs = 0.0
        for (i in 0 until numSamples) {
            val t = i.toDouble() / sampleRate
            val attack = if (t < attackSec) t / attackSec else 1.0
            val decay = exp(-t / decayTauSec)
            val remaining = durationSec - t
            val release = if (remaining < endFadeSec) (remaining / endFadeSec).coerceIn(0.0, 1.0) else 1.0
            val tone = sin(2.0 * PI * freqHz * t) + 0.15 * sin(2.0 * PI * (2.0 * freqHz) * t)
            val sample = attack * decay * release * tone
            mix[i] = sample
            val a = abs(sample)
            if (a > peakAbs) peakAbs = a
        }

        val targetPeak = 0.80 * Short.MAX_VALUE
        val scale = if (peakAbs > 0.0) targetPeak / peakAbs else 0.0
        return ShortArray(numSamples) { idx ->
            (mix[idx] * scale).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
    }

    /**
     * Composes [beepCount] countdown beeps (1..3) spaced at exact 1.000 s sample intervals into a
     * single PCM buffer so the 3-2-1 rhythm is sample-accurate with no per-beep AudioTrack or
     * audio-focus startup jitter.
     */
    fun synthesizeCountdownBeepsPcm(
        beepCount: Int,
        sampleRate: Int = CHIME_SAMPLE_RATE
    ): ShortArray {
        val count = beepCount.coerceIn(0, 3)
        if (count == 0) return ShortArray(0)
        val beep = synthesizeCountdownBeepPcm(sampleRate)
        val totalSamples = (count - 1) * sampleRate + beep.size
        val out = ShortArray(totalSamples)
        for (step in 0 until count) {
            beep.copyInto(out, destinationOffset = step * sampleRate)
        }
        return out
    }

    /**
     * Composes the full 3-2-1-GO countdown preview (three 120 ms beeps at 0 s, 1 s, 2 s followed
     * by the 500 ms final tone at 3 s) for the Settings "Play test sound" button.
     */
    fun synthesizeCountdownPreviewPcm(sampleRate: Int = CHIME_SAMPLE_RATE): ShortArray {
        val beep = synthesizeCountdownBeepPcm(sampleRate)
        val finalTone = synthesizeCountdownFinalTonePcm(sampleRate)
        val totalSamples = 3 * sampleRate + finalTone.size
        val out = ShortArray(totalSamples)
        for (step in 0 until 3) {
            val offset = step * sampleRate
            beep.copyInto(out, destinationOffset = offset)
        }
        finalTone.copyInto(out, destinationOffset = 3 * sampleRate)
        return out
    }
}
