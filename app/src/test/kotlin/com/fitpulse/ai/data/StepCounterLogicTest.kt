package com.fitpulse.ai.data

import org.junit.Assert.assertEquals
import org.junit.Test

class StepCounterLogicTest {

    @Test
    fun `computeHardwareStepDelta returns zero on first calibration`() {
        assertEquals(0, StepCounterManager.computeHardwareStepDelta(lastTotal = -1, currentTotal = 5420))
    }

    @Test
    fun `computeHardwareStepDelta computes normal positive step difference`() {
        assertEquals(350, StepCounterManager.computeHardwareStepDelta(lastTotal = 5420, currentTotal = 5770))
    }

    @Test
    fun `computeHardwareStepDelta preserves post-reboot steps when sensor resets`() {
        assertEquals(125, StepCounterManager.computeHardwareStepDelta(lastTotal = 8500, currentTotal = 125))
    }

    @Test
    fun `shouldPauseForSpeed stops counting above 6 kmh and resumes at or below 6 kmh`() {
        assertEquals(false, StepCounterManager.shouldPauseForSpeed(4.5f))
        assertEquals(false, StepCounterManager.shouldPauseForSpeed(6.0f))
        assertEquals(true, StepCounterManager.shouldPauseForSpeed(6.1f))
        assertEquals(true, StepCounterManager.shouldPauseForSpeed(45.0f))
        assertEquals(0, StepCounterManager.computeHardwareStepDelta(lastTotal = 1000, currentTotal = 1250, isPaused = true))
    }

    @Test
    fun `filterRealisticDelta blocks multi-day dumps and impossible spikes`() {
        // Multi-day gap (Dec 25 -> Dec 28, > 6h elapsed): must return 0 instead of dumping 32k steps
        assertEquals(
            0,
            StepCounterManager.filterRealisticDelta(
                rawDelta = 32381,
                lastDate = "2026-12-25",
                todayDate = "2026-12-28",
                elapsedMs = 72L * 3600L * 1000L
            )
        )
        // Normal walking over 10 minutes (600s * 2.8 = 1680 max): 950 steps is allowed
        assertEquals(
            950,
            StepCounterManager.filterRealisticDelta(
                rawDelta = 950,
                lastDate = "2026-12-28",
                todayDate = "2026-12-28",
                elapsedMs = 600_000L
            )
        )
        // Sudden 5000-step spike in 60 seconds: blocked
        assertEquals(
            0,
            StepCounterManager.filterRealisticDelta(
                rawDelta = 5000,
                lastDate = "2026-12-28",
                todayDate = "2026-12-28",
                elapsedMs = 60_000L
            )
        )
    }

    @Test
    fun `repository calculates step calories and distance from daily steps`() {
        val repo = FitnessRepository(context = null)
        repo.addSteps(1000)
        val targets = repo.dailyTargets.value
        assertEquals(1000, targets.loggedSteps)
        assert(targets.stepDistanceKm > 0f)
        assert(targets.stepCaloriesBurned > 0)

        repo.resetStepsFromToday()
        assertEquals(0, repo.dailyTargets.value.loggedSteps)
        assertEquals(0, repo.dailyTargets.value.stepCaloriesBurned)
    }

    @Test
    fun `gym journey day counts accurately from December 1st IST`() {
        val ist = java.util.TimeZone.getTimeZone("Asia/Kolkata")
        val dec1 = FitnessRepository.defaultGymStartMillis()
        val dec28 = java.util.Calendar.getInstance(ist).apply {
            set(2026, java.util.Calendar.DECEMBER, 28, 12, 15, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals(1, FitnessRepository.calculateGymJourneyDays(dec1, dec1))
        assertEquals(28, FitnessRepository.calculateGymJourneyDays(dec1, dec28))
    }
}
