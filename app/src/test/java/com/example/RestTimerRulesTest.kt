package com.example

import com.example.data.model.ActiveExercise
import com.example.data.model.ActiveWorkout
import com.example.data.model.AppSettings
import com.example.data.model.LoadType
import com.example.data.model.RestSound
import com.example.data.model.WorkoutSet
import com.example.domain.BackupValidationResult
import com.example.domain.NextSetHint
import com.example.domain.RepDayBackupRules
import com.example.domain.RepDayRules
import com.example.domain.RestCompletionOutcome
import com.example.domain.RestTimerRules
import com.squareup.moshi.Moshi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class RestTimerRulesTest {

    @Test
    fun evaluateRestTimer_handlesInactiveRunningOnTimeAndStaleThreshold() {
        val now = 1_000_000L

        assertEquals(
            RestCompletionOutcome.INACTIVE,
            RestTimerRules.evaluateRestTimer(endTimeMs = null, completed = false, nowMs = now)
        )
        assertEquals(
            RestCompletionOutcome.INACTIVE,
            RestTimerRules.evaluateRestTimer(endTimeMs = 0L, completed = false, nowMs = now)
        )
        assertEquals(
            RestCompletionOutcome.STILL_RUNNING,
            RestTimerRules.evaluateRestTimer(endTimeMs = now + 15_000L, completed = false, nowMs = now)
        )
        // Exact 0:00 and within 5s grace window trigger alert
        assertEquals(
            RestCompletionOutcome.COMPLETE_WITH_ALERT,
            RestTimerRules.evaluateRestTimer(endTimeMs = now, completed = false, nowMs = now)
        )
        assertEquals(
            RestCompletionOutcome.COMPLETE_WITH_ALERT,
            RestTimerRules.evaluateRestTimer(endTimeMs = now - 5_000L, completed = false, nowMs = now)
        )
        // More than 5s overdue (e.g. process was killed) completes silently without chime
        assertEquals(
            RestCompletionOutcome.COMPLETE_SILENT_STALE,
            RestTimerRules.evaluateRestTimer(endTimeMs = now - 5_001L, completed = false, nowMs = now)
        )
        // Already completed never re-alerts
        assertEquals(
            RestCompletionOutcome.COMPLETE_SILENT_STALE,
            RestTimerRules.evaluateRestTimer(endTimeMs = null, completed = true, nowMs = now)
        )
    }

    @Test
    fun computeWakeLockTimeoutMs_addsTenSecondsAndCapsAtTenMinutesPlusBuffer() {
        val now = 2_000_000L

        assertEquals(
            100_000L,
            RestTimerRules.computeWakeLockTimeoutMs(endTimeMs = now + 90_000L, completed = false, nowMs = now)
        )
        // 10:00 rest -> 600s + 10s = 610s
        assertEquals(
            610_000L,
            RestTimerRules.computeWakeLockTimeoutMs(endTimeMs = now + 600_000L, completed = false, nowMs = now)
        )
        // Over 10:00 still capped at 610s
        assertEquals(
            610_000L,
            RestTimerRules.computeWakeLockTimeoutMs(endTimeMs = now + 900_000L, completed = false, nowMs = now)
        )
        // Inactive, expired, or already completed -> no wake lock held
        assertNull(RestTimerRules.computeWakeLockTimeoutMs(endTimeMs = null, completed = false, nowMs = now))
        assertNull(RestTimerRules.computeWakeLockTimeoutMs(endTimeMs = now, completed = false, nowMs = now))
        assertNull(RestTimerRules.computeWakeLockTimeoutMs(endTimeMs = now + 30_000L, completed = true, nowMs = now))
    }

    @Test
    fun adjustRestEndTime_extendsTrimsCapsAndStartsFromCompletedState() {
        val now = 5_000_000L

        // +30s while running extends end timestamp and total duration
        val extended = RestTimerRules.adjustRestEndTime(
            currentEndTimeMs = now + 45_000L,
            currentTotalDurationSec = 60,
            completed = false,
            deltaSeconds = 30,
            nowMs = now
        )
        assertEquals(now + 75_000L, extended.endTimeMs)
        assertEquals(75, extended.totalDurationSec)
        assertFalse(extended.completed)

        // +30s caps at 10:00 (600s) from now
        val capped = RestTimerRules.adjustRestEndTime(
            currentEndTimeMs = now + 590_000L,
            currentTotalDurationSec = 590,
            completed = false,
            deltaSeconds = 30,
            nowMs = now
        )
        assertEquals(now + 600_000L, capped.endTimeMs)
        assertEquals(600, capped.totalDurationSec)

        // -30s past zero clears timer
        val dismissed = RestTimerRules.adjustRestEndTime(
            currentEndTimeMs = now + 10_000L,
            currentTotalDurationSec = 60,
            completed = false,
            deltaSeconds = -30,
            nowMs = now
        )
        assertNull(dismissed.endTimeMs)
        assertFalse(dismissed.completed)

        // +30s when completed starts a fresh 30s countdown
        val restarted = RestTimerRules.adjustRestEndTime(
            currentEndTimeMs = null,
            currentTotalDurationSec = 90,
            completed = true,
            deltaSeconds = 30,
            nowMs = now
        )
        assertEquals(now + 30_000L, restarted.endTimeMs)
        assertEquals(30, restarted.totalDurationSec)
        assertFalse(restarted.completed)
    }

    @Test
    fun findNextIncompleteSetAndNotificationText_prioritizesCurrentExerciseThenAdvances() {
        val workout = ActiveWorkout(
            id = "aw_1",
            routineId = "rt_1",
            routineName = "Push Day",
            startedAt = 1_000L,
            exercises = listOf(
                ActiveExercise(
                    id = "ae_1",
                    name = "Bench Press",
                    targetSets = 3,
                    repRange = "6-8",
                    sets = listOf(
                        WorkoutSet("s1", "185", "8", completed = true),
                        WorkoutSet("s2", "185", "8", completed = false),
                        WorkoutSet("s3", "185", "8", completed = false)
                    )
                ),
                ActiveExercise(
                    id = "ae_2",
                    name = "Incline Dumbbell Press",
                    targetSets = 2,
                    repRange = "8-10",
                    sets = listOf(
                        WorkoutSet("s4", "65", "10", completed = false),
                        WorkoutSet("s5", "65", "10", completed = false)
                    )
                )
            )
        )

        val nextInBench = RestTimerRules.findNextIncompleteSet(workout, preferredExerciseName = "Bench Press")
        assertEquals(NextSetHint(setNumber = 2, exerciseName = "Bench Press"), nextInBench)
        assertEquals(
            "Rest done · next: Set 2, Bench Press",
            RestTimerRules.formatRestDoneNotificationText(nextInBench, "Bench Press")
        )

        // When Bench Press finishes all sets, advances to Set 1 of next exercise
        val benchDoneWorkout = workout.copy(
            exercises = workout.exercises.mapIndexed { idx, ex ->
                if (idx == 0) ex.copy(sets = ex.sets.map { it.copy(completed = true) }) else ex
            }
        )
        val nextExercise = RestTimerRules.findNextIncompleteSet(benchDoneWorkout, preferredExerciseName = "Bench Press")
        assertEquals(NextSetHint(setNumber = 1, exerciseName = "Incline Dumbbell Press"), nextExercise)
        assertEquals(
            "Rest done · next: Set 1, Incline Dumbbell Press",
            RestTimerRules.formatRestDoneNotificationText(nextExercise, "Bench Press")
        )

        // When all sets are complete, formats clean fallback
        val allDoneWorkout = benchDoneWorkout.copy(
            exercises = benchDoneWorkout.exercises.map { ex ->
                ex.copy(sets = ex.sets.map { it.copy(completed = true) })
            }
        )
        assertNull(RestTimerRules.findNextIncompleteSet(allDoneWorkout, preferredExerciseName = "Bench Press"))
        assertEquals(
            "Rest done · Bench Press",
            RestTimerRules.formatRestDoneNotificationText(null, "Bench Press")
        )
    }

    @Test
    fun appSettingsLegacyJson_deserializesWithNewPreferenceDefaults() {
        val moshi = Moshi.Builder().build()
        val adapter = moshi.adapter(AppSettings::class.java)
        val legacyJson = """{"unit":"KG","defaultRestSeconds":120,"soundEnabled":false}"""

        val parsed = adapter.fromJson(legacyJson)
        assertNotNull(parsed)
        assertEquals(120, parsed!!.defaultRestSeconds)
        assertFalse(parsed.soundEnabled)
        // New Phase 1 preferences preserve backward-compatible defaults
        assertTrue(parsed.vibrateOnRestEnd)
        // Screen-on during workouts is now on by default when the saved settings don't say otherwise.
        assertTrue(parsed.keepScreenOnDuringWorkout)
        assertFalse(parsed.screenOnPromptShown)
        assertEquals(RestSound.CHIME, parsed.restSound)
    }

    @Test
    fun appSettingsCustomRestSoundJson_convertsToChimeAndPreservesOtherSettings() {
        val moshi = Moshi.Builder().build()
        val adapter = moshi.adapter(AppSettings::class.java)
        val legacyCustomJson = """
            {
                "unit": "KG",
                "defaultRestSeconds": 120,
                "soundEnabled": true,
                "restSound": "CUSTOM",
                "customRestSoundUri": "file:///data/user/0/com.aistudio.repday.k7m4vz/files/rest_sound",
                "customRestSoundName": "gym_bell.mp3",
                "bodyWeightKg": 82.5,
                "exerciseLoadTypes": {
                    "pull up": "BODYWEIGHT",
                    "assisted dip": "ASSISTED"
                },
                "autoBackupEnabled": true,
                "autoBackupFolderUri": "content://com.android.externalstorage.documents/tree/primary%3ARepDayBackups"
            }
        """.trimIndent()

        val decoded = adapter.fromJson(legacyCustomJson)
        assertNotNull(decoded)
        val normalized = decoded!!.normalized()

        assertEquals(RestSound.CHIME, normalized.restSound)
        assertEquals(120, normalized.defaultRestSeconds)
        assertEquals(82.5, normalized.bodyWeightKg!!, 1e-6)
        assertEquals(
            mapOf("pull up" to LoadType.BODYWEIGHT, "assisted dip" to LoadType.ASSISTED),
            normalized.exerciseLoadTypes
        )
        assertEquals(
            "content://com.android.externalstorage.documents/tree/primary%3ARepDayBackups",
            normalized.autoBackupFolderUri
        )
        assertTrue(normalized.autoBackupEnabled)

        val reencoded = adapter.toJson(normalized)
        assertTrue(reencoded.contains("\"restSound\":\"CHIME\""))
        assertFalse(reencoded.contains("CUSTOM"))
        assertFalse(reencoded.contains("customRestSound"))

        // Backups containing "restSound":"CUSTOM" and removed fields also load and normalize to CHIME
        val backupJson = """
            {
                "formatVersion": 1,
                "exportedAt": "2026-01-01T00:00:00Z",
                "app": "RepDay",
                "routines": [],
                "plans": [],
                "history": [],
                "customExercises": [],
                "settings": $legacyCustomJson
            }
        """.trimIndent()
        val validation = RepDayBackupRules.parseAndValidateBackupJson(backupJson)
        assertTrue(validation is BackupValidationResult.Valid)
        val valid = validation as BackupValidationResult.Valid
        assertEquals(RestSound.CHIME, valid.backup.settings.restSound)
        assertEquals(82.5, valid.backup.settings.bodyWeightKg!!, 1e-6)
        assertEquals(
            mapOf("pull up" to LoadType.BODYWEIGHT, "assisted dip" to LoadType.ASSISTED),
            valid.backup.settings.exerciseLoadTypes
        )
        assertEquals(
            "content://com.android.externalstorage.documents/tree/primary%3ARepDayBackups",
            valid.backup.settings.autoBackupFolderUri
        )
    }

    @Test
    fun restChronometerBaseElapsedMs_matchesAppRemainingSecondsAcrossCountdownAndAfterExtend() {
        fun assertRestBaseMatches(endMs: Long, startWallMs: Long, startElapsedMs: Long) {
            val baseElapsed = RestTimerRules.restChronometerBaseElapsedMs(
                endTimeMs = endMs,
                nowWallMs = startWallMs,
                nowElapsedMs = startElapsedMs
            )
            var deltaMs = 0L
            val totalSpanMs = endMs - startWallMs
            while (deltaMs < totalSpanMs) {
                val curWallMs = startWallMs + deltaMs
                val curElapsedMs = startElapsedMs + deltaMs
                val notificationSec = Math.floorDiv(baseElapsed - curElapsedMs, 1000L).toInt()
                val appSec = RepDayRules.remainingRestSeconds(endMs, curWallMs)
                assertEquals("Mismatch at remainingMs=${endMs - curWallMs}", appSec, notificationSec)
                deltaMs += 37L
            }
            // At exact endMs: both notification chronometer and app show 0
            val endElapsedMs = startElapsedMs + totalSpanMs
            assertEquals(0, Math.floorDiv(baseElapsed - endElapsedMs, 1000L).toInt())
            assertEquals(0, RepDayRules.remainingRestSeconds(endMs, endMs))
        }

        val startWallMs = 10_000_000L
        val startElapsedMs = 450_000L
        val initialEndMs = startWallMs + 90_000L
        assertRestBaseMatches(initialEndMs, startWallMs, startElapsedMs)

        // Extend by +30s midway through rest and verify base shifts cleanly and stays aligned
        val extendWallMs = startWallMs + 45_250L
        val extendElapsedMs = startElapsedMs + 45_250L
        val adjusted = RestTimerRules.adjustRestEndTime(
            currentEndTimeMs = initialEndMs,
            currentTotalDurationSec = 90,
            completed = false,
            deltaSeconds = 30,
            nowMs = extendWallMs
        )
        assertEquals(initialEndMs + 30_000L, adjusted.endTimeMs)
        assertRestBaseMatches(adjusted.endTimeMs!!, extendWallMs, extendElapsedMs)
    }

    @Test
    fun sessionChronometerBaseElapsedMs_matchesAppElapsedSecondsAcrossTwoMinutes() {
        val startedAtMs = 10_000_000L
        val postWallMs = startedAtMs + 1_935_420L // 32 min 15.420 s into workout
        val postElapsedMs = 800_000L

        val baseElapsed = RestTimerRules.sessionChronometerBaseElapsedMs(
            startedAtMs = startedAtMs,
            nowWallMs = postWallMs,
            nowElapsedMs = postElapsedMs
        )
        assertEquals(postElapsedMs - 1_935_420L, baseElapsed)

        // Watch two full minutes in 37 ms steps: RemoteViews Chronometer (floor) matches app
        var deltaMs = 0L
        while (deltaMs <= 120_000L) {
            val curWallMs = postWallMs + deltaMs
            val curElapsedMs = postElapsedMs + deltaMs
            val notificationSec = Math.floorDiv(curElapsedMs - baseElapsed, 1000L)
            val appSec = ((curWallMs - startedAtMs) / 1000L).coerceAtLeast(0L)
            assertEquals("Mismatch at deltaMs=$deltaMs", appSec, notificationSec)
            deltaMs += 37L
        }

        // Clock jump before startedAtMs clamps cleanly to 0 elapsed
        assertEquals(
            postElapsedMs,
            RestTimerRules.sessionChronometerBaseElapsedMs(
                startedAtMs = postWallMs + 5_000L,
                nowWallMs = postWallMs,
                nowElapsedMs = postElapsedMs
            )
        )
    }

    @Test
    fun notificationCountdownWhenMs_matchesAppRemainingSecondsAcrossCountdownAndAfterExtend() {
        fun assertCountdownMatches(endMs: Long) {
            val whenMs = RestTimerRules.notificationCountdownWhenMs(endMs)
            var nowMs = endMs - 120_000L
            while (nowMs <= endMs - 1L) {
                val notificationSec = Math.floorDiv(whenMs - nowMs, 1000L).toInt()
                val appSec = RepDayRules.remainingRestSeconds(endMs, nowMs)
                assertEquals("Mismatch at remainingMs=${endMs - nowMs}", appSec, notificationSec)
                nowMs += 37L
            }
            // Boundary check at exact endMs: both show 0
            assertEquals(0, Math.floorDiv(whenMs - endMs, 1000L).toInt())
            assertEquals(0, RepDayRules.remainingRestSeconds(endMs, endMs))
        }

        val initialEndMs = 10_000_000L
        assertCountdownMatches(initialEndMs)

        // Check after +30s extension as well
        val adjusted = RestTimerRules.adjustRestEndTime(
            currentEndTimeMs = initialEndMs,
            currentTotalDurationSec = 90,
            completed = false,
            deltaSeconds = 30,
            nowMs = initialEndMs - 45_000L
        )
        assertEquals(initialEndMs + 30_000L, adjusted.endTimeMs)
        assertCountdownMatches(adjusted.endTimeMs!!)
    }

    @Test
    fun nextClockTickDelayMs_refreshesFastAndBoundaryAlignedDuringActiveRest() {
        val endMs = 5_000_000L
        // 500 ms until next displayed second -> capped at 100 ms
        assertEquals(100L, RestTimerRules.nextClockTickDelayMs(endMs, false, endMs - 1_500L))
        // 42 ms until next displayed second -> lands right on the boundary
        assertEquals(42L, RestTimerRules.nextClockTickDelayMs(endMs, false, endMs - 1_042L))
        // 1 ms until next displayed second -> clamped to 10 ms minimum
        assertEquals(10L, RestTimerRules.nextClockTickDelayMs(endMs, false, endMs - 1_001L))
        // Outside active rest -> normal 250 ms cadence
        assertEquals(250L, RestTimerRules.nextClockTickDelayMs(null, false, endMs))
        assertEquals(250L, RestTimerRules.nextClockTickDelayMs(endMs, true, endMs - 5_000L))
    }

    @Test
    fun synthesizeRestChimePcm_producesAudibleOneSecondThreeToneWaveform() {
        val pcm = RestTimerRules.synthesizeRestChimePcm(RestTimerRules.CHIME_SAMPLE_RATE)
        assertEquals((RestTimerRules.CHIME_SAMPLE_RATE * 1.05).toInt(), pcm.size)
        val peak = pcm.maxOf { abs(it.toInt()) }
        val expectedPeak = (0.80 * Short.MAX_VALUE).toInt()
        assertTrue("Expected peak near $expectedPeak, was $peak", abs(peak - expectedPeak) <= 10)
        // Smooth end fade avoids click on stop
        assertTrue("Expected final sample near zero, was ${pcm.last()}", abs(pcm.last().toInt()) < 50)
    }

    @Test
    fun countdownBeepTimes_schedulesThreeBeepsSkipsPastSkipsShortRestsAndShiftsOnExtend() {
        val now = 1_000_000L
        val normalEnd = now + 90_000L

        // Normal 90 s rest schedules beeps at end-3000, end-2000, end-1000
        assertEquals(
            listOf(normalEnd - 3_000L, normalEnd - 2_000L, normalEnd - 1_000L),
            RestTimerRules.countdownBeepTimes(endTimeMs = normalEnd, nowMs = now, totalDurationSec = 90)
        )

        // Beeps already in the past are skipped
        assertEquals(
            listOf(normalEnd - 2_000L, normalEnd - 1_000L),
            RestTimerRules.countdownBeepTimes(endTimeMs = normalEnd, nowMs = normalEnd - 2_500L, totalDurationSec = 90)
        )
        assertEquals(
            listOf(normalEnd - 1_000L),
            RestTimerRules.countdownBeepTimes(endTimeMs = normalEnd, nowMs = normalEnd - 1_500L, totalDurationSec = 90)
        )
        assertEquals(
            emptyList<Long>(),
            RestTimerRules.countdownBeepTimes(endTimeMs = normalEnd, nowMs = normalEnd - 500L, totalDurationSec = 90)
        )

        // A rest shorter than 3 seconds (e.g. 2 s) gives no countdown beeps — only the final tone
        assertEquals(
            emptyList<Long>(),
            RestTimerRules.countdownBeepTimes(endTimeMs = now + 2_000L, nowMs = now, totalDurationSec = 2)
        )

        // +30s shifts all three beeps to the new end time
        val extendNow = normalEnd - 2_500L
        val adjusted = RestTimerRules.adjustRestEndTime(
            currentEndTimeMs = normalEnd,
            currentTotalDurationSec = 90,
            completed = false,
            deltaSeconds = 30,
            nowMs = extendNow
        )
        val shiftedEnd = adjusted.endTimeMs!!
        assertEquals(normalEnd + 30_000L, shiftedEnd)
        assertEquals(
            listOf(shiftedEnd - 3_000L, shiftedEnd - 2_000L, shiftedEnd - 1_000L),
            RestTimerRules.countdownBeepTimes(
                endTimeMs = shiftedEnd,
                nowMs = extendNow,
                totalDurationSec = adjusted.totalDurationSec
            )
        )
    }

    @Test
    fun synthesizeCountdownWaveforms_matchChimeLoudnessAndExpectedDurations() {
        val sr = RestTimerRules.CHIME_SAMPLE_RATE
        val expectedPeak = (0.80 * Short.MAX_VALUE).toInt()

        val beep = RestTimerRules.synthesizeCountdownBeepPcm(sr)
        assertEquals((sr * 0.12).toInt(), beep.size)
        val beepPeak = beep.maxOf { abs(it.toInt()) }
        assertTrue("Expected beep peak near $expectedPeak, was $beepPeak", abs(beepPeak - expectedPeak) <= 10)
        assertTrue("Expected beep end near zero, was ${beep.last()}", abs(beep.last().toInt()) < 50)

        val finalTone = RestTimerRules.synthesizeCountdownFinalTonePcm(sr)
        assertEquals((sr * 0.50).toInt(), finalTone.size)
        val finalPeak = finalTone.maxOf { abs(it.toInt()) }
        assertTrue("Expected final tone peak near $expectedPeak, was $finalPeak", abs(finalPeak - expectedPeak) <= 10)
        assertTrue("Expected final tone end near zero, was ${finalTone.last()}", abs(finalTone.last().toInt()) < 50)

        val preview = RestTimerRules.synthesizeCountdownPreviewPcm(sr)
        assertEquals(3 * sr + finalTone.size, preview.size)
        val previewPeak = preview.maxOf { abs(it.toInt()) }
        assertTrue("Expected preview peak near $expectedPeak, was $previewPeak", abs(previewPeak - expectedPeak) <= 10)

        // Single-buffer 3-2-1 beeps have exact 1.000 s spacing and silence between beeps
        val threeBeeps = RestTimerRules.synthesizeCountdownBeepsPcm(3, sr)
        assertEquals(2 * sr + beep.size, threeBeeps.size)
        assertTrue(threeBeeps.slice(0 until beep.size).maxOf { abs(it.toInt()) } >= expectedPeak - 10)
        assertEquals(0, threeBeeps.slice((0.20 * sr).toInt() until (0.90 * sr).toInt()).maxOf { abs(it.toInt()) })
        assertTrue(threeBeeps.slice(sr until sr + beep.size).maxOf { abs(it.toInt()) } >= expectedPeak - 10)
        assertEquals(0, threeBeeps.slice((1.20 * sr).toInt() until (1.90 * sr).toInt()).maxOf { abs(it.toInt()) })
        assertTrue(threeBeeps.slice(2 * sr until 2 * sr + beep.size).maxOf { abs(it.toInt()) } >= expectedPeak - 10)

        assertEquals(sr + beep.size, RestTimerRules.synthesizeCountdownBeepsPcm(2, sr).size)
        assertEquals(beep.size, RestTimerRules.synthesizeCountdownBeepsPcm(1, sr).size)
        assertEquals(0, RestTimerRules.synthesizeCountdownBeepsPcm(0, sr).size)

        // Pre-warm wakes up 250 ms before the first beep, clamped to nowMs
        val now = 10_000L
        assertEquals(15_750L, RestTimerRules.countdownPreWarmTimeMs(firstBeepAtMs = 16_000L, nowMs = now))
        assertEquals(now, RestTimerRules.countdownPreWarmTimeMs(firstBeepAtMs = 10_100L, nowMs = now))
    }
}
