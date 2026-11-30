package com.example.ui.viewmodel

import com.example.data.AutoBackupWriter
import android.app.Application
import android.os.Build
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.example.data.model.RestSound
import com.example.service.WorkoutForegroundService
import com.example.ui.util.FeedbackUtils

/**
 * Platform side effects required by [RepDayViewModel], isolated behind an interface so
 * ViewModel logic can be unit-tested on the JVM without Robolectric or Android runtime dependencies.
 */
interface WorkoutPlatformHooks {
    fun triggerLightTick()
    fun triggerRestCompleteVibration()
    suspend fun playRestCompleteSound(
        restSound: RestSound,
        customSoundUri: String? = null,
        isTestPreview: Boolean = false
    ): String
    fun startOrSyncWorkoutService()
    fun stopWorkoutService()
    fun cancelRestDoneNotification()
    fun shouldPromptNotificationPermission(): Boolean
    fun registerProcessStopObserver(onStop: () -> Unit): () -> Unit

    /**
     * Writes an automatic backup into the user's chosen folder. Returns true on success.
     * Default does nothing, so test fakes don't need to implement it.
     */
    suspend fun writeAutoBackup(folderUri: String, fileName: String, content: String): Boolean = false
}

class AndroidWorkoutPlatformHooks(
    private val application: Application
) : WorkoutPlatformHooks {

    override fun triggerLightTick() {
        FeedbackUtils.triggerLightTick(application)
    }

    override fun triggerRestCompleteVibration() {
        FeedbackUtils.triggerRestCompleteVibration(application)
    }

    override suspend fun playRestCompleteSound(
        restSound: RestSound,
        customSoundUri: String?,
        isTestPreview: Boolean
    ): String = FeedbackUtils.playRestCompleteSound(
        context = application,
        restSound = restSound,
        customSoundUri = customSoundUri,
        isTestPreview = isTestPreview
    )

    override fun startOrSyncWorkoutService() {
        WorkoutForegroundService.startOrSync(application)
    }

    override fun stopWorkoutService() {
        WorkoutForegroundService.stop(application)
    }

    override fun cancelRestDoneNotification() {
        WorkoutForegroundService.cancelRestDoneNotification(application)
    }

    override fun shouldPromptNotificationPermission(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !WorkoutForegroundService.hasNotificationPermission(application)
    }

    override suspend fun writeAutoBackup(folderUri: String, fileName: String, content: String): Boolean =
        AutoBackupWriter.write(application, folderUri, fileName, content)

    override fun registerProcessStopObserver(onStop: () -> Unit): () -> Unit {
        val observer = object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                onStop()
            }
        }
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        lifecycle.addObserver(observer)
        return { lifecycle.removeObserver(observer) }
    }
}
