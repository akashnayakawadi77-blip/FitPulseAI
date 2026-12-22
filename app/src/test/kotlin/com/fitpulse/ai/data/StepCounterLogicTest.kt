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
}
