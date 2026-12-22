package com.fitpulse.ai.data

import com.fitpulse.ai.data.model.UserProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiCoachDietitianTest {

    @Test
    fun `extractFoodQueryAndQuantity parses grams and food name`() {
        val (food, grams) = AiCoachService().extractFoodQueryAndQuantity("Nutrition facts in 150g paneer")
        assertEquals("paneer", food)
        assertEquals(150f, grams)
    }

    @Test
    fun `findWholeFoodMatch resolves paneer and chicken breast`() {
        val service = AiCoachService()
        assertNotNull(service.findWholeFoodMatch("paneer"))
        assertNotNull(service.findWholeFoodMatch("chicken breast"))
    }

    @Test
    fun `askCoach returns scaled nutrition facts and dietitian verdict`() = runBlocking {
        val service = AiCoachService()
        val reply = service.askCoach("How much protein in 200g chicken breast", UserProfile(name = "Akash"))
        assertTrue(reply.contains("Gloria"))
        assertTrue(reply.contains("330 kcal"))
        assertTrue(reply.contains("62.0g"))
        assertTrue(reply.contains("Practical Suggestions"))
    }
}
