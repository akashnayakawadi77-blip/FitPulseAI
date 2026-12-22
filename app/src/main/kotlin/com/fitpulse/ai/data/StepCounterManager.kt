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
import kotlin.math.sqrt

/**
 * Manages 24/7 date-wise step detection using:
 * 1. `Sensor.TYPE_STEP_COUNTER` for 24/7 hardware step counting (even when closed, via WorkManager).
 * 2. `Sensor.TYPE_STEP_DETECTOR` for instant step-by-step live UI updates while the app is open
 *    (many OEMs batch TYPE_STEP_COUNTER for 10-60s, so STEP_DETECTOR gives immediate feedback).
 * 3. `Sensor.TYPE_ACCELEROMETER` lightweight peak fallback if a device lacks both step sensors.
 */
class StepCounterManager(
    context: Context,
    private val onStepsChanged: (Int) -> Unit
) : SensorEventListener {

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val stepCounterSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
    private val stepDetectorSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
    private val accelSensor: Sensor? =
        if (stepCounterSensor == null && stepDetectorSensor == null) {
            sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        } else null

    private var lastAccelPeakTimeMs = 0L
    private var lastAccelMagnitude = 9.81f
    private var isAboveThreshold = false

    val isSensorAvailable: Boolean
        get() = stepCounterSensor != null || stepDetectorSensor != null || accelSensor != null

    fun start() {
        val sm = sensorManager ?: return
        stop()
        // Register with maxReportLatencyUs = 0 so events are delivered immediately, not batched.
        stepCounterSensor?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI, 0)
        }
        stepDetectorSensor?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, 0)
        }
        if (stepCounterSensor == null && stepDetectorSensor == null) {
            accelSensor?.let {
                sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }
    }

    fun stop() {
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val sensorType = event?.sensor?.type ?: return
        when (sensorType) {
            Sensor.TYPE_STEP_COUNTER -> {
                val totalSinceBoot = event.values.firstOrNull()?.toInt() ?: return
                val todaySteps = recordHardwareReading(appContext, totalSinceBoot)
                onStepsChanged(todaySteps)
            }
            Sensor.TYPE_STEP_DETECTOR -> {
                val todaySteps = recordInstantStep(appContext, countAgainstCounter = stepCounterSensor != null)
                onStepsChanged(todaySteps)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val values = event.values
                if (values.size >= 3) {
                    val mag = sqrt(values[0] * values[0] + values[1] * values[1] + values[2] * values[2])
                    val filtered = mag - lastAccelMagnitude
                    lastAccelMagnitude = lastAccelMagnitude * 0.85f + mag * 0.15f
                    val now = System.currentTimeMillis()
                    if (!isAboveThreshold && filtered > 2.1f && (now - lastAccelPeakTimeMs) >= 320L) {
                        isAboveThreshold = true
                        lastAccelPeakTimeMs = now
                        val todaySteps = recordInstantStep(appContext, countAgainstCounter = false)
                        onStepsChanged(todaySteps)
                    } else if (filtered < 0.8f) {
                        isAboveThreshold = false
                    }
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val PREFS_NAME = "fitpulse_steps"
        private const val KEY_LAST_SENSOR_TOTAL = "last_sensor_total"
        private const val KEY_LAST_SENSOR_DATE = "last_sensor_date"
        private const val KEY_PENDING_DETECTOR_STEPS = "pending_detector_steps"
        private const val PERIODIC_WORK_NAME = "fitpulse_step_sync_periodic"
        private const val IMMEDIATE_WORK_NAME = "fitpulse_step_sync_now"

        fun hasActivityPermission(context: Context): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACTIVITY_RECOGNITION
                ) == PackageManager.PERMISSION_GRANTED
        }

        fun hasAnyStepSensor(context: Context): Boolean {
            val sm = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                ?: return false
            return sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null ||
                sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null ||
                sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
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
         * Pure reboot-safe delta helper.
         * If `lastTotal < 0`, returns 0 (initial calibration).
         * If `currentTotal < lastTotal`, device rebooted since last reading, so returns `currentTotal`.
         */
        fun computeHardwareStepDelta(lastTotal: Int, currentTotal: Int): Int {
            return when {
                lastTotal < 0 -> 0
                currentTotal < lastTotal -> currentTotal.coerceAtLeast(0)
                else -> (currentTotal - lastTotal).coerceAtLeast(0)
            }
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

            val totalSinceBoot = withTimeoutOrNull(4_000L) {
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
                        SensorManager.SENSOR_DELAY_FASTEST,
                        0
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
         * Records a single real-time step from `TYPE_STEP_DETECTOR` (or accelerometer fallback).
         * If `countAgainstCounter` is true, tracks pending detector steps so the next
         * `TYPE_STEP_COUNTER` batch does not double-count them.
         */
        @Synchronized
        fun recordInstantStep(context: Context, countAgainstCounter: Boolean): Int {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val db = LocalDatabase(appContext)
            val today = LocalDatabase.todayDateKey()

            val updatedToday = (db.loadDailySteps(today) + 1).coerceAtLeast(0)
            val pending = if (countAgainstCounter) {
                prefs.getInt(KEY_PENDING_DETECTOR_STEPS, 0) + 1
            } else {
                prefs.getInt(KEY_PENDING_DETECTOR_STEPS, 0)
            }

            prefs.edit()
                .putInt(KEY_PENDING_DETECTOR_STEPS, pending)
                .putString(KEY_LAST_SENSOR_DATE, today)
                .apply()

            persistStepRecord(db, today, updatedToday)
            return updatedToday
        }

        /**
         * Reboot-safe, date-wise step delta calculator.
         * Reconciles any instant `TYPE_STEP_DETECTOR` steps already counted in foreground
         * so steps are never double-counted.
         */
        @Synchronized
        fun recordHardwareReading(context: Context, totalSinceBoot: Int): Int {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val db = LocalDatabase(appContext)
            val today = LocalDatabase.todayDateKey()

            val lastTotal = prefs.getInt(KEY_LAST_SENSOR_TOTAL, -1)
            val pendingDetector = prefs.getInt(KEY_PENDING_DETECTOR_STEPS, 0)

            val rawDelta = computeHardwareStepDelta(lastTotal, totalSinceBoot)
            val netDelta = (rawDelta - pendingDetector).coerceAtLeast(0)

            val existingToday = db.loadDailySteps(today)
            val updatedToday = (existingToday + netDelta).coerceAtLeast(0)

            prefs.edit()
                .putInt(KEY_LAST_SENSOR_TOTAL, totalSinceBoot)
                .putString(KEY_LAST_SENSOR_DATE, today)
                .putInt(KEY_PENDING_DETECTOR_STEPS, 0)
                .apply()

            persistStepRecord(db, today, updatedToday)
            return updatedToday
        }

        private fun persistStepRecord(db: LocalDatabase, dateKey: String, steps: Int) {
            db.saveDailySteps(dateKey, steps)
            db.saveLastActiveDate(dateKey)

            val profile = db.loadUserProfile() ?: UserProfile()
            val strideMeters = ((profile.heightCm * 0.415f) / 100f).coerceIn(0.55f, 0.95f)
            val distanceKm = (steps * strideMeters) / 1000f
            val calories = (distanceKm * profile.weightKg * 0.72f).roundToInt()

            db.upsertDailyStepRecord(
                DailyStepRecord(
                    dateKey = dateKey,
                    steps = steps,
                    caloriesBurned = calories,
                    distanceKm = distanceKm
                )
            )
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
            val settings = LocalDatabase(context.applicationContext).loadReminderSettings()
            ReminderScheduler.applySettings(context.applicationContext, settings)
        }
    }
}
