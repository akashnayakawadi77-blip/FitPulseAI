package com.fitpulse.ai.data

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.camera.core.ImageProxy
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class PpgReading(
    val fingerDetected: Boolean,
    val bpm: Int? = null,
    val hrvMs: Int? = null,
    val recoveryStatus: String? = null
)

/**
 * Provides hardware heart-rate sensor streaming (when supported), live step detection
 * during walk/jog cardio sessions, and a CameraX PPG (photoplethysmography) pulse
 * peak + HRV (RMSSD) detector for phones without a dedicated heart-rate sensor.
 */
class HeartRateMonitor(context: Context) {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val heartRateSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
    private val stepDetectorSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)

    private var hrListener: SensorEventListener? = null
    private var stepListener: SensorEventListener? = null

    fun hasHardwareHeartRateSensor(): Boolean = heartRateSensor != null

    fun hasStepDetectorSensor(): Boolean = stepDetectorSensor != null

    fun startHardwareHeartRate(onBpmUpdate: (Int) -> Unit) {
        val sensor = heartRateSensor ?: return
        stopHardwareHeartRate()
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                val bpm = event?.values?.firstOrNull()?.roundToInt() ?: return
                if (bpm in 40..220) {
                    onBpmUpdate(bpm)
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        hrListener = listener
        sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
    }

    fun stopHardwareHeartRate() {
        hrListener?.let { sensorManager.unregisterListener(it) }
        hrListener = null
    }

    fun startSessionStepDetector(onStep: () -> Unit) {
        val sensor = stepDetectorSensor ?: return
        stopSessionStepDetector()
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                if (event?.sensor?.type == Sensor.TYPE_STEP_DETECTOR) {
                    onStep()
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        stepListener = listener
        sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST)
    }

    fun stopSessionStepDetector() {
        stepListener?.let { sensorManager.unregisterListener(it) }
        stepListener = null
    }

    fun release() {
        stopHardwareHeartRate()
        stopSessionStepDetector()
    }
}

/**
 * CameraX PPG signal processor.
 * Extracts beat-to-beat pulse intervals to compute BPM, HRV (RMSSD in ms),
 * and Recovery / Stress Readiness.
 */
class CameraPpgAnalyzer {
    private data class Sample(val timeMs: Long, val value: Double)

    private val samples = mutableListOf<Sample>()
    private var lastBpm: Int? = null
    private var lastHrvMs: Int? = null
    private var lastRecovery: String? = null

    fun reset() {
        samples.clear()
        lastBpm = null
        lastHrvMs = null
        lastRecovery = null
    }

    fun processImage(image: ImageProxy): PpgReading {
        val planes = image.planes
        if (planes.size < 3) {
            image.close()
            return PpgReading(false, lastBpm, lastHrvMs, lastRecovery)
        }

        val yBuffer = planes[0].buffer
        val vBuffer = planes[2].buffer // Cr (red chroma)
        val yRemaining = yBuffer.remaining()
        val vRemaining = vBuffer.remaining()

        var ySum = 0L
        var yCount = 0
        val yStep = 16
        var idx = 0
        while (idx < yRemaining) {
            ySum += (yBuffer.get(idx).toInt() and 0xFF)
            yCount++
            idx += yStep
        }

        var vSum = 0L
        var vCount = 0
        val vStep = 8
        idx = 0
        while (idx < vRemaining) {
            vSum += (vBuffer.get(idx).toInt() and 0xFF)
            vCount++
            idx += vStep
        }

        image.close()

        val avgY = if (yCount > 0) ySum.toDouble() / yCount else 0.0
        val avgCr = if (vCount > 0) vSum.toDouble() / vCount else 0.0

        val fingerDetected = avgCr > 138.0 && avgY in 25.0..235.0
        if (!fingerDetected) {
            return PpgReading(false, lastBpm, lastHrvMs, lastRecovery)
        }

        val now = System.currentTimeMillis()
        val signal = avgCr * 2.0 - avgY * 0.25
        samples.add(Sample(now, signal))

        val cutoff = now - 10_000L
        while (samples.isNotEmpty() && samples.first().timeMs < cutoff) {
            samples.removeAt(0)
        }

        val intervals = extractBeatIntervals()
        if (intervals.isNotEmpty()) {
            val medianIntervalMs = intervals.sorted()[intervals.size / 2]
            val bpm = (60_000.0 / medianIntervalMs).roundToInt()
            if (bpm in 45..200) {
                lastBpm = bpm
            }
            val rmssd = computeRmssdMs(intervals)
            if (rmssd != null) {
                lastHrvMs = rmssd
                lastRecovery = recoveryLabelForRmssd(rmssd)
            }
        }
        return PpgReading(true, lastBpm, lastHrvMs, lastRecovery)
    }

