package com.fitpulse.ai.data

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.camera.core.ImageProxy
import kotlin.math.roundToInt

/**
 * Provides hardware heart-rate sensor streaming (when supported), live step detection
 * during walk/jog cardio sessions, and a CameraX PPG (photoplethysmography) pulse
 * peak detector for phones without a dedicated heart-rate sensor.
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
 * Lightweight CameraX PPG signal processor.
 * When the user places a fingertip gently over the rear camera with the torch on,
 * each heartbeat causes a subtle pulsatile dip/rise in red-channel / Cr chroma intensity.
 */
class CameraPpgAnalyzer {
    private data class Sample(val timeMs: Long, val value: Double)

    private val samples = mutableListOf<Sample>()
    private var lastBpm: Int? = null

    fun reset() {
        samples.clear()
        lastBpm = null
    }

    /**
     * Extracts mean Cr (red-difference chroma, plane[2]) and Y (luma, plane[0]) from a YUV_420_888 frame.
     * Returns a pair of (fingerDetected, estimatedBpmOrNull).
     */
    fun processImage(image: ImageProxy): Pair<Boolean, Int?> {
        val planes = image.planes
        if (planes.size < 3) {
            image.close()
            return false to lastBpm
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

        // Finger over lit camera creates high red chroma (> 138) and moderate/warm luma
        val fingerDetected = avgCr > 138.0 && avgY in 25.0..235.0
        if (!fingerDetected) {
            return false to lastBpm
        }

        val now = System.currentTimeMillis()
        // Combine Cr and inverted Y for pulsatile blood-volume signal
        val signal = avgCr * 2.0 - avgY * 0.25
        samples.add(Sample(now, signal))

        // Keep trailing 10 seconds of samples
        val cutoff = now - 10_000L
        while (samples.isNotEmpty() && samples.first().timeMs < cutoff) {
            samples.removeAt(0)
        }

        val bpm = computeBpmFromSamples()
        if (bpm != null) {
            lastBpm = bpm
        }
        return true to (bpm ?: lastBpm)
    }

    private fun computeBpmFromSamples(): Int? {
        if (samples.size < 35) return null
        val spanMs = samples.last().timeMs - samples.first().timeMs
        if (spanMs < 3_500L) return null

        // Moving average detrending (window ~ 15 samples)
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

        // Peak detection with refractory period >= 320 ms (max ~187 BPM)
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

        if (peakTimes.size < 3) return null
        val intervals = mutableListOf<Long>()
        for (i in 1 until peakTimes.size) {
            val dt = peakTimes[i] - peakTimes[i - 1]
            if (dt in 320L..1500L) {
                intervals.add(dt)
            }
        }
        if (intervals.isEmpty()) return null
        val avgIntervalMs = intervals.sorted()[intervals.size / 2] // median interval for robustness
        val bpm = (60_000.0 / avgIntervalMs).roundToInt()
        return if (bpm in 45..200) bpm else null
    }
}
