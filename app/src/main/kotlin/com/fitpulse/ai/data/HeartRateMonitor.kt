package com.fitpulse.ai.data

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.camera.core.ImageProxy
import com.fitpulse.ai.data.model.CardioActivityType
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class PpgReading(
    val fingerDetected: Boolean,
    val bpm: Int? = null,
    val hrvMs: Int? = null,
    val recoveryStatus: String? = null,
    val signalQualityPct: Int = 0
)

/**
 * Provides hardware heart-rate sensor streaming (when supported), live step detection
 * during walk/jog cardio sessions, and a high-precision CameraX PPG pulse + HRV (RMSSD)
 * detector with parabolic sub-frame peak interpolation and outlier rejection.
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
 * High-precision CameraX PPG signal processor:
 * - Parabolic sub-frame peak interpolation (reduces 30fps ~33ms frame quantization error)
 * - +/-25% median beat-interval artifact filtering (rejects finger slips/motion spikes)
 * - Signal Quality Index (SQI) gating
 */
class CameraPpgAnalyzer {
    private data class Sample(val timeMs: Long, val value: Double)

    private val samples = mutableListOf<Sample>()
    private var lastBpm: Int? = null
    private var lastHrvMs: Int? = null
    private var lastRecovery: String? = null
    private var lastQualityPct: Int = 0

    fun reset() {
        samples.clear()
        lastBpm = null
        lastHrvMs = null
        lastRecovery = null
        lastQualityPct = 0
    }

    fun processImage(image: ImageProxy): PpgReading {
        val planes = image.planes
        if (planes.size < 3) {
            image.close()
            return PpgReading(false, lastBpm, lastHrvMs, lastRecovery, lastQualityPct)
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

        val fingerDetected = avgCr > 140.0 && avgY in 25.0..230.0
        if (!fingerDetected) {
            lastQualityPct = 0
            return PpgReading(false, lastBpm, lastHrvMs, lastRecovery, 0)
        }

        val now = System.currentTimeMillis()
        val signal = avgCr * 2.0 - avgY * 0.25
        samples.add(Sample(now, signal))

        val cutoff = now - 32_000L
        while (samples.isNotEmpty() && samples.first().timeMs < cutoff) {
            samples.removeAt(0)
        }

        val (cleanIntervals, qualityPct) = extractCleanBeatIntervals()
        lastQualityPct = qualityPct

        if (cleanIntervals.isNotEmpty()) {
            val medianIntervalMs = cleanIntervals.sorted()[cleanIntervals.size / 2]
            val bpm = (60_000.0 / medianIntervalMs).roundToInt()
            if (bpm in 45..200) {
                lastBpm = bpm
            }
            val rmssd = computeRmssdFromDoubleIntervals(cleanIntervals)
            if (rmssd != null) {
                lastHrvMs = rmssd
                lastRecovery = recoveryLabelForRmssd(rmssd)
            }
        }
        return PpgReading(true, lastBpm, lastHrvMs, lastRecovery, lastQualityPct)
    }

    private fun extractCleanBeatIntervals(): Pair<List<Double>, Int> {
        if (samples.size < 40) return emptyList<Double>() to 25
        val spanMs = samples.last().timeMs - samples.first().timeMs
        if (spanMs < 3_500L) return emptyList<Double>() to 30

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

        // Sub-frame peak times using parabolic interpolation
        val peakTimes = mutableListOf<Double>()
        var lastPeakTime = 0.0
        for (i in 2 until smoothed.lastIndex - 1) {
            val v = smoothed[i]
            if (v > 0.0 && v > smoothed[i - 1] && v >= smoothed[i + 1]) {
                val delta = interpolateSubFramePeakOffset(smoothed[i - 1], v, smoothed[i + 1])
                val avgFrameDt = ((samples[i + 1].timeMs - samples[i - 1].timeMs) / 2.0).coerceIn(10.0, 60.0)
                val exactTime = samples[i].timeMs.toDouble() + (delta * avgFrameDt)
                if (exactTime - lastPeakTime >= 320.0) {
                    peakTimes.add(exactTime)
                    lastPeakTime = exactTime
                }
            }
        }

        if (peakTimes.size < 4) return emptyList<Double>() to 45
        val rawIntervals = mutableListOf<Double>()
        for (i in 1 until peakTimes.size) {
            val dt = peakTimes[i] - peakTimes[i - 1]
            if (dt in 320.0..1500.0) {
                rawIntervals.add(dt)
            }
        }
        if (rawIntervals.isEmpty()) return emptyList<Double>() to 40

        val clean = filterOutlierIntervals(rawIntervals)
        val retentionRatio = clean.size.toDouble() / rawIntervals.size.toDouble()
        val countBonus = (clean.size.coerceAtMost(24) / 24.0) * 35.0
        val qualityPct = ((retentionRatio * 65.0) + countBonus).roundToInt().coerceIn(20, 98)
        return clean to qualityPct
    }

    companion object {
        fun interpolateSubFramePeakOffset(yPrev: Double, yPeak: Double, yNext: Double): Double {
            val denom = 2.0 * (yPrev - 2.0 * yPeak + yNext)
            if (abs(denom) < 1e-6) return 0.0
            return ((yPrev - yNext) / denom).coerceIn(-0.5, 0.5)
        }

        fun filterOutlierIntervals(intervalsMs: List<Double>): List<Double> {
            if (intervalsMs.size < 3) return intervalsMs
            val sorted = intervalsMs.sorted()
            val median = sorted[sorted.size / 2]
            val minAllowed = median * 0.75
            val maxAllowed = median * 1.25
            return intervalsMs.filter { it in minAllowed..maxAllowed }
        }

        fun computeRmssdFromDoubleIntervals(intervalsMs: List<Double>): Int? {
            if (intervalsMs.size < 2) return null
            var sumSq = 0.0
            var count = 0
            for (i in 1 until intervalsMs.size) {
                val diff = intervalsMs[i] - intervalsMs[i - 1]
                sumSq += diff * diff
                count++
            }
            if (count == 0) return null
            return sqrt(sumSq / count).roundToInt().coerceIn(5, 200)
        }

        fun computeRmssdMs(intervalsMs: List<Long>): Int? {
            return computeRmssdFromDoubleIntervals(intervalsMs.map { it.toDouble() })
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
    fun evaluateBpm(bpm: Int, activity: CardioActivityType): VitalStatus {
        return when (activity) {
            CardioActivityType.RESTING -> when {
                bpm < 50 -> VitalStatus("Low", "Approved: 60–100 BPM")
                bpm <= 100 -> VitalStatus("Stable", "Approved: 60–100 BPM")
                else -> VitalStatus("High", "Approved: 60–100 BPM")
            }
            CardioActivityType.WALKING -> when {
                bpm < 80 -> VitalStatus("Low", "Approved: 80–130 BPM")
                bpm <= 130 -> VitalStatus("Stable", "Approved: 80–130 BPM")
                else -> VitalStatus("High", "Approved: 80–130 BPM")
            }
            CardioActivityType.JOGGING -> when {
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
