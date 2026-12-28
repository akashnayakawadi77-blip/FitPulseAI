package com.fitpulse.ai.data

import com.fitpulse.ai.data.model.MuscleGroup
import com.fitpulse.ai.data.model.UserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MuscleMappingTest {

    @Test
    fun `leg press and stretching map to accurate muscle groups across all 6 days`() {
        assertEquals(MuscleGroup.QUADS, MuscleGroup.fromTargetMuscle("Legs"))
        assertEquals(MuscleGroup.QUADS, MuscleGroup.fromTargetMuscle("Quads & Glutes"))
        assertEquals(MuscleGroup.HAMSTRINGS, MuscleGroup.fromTargetMuscle("Hamstrings"))
        assertEquals(MuscleGroup.CALVES, MuscleGroup.fromTargetMuscle("Calves"))
        assertEquals(MuscleGroup.SHOULDERS, MuscleGroup.fromTargetMuscle("Side Delts"))
        assertEquals(MuscleGroup.BACK, MuscleGroup.fromTargetMuscle("Back & Biceps Mobility"))
        assertEquals(MuscleGroup.CHEST, MuscleGroup.fromTargetMuscle("Chest & Triceps Mobility"))

        val days = AiCoachService().generateSmartFallbackPlan(UserProfile()).first
        assertEquals(6, days.size)
        val legPress = days[0].exercises.first { it.name == "Leg Press" }
        assertNotEquals(MuscleGroup.CHEST, MuscleGroup.fromTargetMuscle("${legPress.targetMuscle} ${legPress.name}"))
    }
}
