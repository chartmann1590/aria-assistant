package com.aria.assistant.service

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import com.aria.assistant.engine.AriaLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AriaServiceController @Inject constructor(
    @ApplicationContext private val context: Context
) {
    @Volatile private var pendingStart = false

    /**
     * Starts the microphone foreground service only while Aria is on screen.
     * Android 12+ refuses foreground-service starts from the background
     * (ForegroundServiceStartNotAllowedException) and Android 14+ refuses a
     * microphone-type foreground service unless the app is visible
     * (SecurityException in startForeground). Both crashed the app in the
     * field when the engine finished loading after the user had left Aria.
     * A start requested in the background is remembered and retried by
     * [onAppForeground].
     */
    fun startService(): Boolean {
        if (!isAppInForeground()) {
            AriaLogger.d("AriaServiceController", "App not in foreground; deferring service start")
            pendingStart = true
            return false
        }
        return try {
            context.startForegroundService(Intent(context, AriaForegroundService::class.java))
            pendingStart = false
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException extends IllegalStateException.
            AriaLogger.e("AriaServiceController", "Foreground service start not allowed: ${e.message}", e)
            pendingStart = true
            false
        } catch (e: SecurityException) {
            AriaLogger.e("AriaServiceController", "Foreground service start refused: ${e.message}", e)
            pendingStart = true
            false
        }
    }

    /**
     * Called by the service when Android refused its foreground start, so the
     * next time Aria's UI comes to the foreground the start is retried.
     */
    fun onForegroundStartRefused() {
        pendingStart = true
    }

    /** Called when Aria's UI comes to the foreground; retries a deferred start. */
    fun onAppForeground() {
        if (pendingStart) startService()
    }

    private fun isAppInForeground(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }

    fun stopService() {
        val intent = Intent(context, AriaForegroundService::class.java)
        context.stopService(intent)
    }

    fun muteService() {
        val intent = Intent(context, AriaForegroundService::class.java).apply {
            action = AriaForegroundService.ACTION_MUTE
        }
        safeStart(intent)
    }

    fun triggerListening() {
        val intent = Intent(context, AriaForegroundService::class.java).apply {
            action = AriaForegroundService.ACTION_TRIGGER
        }
        safeStart(intent)
    }

    fun cancelListening() {
        val intent = Intent(context, AriaForegroundService::class.java).apply {
            action = AriaForegroundService.ACTION_CANCEL
        }
        safeStart(intent)
    }

    private fun safeStart(intent: Intent) {
        try {
            context.startService(intent)
        } catch (e: IllegalStateException) {
            // Background start restriction (Android 8+): the service is not running.
            AriaLogger.e("AriaServiceController", "Service command dropped: ${e.message}")
        }
    }

    fun needsBatteryOptimization(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return !pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun createBatteryOptIntent(): Intent {
        return Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    }
}