    private fun extractBeatIntervals(): List<Long> {
        if (samples.size < 35) return emptyList()
        val spanMs = samples.last().timeMs - samples.first().timeMs
        if (spanMs < 3_500L) return emptyList()

        val smoothed = DoubleArray(samples.size)
        val halfWin = 7
        for (i in samples.indices) {
            var sum = 0.0
            var count = 0
            for (j in (i - halfWin).coerceAtLeast(0)..(i + halfWin).coerceAtMost(samples.lastIndex)) {
                sum += samples[j].value
                count++
            }
            smoothed[i] = samples[i].value - (sum / count)
        }

        val peakTimes = mutableListOf<Long>()
        var lastPeakTime = 0L
        for (i in 2 until smoothed.lastIndex - 1) {
            val v = smoothed[i]
            if (v > 0.0 && v > smoothed[i - 1] && v >= smoothed[i + 1]) {
                val t = samples[i].timeMs
                if (t - lastPeakTime >= 320L) {
                    peakTimes.add(t)
                    lastPeakTime = t
                }
            }
        }

        if (peakTimes.size < 3) return emptyList()
        val intervals = mutableListOf<Long>()
        for (i in 1 until peakTimes.size) {
            val dt = peakTimes[i] - peakTimes[i - 1]
            if (dt in 320L..1500L) {
                intervals.add(dt)
            }
        }
        return intervals
    }

    companion object {
        fun computeRmssdMs(intervalsMs: List<Long>): Int? {
            if (intervalsMs.size < 2) return null
            var sumSq = 0.0
            var count = 0
            for (i in 1 until intervalsMs.size) {
                val diff = (intervalsMs[i] - intervalsMs[i - 1]).toDouble()
                sumSq += diff * diff
                count++
            }
            if (count == 0) return null
            return sqrt(sumSq / count).roundToInt().coerceIn(5, 200)
        }

        fun recoveryLabelForRmssd(rmssdMs: Int): String = when {
            rmssdMs >= 50 -> "Optimal Recovery (Low Stress)"
            rmssdMs >= 25 -> "Balanced Readiness"
            else -> "Elevated Stress / Fatigue"
        }
    }
}

data class VitalStatus(
    val level: String, // "Low", "Stable", "High", or "Pending"
    val approvedRange: String
)

object HeartRateEvaluation {
    fun evaluateBpm(bpm: Int, activity: com.fitpulse.ai.data.model.CardioActivityType): VitalStatus {
        return when (activity) {
            com.fitpulse.ai.data.model.CardioActivityType.RESTING -> when {
                bpm < 50 -> VitalStatus("Low", "Approved: 60–100 BPM")
                bpm <= 100 -> VitalStatus("Stable", "Approved: 60–100 BPM")
                else -> VitalStatus("High", "Approved: 60–100 BPM")
            }
            com.fitpulse.ai.data.model.CardioActivityType.WALKING -> when {
                bpm < 80 -> VitalStatus("Low", "Approved: 80–130 BPM")
                bpm <= 130 -> VitalStatus("Stable", "Approved: 80–130 BPM")
                else -> VitalStatus("High", "Approved: 80–130 BPM")
            }
            com.fitpulse.ai.data.model.CardioActivityType.JOGGING -> when {
                bpm < 110 -> VitalStatus("Low", "Approved: 110–170 BPM")
                bpm <= 170 -> VitalStatus("Stable", "Approved: 110–170 BPM")
                else -> VitalStatus("High", "Approved: 110–170 BPM")
            }
        }
    }

    fun evaluateHrv(hrvMs: Int): VitalStatus {
        if (hrvMs <= 0) return VitalStatus("Pending", "Approved: 25–100 ms")
        return when {
            hrvMs < 25 -> VitalStatus("Low", "Approved: 25–100 ms")
            hrvMs <= 100 -> VitalStatus("Stable", "Approved: 25–100 ms")
            else -> VitalStatus("High", "Approved: 25–100 ms")
        }
    }
}

/**
 * Pure touchscreen pulse-tap calculator: records beat timestamps as the user taps
 * the screen in rhythm with their wrist/neck pulse and computes BPM + beat-to-beat RMSSD.
 */
object TouchPulseTapper {
    fun calculateFromTimestamps(timestampsMs: List<Long>): PpgReading {
        if (timestampsMs.size < 2) {
            return PpgReading(fingerDetected = true)
        }
        val intervals = mutableListOf<Long>()
        for (i in 1 until timestampsMs.size) {
            val dt = timestampsMs[i] - timestampsMs[i - 1]
            if (dt in 300L..1600L) {
                intervals.add(dt)
            }
        }
        if (intervals.isEmpty()) {
            return PpgReading(fingerDetected = true)
        }
        val medianIntervalMs = intervals.sorted()[intervals.size / 2]
        val bpm = (60_000.0 / medianIntervalMs).roundToInt().coerceIn(40, 220)
        val rmssd = CameraPpgAnalyzer.computeRmssdMs(intervals)
        val recovery = rmssd?.let { CameraPpgAnalyzer.recoveryLabelForRmssd(it) }
        return PpgReading(
            fingerDetected = true,
            bpm = bpm,
            hrvMs = rmssd,
            recoveryStatus = recovery
        )
    }
}
