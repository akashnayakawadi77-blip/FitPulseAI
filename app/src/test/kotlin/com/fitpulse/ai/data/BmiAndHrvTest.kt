package com.fitpulse.ai.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class BmiAndHrvTest {

    @Test
    fun `calculateBmiReport uses Indian BMI cutoffs and ideal weight range`() {
        val repo = FitnessRepository(context = null)
        // 170 cm -> 1.7^2 = 2.89; 64 kg -> 22.14 (Normal)
        val normal = repo.calculateBmiReport(weightKg = 64f, heightCm = 170f)
        assertEquals("Normal (Healthy)", normal.indianCategory)

        // 70 kg / 2.89 = 24.22 (Indian Overweight: 23.0 - 24.9)
        val overweight = repo.calculateBmiReport(weightKg = 70f, heightCm = 170f)
        assertEquals("Overweight (At Risk)", overweight.indianCategory)

        // 78 kg / 2.89 = 26.99 (Indian Obese: >= 25.0)
        val obese = repo.calculateBmiReport(weightKg = 78f, heightCm = 170f)
        assertEquals("Obese", obese.indianCategory)
    }

    @Test
    fun `computeRmssdMs calculates HRV and recovery readiness from beat intervals`() {
        val rmssd = CameraPpgAnalyzer.computeRmssdMs(listOf(800L, 845L, 790L, 850L))
        assertNotNull(rmssd)
        assertEquals("Optimal Recovery (Low Stress)", CameraPpgAnalyzer.recoveryLabelForRmssd(rmssd!!))
    }

    @Test
    fun `TouchPulseTapper calculates exact BPM from touchscreen beat timestamps`() {
        // 750ms apart = 80 BPM
        val reading = TouchPulseTapper.calculateFromTimestamps(listOf(1000L, 1750L, 2500L, 3250L, 4000L))
        assertEquals(80, reading.bpm)
    }

    @Test
    fun `HeartRateEvaluation classifies Low Stable High and approved ranges`() {
        assertEquals("Low", HeartRateEvaluation.evaluateBpm(45, com.fitpulse.ai.data.model.CardioActivityType.RESTING).level)
        assertEquals("Stable", HeartRateEvaluation.evaluateBpm(72, com.fitpulse.ai.data.model.CardioActivityType.RESTING).level)
        assertEquals("High", HeartRateEvaluation.evaluateBpm(112, com.fitpulse.ai.data.model.CardioActivityType.RESTING).level)
        assertEquals("Low", HeartRateEvaluation.evaluateHrv(18).level)
        assertEquals("Stable", HeartRateEvaluation.evaluateHrv(48).level)
        assertEquals("High", HeartRateEvaluation.evaluateHrv(110).level)
    }

    @Test
    fun `CameraPpgAnalyzer rejects motion outliers and interpolates sub-frame peaks`() {
        val filtered = CameraPpgAnalyzer.filterOutlierIntervals(listOf(800.0, 810.0, 1550.0, 795.0, 350.0, 805.0))
        assertEquals(4, filtered.size)
        val offset = CameraPpgAnalyzer.interpolateSubFramePeakOffset(yPrev = 8.0, yPeak = 10.0, yNext = 9.0)
        assert(offset > 0.0 && offset <= 0.5)
    }
}
