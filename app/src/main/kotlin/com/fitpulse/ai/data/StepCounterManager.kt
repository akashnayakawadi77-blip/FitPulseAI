package com.fitpulse.ai.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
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
 * Manages 24/7 date-wise step detection with automatic speed-based Start/Stop:
 * - Auto-STOPS counting when moving faster than 6.0 km/h (running/cycling/driving in a vehicle).
 * - Auto-STARTS counting again when speed drops to <= 6.0 km/h.
 * - Uses `Sensor.TYPE_STEP_COUNTER` (24/7 background), `Sensor.TYPE_STEP_DETECTOR` (instant live),
 *   and `Sensor.TYPE_ACCELEROMETER` (fallback).
 */
class StepCounterManager(
    context: Context,
    private val onStepsChanged: (Int) -> Unit,
    private val onSpeedStateChanged: (paused: Boolean, speedKmh: Float) -> Unit = { _, _ -> }
) : SensorEventListener {

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val stepCounterSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
    private val stepDetectorSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
    private val accelSensor: Sensor? =
        if (stepCounterSensor == null && stepDetectorSensor == null) {
            sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        } else null

    private var lastAccelPeakTimeMs = 0L
    private var lastAccelMagnitude = 9.81f
    private var isAboveThreshold = false

    private val speedListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!location.hasSpeed()) return
            if (location.hasAccuracy() && location.accuracy > 45f) return
            val speedKmh = (location.speed * 3.6f).coerceAtLeast(0f)
            val paused = updateSpeedGate(appContext, speedKmh)
            onSpeedStateChanged(paused, speedKmh)
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    val isSensorAvailable: Boolean
        get() = stepCounterSensor != null || stepDetectorSensor != null || accelSensor != null

    @SuppressLint("MissingPermission")
    fun start() {
        val sm = sensorManager ?: return
        stop()
        // Register with maxReportLatencyUs = 0 so events are delivered immediately, not batched.
        stepCounterSensor?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI, 0)
            sm.flush(this)
        }
        stepDetectorSensor?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, 0)
        }
        if (stepCounterSensor == null && stepDetectorSensor == null) {
            accelSensor?.let {
                sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }

        if (hasLocationPermission(appContext)) {
            runCatching {
                if (locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) {
                    locationManager.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        3_000L,
                        3f,
                        speedListener,
                        Looper.getMainLooper()
                    )
                }
                if (locationManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true) {
                    locationManager.requestLocationUpdates(
                        LocationManager.NETWORK_PROVIDER,
                        5_000L,
                        10f,
                        speedListener,
                        Looper.getMainLooper()
                    )
                }
            }
        }
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        onSpeedStateChanged(
            prefs.getBoolean(KEY_SPEED_PAUSED, false),
            prefs.getFloat(KEY_LAST_SPEED_KMH, 0f)
        )
    }

    fun stop() {
        sensorManager?.unregisterListener(this)
        runCatching {
            locationManager?.removeUpdates(speedListener)
        }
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
        const val MAX_WALKING_SPEED_KMH = 6.0f
        private const val PREFS_NAME = "fitpulse_steps"
        private const val KEY_LAST_SENSOR_TOTAL = "last_sensor_total"
        private const val KEY_LAST_SENSOR_DATE = "last_sensor_date"
        private const val KEY_PENDING_DETECTOR_STEPS = "pending_detector_steps"
        private const val KEY_SPEED_PAUSED = "speed_paused"
        private const val KEY_LAST_SPEED_KMH = "last_speed_kmh"
        private const val KEY_LAST_SPEED_TIME_MS = "last_speed_time_ms"
        private const val KEY_LAST_SYNC_TIME_MS = "last_sync_time_ms"
        private const val SPEED_PAUSE_TTL_MS = 60_000L
        private const val MAX_CROSS_DAY_GAP_MS = 6L * 3600L * 1000L
        private const val MAX_HUMAN_STEPS_PER_SEC = 2.8
        private const val PERIODIC_WORK_NAME = "fitpulse_step_sync_periodic"
        private const val IMMEDIATE_WORK_NAME = "fitpulse_step_sync_now"

        fun shouldPauseForSpeed(speedKmh: Float): Boolean = speedKmh > MAX_WALKING_SPEED_KMH

        fun hasActivityPermission(context: Context): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACTIVITY_RECOGNITION
                ) == PackageManager.PERMISSION_GRANTED
        }

        fun hasLocationPermission(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
        }

        fun hasAnyStepSensor(context: Context): Boolean {
            val sm = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                ?: return false
            return sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null ||
                sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null ||
                sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
        }

        @Synchronized
        fun updateSpeedGate(context: Context, speedKmh: Float): Boolean {
            val paused = shouldPauseForSpeed(speedKmh)
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SPEED_PAUSED, paused)
                .putFloat(KEY_LAST_SPEED_KMH, speedKmh)
                .putLong(KEY_LAST_SPEED_TIME_MS, System.currentTimeMillis())
                .apply()
            return paused
        }

        private fun isSpeedGateActive(prefs: android.content.SharedPreferences): Boolean {
            if (!prefs.getBoolean(KEY_SPEED_PAUSED, false)) return false
            val lastTime = prefs.getLong(KEY_LAST_SPEED_TIME_MS, 0L)
            val expired = (System.currentTimeMillis() - lastTime) > SPEED_PAUSE_TTL_MS
            if (expired) {
                prefs.edit().putBoolean(KEY_SPEED_PAUSED, false).apply()
                return false
            }
            return true
        }

        fun isSpeedPaused(context: Context): Boolean {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return isSpeedGateActive(prefs)
        }

        @Synchronized
        fun resetAllStepData(context: Context) {
            val appContext = context.applicationContext
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
            LocalDatabase(appContext).clearAllStepData()
        }

        @Synchronized
        fun resetTodayStepsOnly(context: Context) {
            val appContext = context.applicationContext
            val today = LocalDatabase.todayDateKey()
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_LAST_SENSOR_TOTAL, -1)
                .putString(KEY_LAST_SENSOR_DATE, today)
                .putInt(KEY_PENDING_DETECTOR_STEPS, 0)
                .putBoolean(KEY_SPEED_PAUSED, false)
                .putLong(KEY_LAST_SYNC_TIME_MS, System.currentTimeMillis())
                .apply()
            LocalDatabase(appContext).clearTodayStepsOnly(today)
        }

        /**
         * Guards against multi-day sensor dumps (when app was closed for 1+ days)
         * and impossible vehicle/vibration spikes (> 2.8 steps/sec).
         */
        fun filterRealisticDelta(
            rawDelta: Int,
            lastDate: String?,
            todayDate: String,
            elapsedMs: Long
        ): Int {
            if (rawDelta <= 0) return 0
            if (lastDate != null && lastDate != todayDate && elapsedMs > MAX_CROSS_DAY_GAP_MS) {
                return 0
            }
            if (elapsedMs > 0L) {
                val elapsedSec = (elapsedMs / 1000.0).coerceAtLeast(1.0)
                val maxAllowed = maxOf(250, (elapsedSec * MAX_HUMAN_STEPS_PER_SEC).toInt())
                if (rawDelta > maxAllowed) {
                    return 0
                }
            } else if (rawDelta > 500) {
                return 0
            }
            return rawDelta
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
        fun computeHardwareStepDelta(lastTotal: Int, currentTotal: Int, isPaused: Boolean = false): Int {
            if (isPaused) return 0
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
        @SuppressLint("MissingPermission")
        suspend fun syncOnceFromHardware(context: Context): Int? {
            val appContext = context.applicationContext
            if (!hasActivityPermission(appContext)) return null

            // Refresh speed gate from recent last-known GPS fix if available
            if (hasLocationPermission(appContext)) {
                val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                val lastLoc = runCatching { lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
                if (lastLoc != null && lastLoc.hasSpeed() &&
                    (System.currentTimeMillis() - lastLoc.time) <= 120_000L
                ) {
                    updateSpeedGate(appContext, (lastLoc.speed * 3.6f).coerceAtLeast(0f))
                }
            }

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
         * Automatically ignores steps when moving > 6.0 km/h or driving.
         */
        @Synchronized
        fun recordInstantStep(context: Context, countAgainstCounter: Boolean): Int {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val db = LocalDatabase(appContext)
            val today = LocalDatabase.todayDateKey()

            if (isSpeedGateActive(prefs)) {
                return db.loadDailySteps(today)
            }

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
         * When `isSpeedPaused` is true (> 6.0 km/h or driving), advances `KEY_LAST_SENSOR_TOTAL`
         * while discarding the delta so vehicle/fast-moving steps are never dumped later.
         */
        @Synchronized
        fun recordHardwareReading(context: Context, totalSinceBoot: Int): Int {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val db = LocalDatabase(appContext)
            val today = LocalDatabase.todayDateKey()

            val now = System.currentTimeMillis()
            val lastTotal = prefs.getInt(KEY_LAST_SENSOR_TOTAL, -1)
            val lastDate = prefs.getString(KEY_LAST_SENSOR_DATE, null)
            val lastSyncTime = prefs.getLong(KEY_LAST_SYNC_TIME_MS, 0L)
            val elapsedMs = if (lastSyncTime > 0L) (now - lastSyncTime).coerceAtLeast(0L) else 0L
            val pendingDetector = prefs.getInt(KEY_PENDING_DETECTOR_STEPS, 0)
            val speedPaused = isSpeedGateActive(prefs)

            val rawDelta = computeHardwareStepDelta(lastTotal, totalSinceBoot, isPaused = speedPaused)
            val safeDelta = filterRealisticDelta(rawDelta, lastDate, today, elapsedMs)
            val netDelta = if (speedPaused || safeDelta == 0) 0 else (safeDelta - pendingDetector).coerceAtLeast(0)

            val existingToday = db.loadDailySteps(today)
            val updatedToday = (existingToday + netDelta).coerceAtLeast(0)

            prefs.edit()
                .putInt(KEY_LAST_SENSOR_TOTAL, totalSinceBoot)
                .putString(KEY_LAST_SENSOR_DATE, today)
                .putInt(KEY_PENDING_DETECTOR_STEPS, 0)
                .putLong(KEY_LAST_SYNC_TIME_MS, now)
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
