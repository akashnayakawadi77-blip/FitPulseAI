package com.fitpulse.ai.data

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.fitpulse.ai.data.model.DailyStepRecord
import com.fitpulse.ai.data.model.UserProfile
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Manages 24/7 date-wise step detection using Android's low-power hardware
 * `Sensor.TYPE_STEP_COUNTER`. Works both while the app is open (foreground listener)
 * and when the app is closed (via WorkManager periodic sync + BootReceiver).
 */
class StepCounterManager(
    context: Context,
    private val onStepsChanged: (Int) -> Unit
) : SensorEventListener {

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val stepSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)

    val isSensorAvailable: Boolean
        get() = stepSensor != null

    fun start() {
        stepSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stop() {
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_STEP_COUNTER) return
        val totalSinceBoot = event.values.firstOrNull()?.toInt() ?: return
        val todaySteps = recordHardwareReading(appContext, totalSinceBoot)
        onStepsChanged(todaySteps)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val PREFS_NAME = "fitpulse_steps"
        private const val KEY_LAST_SENSOR_TOTAL = "last_sensor_total"
        private const val KEY_LAST_SENSOR_DATE = "last_sensor_date"
        private const val PERIODIC_WORK_NAME = "fitpulse_step_sync_periodic"
        private const val IMMEDIATE_WORK_NAME = "fitpulse_step_sync_now"

        fun hasActivityPermission(context: Context): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACTIVITY_RECOGNITION
                ) == PackageManager.PERMISSION_GRANTED
        }

        fun scheduleBackgroundSync(context: Context) {
            val appContext = context.applicationContext
            val periodicRequest = PeriodicWorkRequestBuilder<StepSyncWorker>(15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                periodicRequest
            )
        }

        fun triggerImmediateSync(context: Context) {
            val appContext = context.applicationContext
            val request = OneTimeWorkRequestBuilder<StepSyncWorker>().build()
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        /**
         * Reads the current hardware step counter once (for background WorkManager sync)
         * and updates today's date-wise step log in SQLite.
         */
        suspend fun syncOnceFromHardware(context: Context): Int? {
            val appContext = context.applicationContext
            if (!hasActivityPermission(appContext)) return null
            val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                ?: return null
            val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return null

            val totalSinceBoot = withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine<Int?> { cont ->
                    val listener = object : SensorEventListener {
                        override fun onSensorChanged(event: SensorEvent?) {
                            if (event?.sensor?.type == Sensor.TYPE_STEP_COUNTER) {
                                val value = event.values.firstOrNull()?.toInt()
                                sensorManager.unregisterListener(this)
                                if (cont.isActive) cont.resume(value)
                            }
                        }

                        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                    }
                    val registered = sensorManager.registerListener(
                        listener,
                        sensor,
                        SensorManager.SENSOR_DELAY_NORMAL
                    )
                    if (!registered && cont.isActive) {
                        cont.resume(null)
                    }
                    cont.invokeOnCancellation {
                        sensorManager.unregisterListener(listener)
                    }
                }
            } ?: return null

            return recordHardwareReading(appContext, totalSinceBoot)
        }

        /**
         * Reboot-safe, date-wise step delta calculator.
         * Stores `last_sensor_total` & `last_sensor_date` so reboots or midnight rollovers
         * never erase already-recorded steps for a date.
         */
        @Synchronized
        fun recordHardwareReading(context: Context, totalSinceBoot: Int): Int {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val db = LocalDatabase(appContext)
            val today = LocalDatabase.todayDateKey()

            val lastTotal = prefs.getInt(KEY_LAST_SENSOR_TOTAL, -1)
            val lastDate = prefs.getString(KEY_LAST_SENSOR_DATE, null)

            val delta = when {
                lastTotal < 0 -> 0 // First ever calibration
                totalSinceBoot < lastTotal -> totalSinceBoot.coerceAtLeast(0) // Device rebooted
                else -> (totalSinceBoot - lastTotal).coerceAtLeast(0)
            }

            val existingToday = db.loadDailySteps(today)
            val updatedToday = if (lastDate == null || lastDate == today) {
                (existingToday + delta).coerceAtLeast(0)
            } else {
                // Midnight crossed while app was closed: preserve yesterday's saved total,
                // start today with the steps accumulated since the last background sync.
                (existingToday + delta).coerceAtLeast(0)
            }

            prefs.edit()
                .putInt(KEY_LAST_SENSOR_TOTAL, totalSinceBoot)
                .putString(KEY_LAST_SENSOR_DATE, today)
                .apply()

            db.saveDailySteps(today, updatedToday)
            db.saveLastActiveDate(today)

            val profile = db.loadUserProfile() ?: UserProfile()
            val strideMeters = ((profile.heightCm * 0.415f) / 100f).coerceIn(0.55f, 0.95f)
            val distanceKm = (updatedToday * strideMeters) / 1000f
            val calories = (distanceKm * profile.weightKg * 0.72f).roundToInt()

            db.upsertDailyStepRecord(
                DailyStepRecord(
                    dateKey = today,
                    steps = updatedToday,
                    caloriesBurned = calories,
                    distanceKm = distanceKm
                )
            )

            return updatedToday
        }
    }
}

class StepSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        StepCounterManager.syncOnceFromHardware(applicationContext)
        return Result.success()
    }
}

class StepBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            StepCounterManager.scheduleBackgroundSync(context)
            StepCounterManager.triggerImmediateSync(context)
        }
    }
}
