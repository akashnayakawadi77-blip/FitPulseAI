package com.fitpulse.ai.data

import android.util.Base64
import com.fitpulse.ai.data.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class AiCoachService {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun generateWorkoutAndNutrition(profile: UserProfile): Pair<List<WorkoutDay>, NutritionPlan> =
        withContext(Dispatchers.IO) {
            if (profile.geminiApiKey.isNotBlank()) {
                try {
                    val prompt = buildPlanPrompt(profile)
                    val responseJson = callGeminiApi(profile.geminiApiKey, prompt)
                    val parsed = parseGeminiResponse(responseJson)
                    if (parsed != null) return@withContext parsed
                } catch (e: Exception) {
                    e.printStackTrace()
                    // Fall back to built-in smart AI generator if network or API key fails
                }
            }
            // Intelligent scientific fallback tailored to user profile
            generateSmartFallbackPlan(profile)
        }

    suspend fun askCoach(question: String, profile: UserProfile): String = withContext(Dispatchers.IO) {
        val (foodQuery, requestedGrams) = extractFoodQueryAndQuantity(question)
        val localFoodMatch = findWholeFoodMatch(foodQuery ?: question)
        val worldwideMatches = if (foodQuery != null && isNutritionFactQuery(question)) {
            OpenFoodFactsService.searchWorldwideNutrition(foodQuery, limit = 3)
        } else {
            emptyList()
        }

        val liveFactsContext = buildString {
            if (localFoodMatch != null) {
                val scale = (requestedGrams ?: 100f) / 100f
                appendLine(
                    "Reference Whole Food (${localFoodMatch.name}, per ${requestedGrams?.toInt() ?: 100}g/ml): " +
                        "${(localFoodMatch.caloriesPer100g * scale).toInt()} kcal, " +
                        "Protein ${String.format("%.1f", localFoodMatch.proteinPer100g * scale)}g, " +
                        "Carbs ${String.format("%.1f", localFoodMatch.carbsPer100g * scale)}g, " +
                        "Fat ${String.format("%.1f", localFoodMatch.fatPer100g * scale)}g."
                )
            }
            if (worldwideMatches.isNotEmpty()) {
                appendLine("Worldwide OpenFoodFacts Live Matches (per 100g/ml):")
                worldwideMatches.forEach { item ->
                    val brandSuffix = if (item.brand.isNotBlank()) " (${item.brand})" else ""
                    appendLine(
                        "- ${item.name}$brandSuffix: ${item.caloriesPer100g} kcal | " +
                            "P: ${String.format("%.1f", item.proteinPer100g)}g | " +
                            "C: ${String.format("%.1f", item.carbsPer100g)}g | " +
                            "F: ${String.format("%.1f", item.fatPer100g)}g"
                    )
                }
            }
        }

        if (profile.geminiApiKey.isNotBlank()) {
            try {
                val prompt = """
                    You are Gloria, a Certified Registered Dietitian (RD), Clinical Sports Nutritionist, and Fitness Coach.
                    User profile:
                    - Name: ${profile.name}, Age: ${profile.age}, Weight: ${profile.weightKg}kg, Height: ${profile.heightCm}cm
                    - Primary Goal: ${profile.fitnessGoal.displayName}
                    - Fitness Level: ${profile.fitnessLevel.displayName}
                    - Gym Schedule: ${profile.daysPerWeek} days/week (${profile.workoutEnvironment.displayName})
                    ${if (liveFactsContext.isNotBlank()) "\nVerified Worldwide Nutrition Data:\n$liveFactsContext" else ""}
                    User question: "$question"
                    
                    Respond like a real-life practicing Registered Dietitian (RD):
                    1. Direct Answer & Verified Macros/Numbers
                    2. Clinical Reasoning (how it fits his 6-day gym split, 1,750 kcal / 124g protein schedule, and 3-4L water)
                    3. Gloria's Practical Suggestions (2-3 actionable food swaps, portions, and exact meal timing)
                    4. One short follow-up check-in question.
                """.trimIndent()

                val responseJson = callGeminiApi(profile.geminiApiKey, prompt)
                val text = extractTextFromGeminiResponse(responseJson)
                if (!text.isNullOrBlank()) return@withContext text
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // Professional Dietitian response powered by Worldwide OpenFoodFacts + Clinical Nutrition Engine
        generateDietitianResponse(
            question = question,
            profile = profile,
            foodQuery = foodQuery,
            requestedGrams = requestedGrams,
            localFoodMatch = localFoodMatch,
            worldwideMatches = worldwideMatches
        )
    }

    suspend fun analyzeMealPhoto(imageBytes: ByteArray, apiKey: String): MealScanResult = withContext(Dispatchers.IO) {
        if (apiKey.isNotBlank() && imageBytes.isNotEmpty()) {
            try {
                val base64 = Base64.encodeToString(imageBytes, Base64.NO_WRAP)
                val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key=$apiKey"
                val prompt = """
                    Analyze this food / meal photo (including Indian or international dishes).
                    Estimate the total portion shown and return ONLY valid JSON:
                    {
                      "name": "Dish Name",
                      "calories": 480,
                      "proteinGrams": 26,
                      "carbsGrams": 54,
                      "fatGrams": 16,
                      "servingDesc": "1 plate / bowl",
                      "note": "Brief breakdown of items detected"
                    }
                """.trimIndent()

                val bodyJson = buildJsonObject {
                    putJsonArray("contents") {
                        addJsonObject {
                            putJsonArray("parts") {
                                addJsonObject { put("text", prompt) }
                                addJsonObject {
                                    putJsonObject("inline_data") {
                                        put("mime_type", "image/jpeg")
                                        put("data", base64)
                                    }
                                }
                            }
                        }
                    }
                }.toString()

                val req = Request.Builder()
                    .url(url)
                    .post(bodyJson.toRequestBody("application/json".toMediaType()))
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val raw = resp.body?.string() ?: ""
                        val text = extractTextFromGeminiResponse(raw) ?: ""
                        val clean = text.substringAfter("```json").substringBeforeLast("```").trim().ifEmpty { text.trim() }
                        val obj = json.parseToJsonElement(clean).jsonObject
                        return@withContext MealScanResult(
                            name = obj["name"]?.jsonPrimitive?.content ?: "Scanned Meal",
                            calories = obj["calories"]?.jsonPrimitive?.intOrNull ?: 450,
                            proteinGrams = obj["proteinGrams"]?.jsonPrimitive?.intOrNull ?: 25,
                            carbsGrams = obj["carbsGrams"]?.jsonPrimitive?.intOrNull ?: 50,
                            fatGrams = obj["fatGrams"]?.jsonPrimitive?.intOrNull ?: 15,
                            servingDesc = obj["servingDesc"]?.jsonPrimitive?.content ?: "1 serving",
                            note = obj["note"]?.jsonPrimitive?.content ?: "Estimated by Gemini Vision",
                            usedGeminiVision = true
                        )
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // Smart offline/no-key template so user can review & adjust macros immediately
        MealScanResult(
            name = "Home Cooked Meal Plate",
            calories = 450,
            proteinGrams = 24,
            carbsGrams = 55,
            fatGrams = 14,
            servingDesc = "1 plate",
            note = if (apiKey.isBlank()) "Add Gemini API key in Coach tab for live photo recognition — adjust estimates below." else "Offline fallback — adjust estimates below.",
            usedGeminiVision = false
        )
    }

    private fun callGeminiApi(apiKey: String, promptText: String): String {
        val modelName = "gemini-2.5-flash"
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent?key=$apiKey"
        val requestBodyJson = buildJsonObject {
            putJsonArray("contents") {
                addJsonObject {
                    putJsonArray("parts") {
                        addJsonObject {
                            put("text", promptText)
                        }
                    }
                }
            }
        }.toString()

        val request = Request.Builder()
            .url(url)
            .post(requestBodyJson.toRequestBody("application/json".toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                // Fallback attempt to gemini-2.0-flash
                val fallbackUrl = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key=$apiKey"
                val fbRequest = Request.Builder()
                    .url(fallbackUrl)
                    .post(requestBodyJson.toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(fbRequest).execute().use { fbResponse ->
                    if (!fbResponse.isSuccessful) {
                        throw IllegalStateException("Gemini API call failed with code: ${response.code}")
                    }
                    return fbResponse.body?.string() ?: ""
                }
            }
            return response.body?.string() ?: ""
        }
    }

    private fun extractTextFromGeminiResponse(jsonString: String): String? {
        return try {
            val element = json.parseToJsonElement(jsonString)
            element.jsonObject["candidates"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("content")?.jsonObject
                ?.get("parts")?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("text")?.jsonPrimitive?.content
        } catch (e: Exception) {
            null
        }
    }

    private fun parseGeminiResponse(jsonString: String): Pair<List<WorkoutDay>, NutritionPlan>? {
        val text = extractTextFromGeminiResponse(jsonString) ?: return null
        return try {
            // Find JSON substring
            val cleanJson = text.substringAfter("```json")
                .substringBeforeLast("```")
                .trim()
                .ifEmpty { text.trim() }

            val root = json.parseToJsonElement(cleanJson).jsonObject
            val daysJson = root["workoutDays"]?.jsonArray ?: return null
            val nutritionJson = root["nutritionPlan"]?.jsonObject ?: return null

            val workoutDays = daysJson.mapIndexed { index, dayEl ->
                val dayObj = dayEl.jsonObject
                val exercises = (dayObj["exercises"]?.jsonArray ?: JsonArray(emptyList())).mapIndexed { exIdx, exEl ->
                    val exObj = exEl.jsonObject
                    Exercise(
                        id = "gemini_ex_${index}_$exIdx",
                        name = exObj["name"]?.jsonPrimitive?.content ?: "Exercise",
                        targetMuscle = exObj["targetMuscle"]?.jsonPrimitive?.content ?: "Full Body",
                        sets = exObj["sets"]?.jsonPrimitive?.intOrNull ?: 3,
                        reps = exObj["reps"]?.jsonPrimitive?.content ?: "10",
                        restSeconds = exObj["restSeconds"]?.jsonPrimitive?.intOrNull ?: 60,
                        weightKg = exObj["weightKg"]?.jsonPrimitive?.floatOrNull ?: 20f,
                        coachingTip = exObj["coachingTip"]?.jsonPrimitive?.content ?: "Maintain strict form."
                    )
                }
                WorkoutDay(
                    id = "gemini_day_$index",
                    dayTitle = dayObj["dayTitle"]?.jsonPrimitive?.content ?: "Day ${index + 1}",
                    focusArea = dayObj["focusArea"]?.jsonPrimitive?.content ?: "Strength",
                    exercises = exercises
                )
            }

            val meals = (nutritionJson["meals"]?.jsonArray ?: JsonArray(emptyList())).map { mealEl ->
                val mObj = mealEl.jsonObject
                MealPlanItem(
                    title = mObj["title"]?.jsonPrimitive?.content ?: "Balanced Meal",
                    mealType = mObj["mealType"]?.jsonPrimitive?.content ?: "General",
                    calories = mObj["calories"]?.jsonPrimitive?.intOrNull ?: 500,
                    proteinGrams = mObj["proteinGrams"]?.jsonPrimitive?.intOrNull ?: 30,
                    carbsGrams = mObj["carbsGrams"]?.jsonPrimitive?.intOrNull ?: 50,
                    fatGrams = mObj["fatGrams"]?.jsonPrimitive?.intOrNull ?: 15,
                    suggestion = mObj["suggestion"]?.jsonPrimitive?.content ?: "Whole foods, lean protein."
                )
            }

            val plan = NutritionPlan(
                dailyCalories = nutritionJson["dailyCalories"]?.jsonPrimitive?.intOrNull ?: 2200,
                proteinTargetGrams = nutritionJson["proteinTargetGrams"]?.jsonPrimitive?.intOrNull ?: 150,
                carbsTargetGrams = nutritionJson["carbsTargetGrams"]?.jsonPrimitive?.intOrNull ?: 220,
                fatTargetGrams = nutritionJson["fatTargetGrams"]?.jsonPrimitive?.intOrNull ?: 65,
                waterTargetMl = nutritionJson["waterTargetMl"]?.jsonPrimitive?.intOrNull ?: 3000,
                currentWaterMl = 0,
                meals = meals
            )

            Pair(workoutDays, plan)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun buildPlanPrompt(profile: UserProfile): String {
        return """
            You are a World-Class AI Fitness Trainer and Sports Nutritionist. Generate a structured workout routine and daily nutrition plan in pure JSON format (no markdown explanations).
            User Stats:
            - Age: ${profile.age}
            - Weight: ${profile.weightKg} kg, Height: ${profile.heightCm} cm
            - Goal: ${profile.fitnessGoal.displayName} (${profile.fitnessGoal.description})
            - Fitness Level: ${profile.fitnessLevel.displayName}
            - Equipment: ${profile.workoutEnvironment.displayName}
            - Days/Week: ${profile.daysPerWeek}

            Return JSON matching this schema:
            {
              "workoutDays": [
                {
                  "dayTitle": "Day 1: Chest & Triceps (Push)",
                  "focusArea": "Chest, Front Delts, Triceps",
                  "exercises": [
                    {
                      "name": "Barbell Bench Press",
                      "targetMuscle": "Chest",
                      "sets": 4,
                      "reps": "8-10",
                      "restSeconds": 90,
                      "weightKg": 40.0,
                      "coachingTip": "Retract scapula, lower bar to mid-chest, drive up explosively."
                    }
                  ]
                }
              ],
              "nutritionPlan": {
                "dailyCalories": 2400,
                "proteinTargetGrams": 160,
                "carbsTargetGrams": 260,
                "fatTargetGrams": 65,
                "waterTargetMl": 3200,
                "meals": [
                  {
                    "title": "Power Oatmeal & Eggs",
                    "mealType": "Breakfast",
                    "calories": 600,
                    "proteinGrams": 40,
                    "carbsGrams": 70,
                    "fatGrams": 18,
                    "suggestion": "3 whole eggs, 80g oats with berries and whey."
                  }
                ]
              }
            }
        """.trimIndent()
    }

    fun generateSmartFallbackPlan(profile: UserProfile): Pair<List<WorkoutDay>, NutritionPlan> {
        // Calculate BMR & TDEE
        // Mifflin-St Jeor: 10 * weight(kg) + 6.25 * height(cm) - 5 * age + 5 (male baseline)
        val bmr = (10 * profile.weightKg + 6.25 * profile.heightCm - 5 * profile.age + 5).toInt()
        val activityMultiplier = when (profile.daysPerWeek) {
            3 -> 1.375f
            4 -> 1.45f
            5 -> 1.55f
            else -> 1.65f
        }
        val tdee = (bmr * activityMultiplier).toInt()

        val dailyCalories = when (profile.fitnessGoal) {
            FitnessGoal.FAT_LOSS -> (tdee * 0.82f).toInt() // 18% deficit
            FitnessGoal.MUSCLE_BUILD -> (tdee * 1.12f).toInt() // 12% surplus
            FitnessGoal.STRENGTH -> (tdee * 1.05f).toInt()
            FitnessGoal.ENDURANCE -> tdee
        }

        // Protein: 2.0g per kg for muscle/cut, 1.6g for endurance
        val proteinTarget = (profile.weightKg * if (profile.fitnessGoal == FitnessGoal.MUSCLE_BUILD || profile.fitnessGoal == FitnessGoal.FAT_LOSS) 2.2f else 1.8f).toInt()
        val fatTarget = ((dailyCalories * 0.25f) / 9).toInt()
        val carbsTarget = ((dailyCalories - (proteinTarget * 4) - (fatTarget * 9)) / 4).coerceAtLeast(100)

        val days = when (profile.workoutEnvironment) {
            WorkoutEnvironment.FULL_GYM -> getGymSplit(profile)
            WorkoutEnvironment.DUMBBELLS_HOME -> getDumbbellSplit(profile)
            WorkoutEnvironment.BODYWEIGHT -> getBodyweightSplit(profile)
        }

        val meals = listOf(
            MealPlanItem(
                title = "Morning (Up to 9:00 AM) • 6 Boiled Eggs",
                mealType = "Morning",
                calories = 420,
                proteinGrams = 36,
                carbsGrams = 2,
                fatGrams = 30,
                suggestion = "6 boiled eggs (whole or 4 whole + 2 whites as preferred) before 9:00 AM for steady morning protein."
            ),
            MealPlanItem(
                title = "11:30 AM • 250 ml Low-Fat Protein Milk",
                mealType = "Mid-Morning",
                calories = 150,
                proteinGrams = 18,
                carbsGrams = 12,
                fatGrams = 2,
                suggestion = "250 ml chilled low-fat protein milk to bridge morning and lunch."
            ),
            MealPlanItem(
                title = "1:45 PM • Homemade Lunch",
                mealType = "Lunch",
                calories = 550,
                proteinGrams = 24,
                carbsGrams = 72,
                fatGrams = 16,
                suggestion = "Home-cooked meal: Dal, 2 Rotis or Rice, seasonal Sabzi, curd & fresh salad."
            ),
            MealPlanItem(
                title = "3:30 PM • 250 ml Low-Fat Protein Milk",
                mealType = "Afternoon",
                calories = 150,
                proteinGrams = 18,
                carbsGrams = 12,
                fatGrams = 2,
                suggestion = "250 ml low-fat protein milk for sustained pre-workout amino acids."
            ),
            MealPlanItem(
                title = "Evening • 4 Whole Eggs Boiled Omelette + 50g Rice",
                mealType = "Evening",
                calories = 480,
                proteinGrams = 28,
                carbsGrams = 39,
                fatGrams = 22,
                suggestion = "4 whole eggs boiled omelette paired with 50g cooked/weighed rice for post-gym recovery."
            )
        )

        val nutritionPlan = NutritionPlan(
            dailyCalories = 1750,
            proteinTargetGrams = 124,
            carbsTargetGrams = 137,
            fatTargetGrams = 72,
            waterTargetMl = 3500, // 3 to 4 Liters daily target
            currentWaterMl = 0,
            meals = meals
        )

        return Pair(days, nutritionPlan)
    }

    private fun getGymSplit(profile: UserProfile): List<WorkoutDay> {
        val (repRange, restSec) = when (profile.fitnessGoal) {
            FitnessGoal.STRENGTH -> "4-6" to 120
            FitnessGoal.MUSCLE_BUILD -> "8-12" to 75
            FitnessGoal.FAT_LOSS -> "10-15" to 45
            FitnessGoal.ENDURANCE -> "15-20" to 30
        }

        val legsShouldersExercises = listOf(
            Exercise("ex_squat", "Barbell Back Squat", "Quads & Glutes", 4, repRange, restSec, 60f, "Hit parallel depth, drive knees outward on the way up."),
            Exercise("ex_leg_press", "Leg Press", "Quads & Glutes", 3, "10-12", restSec, 100f, "Keep feet shoulder-width, avoid locking knees at the top."),
            Exercise("ex_rdl", "Romanian Deadlift (RDL)", "Hamstrings", 3, repRange, restSec, 45f, "Hinge at hips, feel a deep hamstring stretch."),
            Exercise("ex_calf_raise", "Standing Calf Raises", "Calves", 4, "15", 30, 40f, "Pause 2 seconds at the bottom stretch and top squeeze."),
            Exercise("ex_ohp", "Standing Overhead Press", "Shoulders", 4, repRange, restSec, 30f, "Brace your core and press straight overhead."),
            Exercise("ex_lat_raise", "Dumbbell Lateral Raises", "Side Delts", 4, "12-15", 45, 8f, "Lead with elbows, pause briefly at shoulder height."),
            Exercise("ex_stretch_ls", "Mandatory Stretching (Quads, Hamstrings, Shoulders)", "Quads & Shoulders Mobility", 2, "30-45s", 15, 0f, "Hold quad, hamstring, calf, and cross-body shoulder stretches slowly.")
        )

        val chestTricepsExercises = listOf(
            Exercise("ex_bench", "Barbell Bench Press", "Chest", 4, repRange, restSec, 50f, "Keep shoulder blades retracted and elbows at 45 degrees."),
            Exercise("ex_incline_db", "Incline Dumbbell Press", "Upper Chest", 3, repRange, restSec, 18f, "Angle bench to 30 degrees and control the lowering phase."),
            Exercise("ex_chest_fly", "Cable Chest Flys", "Chest", 3, "12-15", 45, 12f, "Squeeze inner chest smoothly without swinging."),
            Exercise("ex_tricep_push", "Cable Tricep Pushdown", "Triceps", 3, "10-12", 45, 20f, "Keep elbows pinned to your ribs throughout."),
            Exercise("ex_skull_crush", "EZ Bar Skullcrushers", "Triceps", 3, "10-12", 45, 18f, "Lower bar to forehead level with upper arms steady."),
            Exercise("ex_stretch_ct", "Mandatory Stretching (Chest Doorway & Overhead Tricep)", "Chest & Triceps Mobility", 2, "30-45s", 15, 0f, "Stretch pecs and triceps gently to prevent tightness.")
        )

        val backBicepsExercises = listOf(
            Exercise("ex_lat_pulldown", "Lat Pulldown (Wide Grip)", "Lats", 4, repRange, restSec, 45f, "Pull bar down to upper chest, drive elbows down."),
            Exercise("ex_seated_row", "Seated Cable Row", "Mid Back", 3, repRange, restSec, 40f, "Squeeze your shoulder blades together at full contraction."),
            Exercise("ex_db_row", "Single-Arm Dumbbell Row", "Back", 3, repRange, restSec, 20f, "Pull elbow toward your hip, keep torso flat."),
            Exercise("ex_face_pull", "Rope Face Pulls", "Rear Delts / Posture", 3, "15", 45, 15f, "Pull rope towards eye level and rotate hands outward."),
            Exercise("ex_bicep_curl", "Incline Dumbbell Bicep Curls", "Biceps", 3, "10-12", 45, 10f, "Full elbow extension at the bottom for maximum stretch."),
            Exercise("ex_hammer_curl", "Dumbbell Hammer Curls", "Biceps & Forearms", 3, "10-12", 45, 12f, "Keep palms neutral and control the descent."),
            Exercise("ex_stretch_bb", "Mandatory Stretching (Lats Hang, Upper Back & Bicep)", "Back & Biceps Mobility", 2, "30-45s", 15, 0f, "Dead hang / child's pose for lats and wall stretch for biceps.")
        )

        return listOf(
            WorkoutDay(
                id = "day_1_legs_shoulders",
                dayTitle = "Day 1: Legs & Shoulders + Stretching",
                focusArea = "Quads, Hamstrings, Delts & Mandatory Stretching",
                exercises = legsShouldersExercises
            ),
            WorkoutDay(
                id = "day_2_chest_triceps",
                dayTitle = "Day 2: Chest & Triceps + Stretching",
                focusArea = "Chest Hypertrophy, Triceps & Mandatory Stretching",
                exercises = chestTricepsExercises
            ),
            WorkoutDay(
                id = "day_3_back_biceps",
                dayTitle = "Day 3: Back & Biceps + Stretching",
                focusArea = "Lats, Mid-Back, Biceps & Mandatory Stretching",
                exercises = backBicepsExercises
            ),
            WorkoutDay(
                id = "day_4_legs_shoulders",
                dayTitle = "Day 4: Legs & Shoulders (Repeat) + Stretching",
                focusArea = "Quads, Hamstrings, Delts & Mandatory Stretching",
                exercises = legsShouldersExercises.map { it.copy(id = "${it.id}_d4") }
            ),
            WorkoutDay(
                id = "day_5_chest_triceps",
                dayTitle = "Day 5: Chest & Triceps (Repeat) + Stretching",
                focusArea = "Chest Hypertrophy, Triceps & Mandatory Stretching",
                exercises = chestTricepsExercises.map { it.copy(id = "${it.id}_d5") }
            ),
            WorkoutDay(
                id = "day_6_back_biceps",
                dayTitle = "Day 6: Back & Biceps (Repeat) + Stretching",
                focusArea = "Lats, Mid-Back, Biceps & Mandatory Stretching",
                exercises = backBicepsExercises.map { it.copy(id = "${it.id}_d6") }
            )
        )
    }

    private fun getDumbbellSplit(profile: UserProfile): List<WorkoutDay> {
        return listOf(
            WorkoutDay(
                id = "db_day1",
                dayTitle = "Day 1: Dumbbell Upper Body Blast",
                focusArea = "Chest, Shoulders & Back",
                exercises = listOf(
                    Exercise("db_floor_press", "Dumbbell Floor / Flat Press", "Chest", 4, "10-12", 60, 16f, "Touch dumbbells lightly at top, keep control."),
                    Exercise("db_row", "Bent-Over Single Arm DB Row", "Back", 4, "10-12", 60, 14f, "Pull elbow towards hip pocket, pause 1 second."),
                    Exercise("db_seated_press", "Seated Dumbbell Shoulder Press", "Shoulders", 3, "10-12", 60, 12f, "Press smooth and lockout without shrugging."),
                    Exercise("db_curls", "Standing Dumbbell Bicep Curls", "Biceps", 3, "12", 45, 10f, "Supinate wrist on the way up.")
                )
            ),
            WorkoutDay(
                id = "db_day2",
                dayTitle = "Day 2: Dumbbell Lower Body & Core",
                focusArea = "Quads, Glutes & Abs",
                exercises = listOf(
                    Exercise("db_goblet_squat", "Dumbbell Goblet Squat", "Quads & Glutes", 4, "12-15", 60, 20f, "Hold dumbbell tight to chest, sit between hips."),
                    Exercise("db_lunges", "Dumbbell Walking Lunges", "Quads & Glutes", 3, "12 per leg", 60, 10f, "Keep chest tall, 90 degree angle on front knee."),
                    Exercise("db_rdl", "Dumbbell Romanian Deadlift", "Hamstrings", 4, "10-12", 60, 16f, "Slight knee bend, hinge at hips."),
                    Exercise("db_russian_twist", "Dumbbell Russian Twists", "Obliques", 3, "20 total", 45, 6f, "Rotate torso fully from side to side.")
                )
            )
        )
    }

    private fun getBodyweightSplit(profile: UserProfile): List<WorkoutDay> {
        return listOf(
            WorkoutDay(
                id = "bw_day1",
                dayTitle = "Day 1: Calisthenics Push & Core",
                focusArea = "Chest, Triceps & Core Strength",
                exercises = listOf(
                    Exercise("bw_pushup", "Standard / Diamond Push-Ups", "Chest & Triceps", 4, "15-20", 45, 0f, "Full range of motion: chest to ground."),
                    Exercise("bw_pike_pushup", "Pike Push-Ups (Shoulder Focus)", "Delts", 3, "10-12", 60, 0f, "Hips high in the air, lower crown of head forward."),
                    Exercise("bw_chair_dips", "Bench / Chair Tricep Dips", "Triceps", 3, "15", 45, 0f, "Lower until arms form 90 degrees, press up."),
                    Exercise("bw_hollow_body", "Hollow Body Core Hold", "Abs", 4, "30-45s", 45, 0f, "Press lower back flat into floor, toes pointed.")
                )
            ),
            WorkoutDay(
                id = "bw_day2",
                dayTitle = "Day 2: Calisthenics Legs & Explosive Cardio",
                focusArea = "Leg Endurance & Fat Burn",
                exercises = listOf(
                    Exercise("bw_squats", "Tempo Air Squats", "Quads", 4, "20-25", 45, 0f, "3 seconds down, explosive drive up."),
                    Exercise("bw_jump_lunges", "Plyometric Jump Lunges", "Leg Power & Cardio", 3, "12 per leg", 60, 0f, "Soft landing on the balls of your feet."),
                    Exercise("bw_glute_bridge", "Single-Leg Glute Bridges", "Glutes", 3, "15 per leg", 45, 0f, "Drive through heel, hold at peak 2 seconds."),
                    Exercise("bw_mountain_climbers", "Fast Mountain Climbers", "Core & Cardio", 4, "40s", 30, 0f, "Keep hips down, drive knees towards chest.")
                )
            )
        )
    }

    internal fun isNutritionFactQuery(question: String): Boolean {
        val q = question.lowercase()
        val nutritionKeywords = listOf(
            "calorie", "kcal", "protein", "carb", "fat", "macro", "nutrition", "nutrients",
            "fiber", "sugar", "vitamin", "mineral", "healthy", "good for", "bad for",
            "can i eat", "should i eat", "how much", "facts", "benefit", "grams", "gm", "ml"
        )
        return nutritionKeywords.any { q.contains(it) } || extractFoodQueryAndQuantity(question).first != null
    }

    internal fun extractFoodQueryAndQuantity(question: String): Pair<String?, Float?> {
        val q = question.lowercase().trim()
        val qtyRegex = Regex("""(\d+(?:\.\d+)?)\s*(g|gm|grams|gram|ml|kg)\b""")
        val qtyMatch = qtyRegex.find(q)
        val grams = qtyMatch?.let { m ->
            val num = m.groupValues[1].toFloatOrNull() ?: 100f
            val unit = m.groupValues[2]
            if (unit == "kg") num * 1000f else num
        }

        var cleaned = q
            .replace(qtyRegex, " ")
            .replace(Regex("""[?!.,'"]"""), " ")

        val stopPhrases = listOf(
            "how many calories in", "how much protein in", "how much carbs in", "how much fat in",
            "what are the nutrition facts of", "nutrition facts of", "nutrition facts for",
            "nutrition facts", "nutrition in", "macros in", "macros for", "calories in",
            "calories of", "protein in", "nutrition", "facts",
            "tell me about", "is it good to eat", "can i eat", "should i eat", "what about",
            "how many", "how much", "what is the", "what is", "per 100g", "per 100ml",
            "good for fat loss", "good for muscle", "for muscle gain", "for weight loss",
            "daily", "per day", "and", "with", "the", "of", "in", "for", "a", "an", "is", "are"
        )
        stopPhrases.forEach { phrase ->
            cleaned = cleaned.replace(Regex("""\b${Regex.escape(phrase)}\b"""), " ")
        }
        cleaned = cleaned.replace(Regex("""\s+"""), " ").trim()
        val query = cleaned.takeIf { it.length >= 2 }
        return query to grams
    }

    internal fun findWholeFoodMatch(query: String): WorldwideNutritionFact? {
        val q = query.lowercase()
        val wholeFoods = listOf(
            WorldwideNutritionFact("Boiled Whole Egg", "Whole Food (per 100g ~2 eggs)", 155, 13.0, 1.1, 11.0, 0.0, 1.1, "100g (~2 eggs)"),
            WorldwideNutritionFact("Egg White", "Whole Food", 52, 11.0, 0.7, 0.2, 0.0, 0.7, "100g (~3 whites)"),
            WorldwideNutritionFact("Chicken Breast (Cooked)", "Whole Food", 165, 31.0, 0.0, 3.6, 0.0, 0.0, "100g"),
            WorldwideNutritionFact("Paneer (Cottage Cheese)", "Indian Dairy", 265, 18.3, 1.2, 20.8, 0.0, 0.5, "100g"),
            WorldwideNutritionFact("Low-Fat Paneer", "Indian Dairy", 175, 21.0, 3.5, 8.5, 0.0, 0.5, "100g"),
            WorldwideNutritionFact("Low-Fat Milk / Protein Milk", "Dairy", 60, 7.2, 4.8, 0.8, 0.0, 4.8, "100ml"),
            WorldwideNutritionFact("Curd / Dahi (Plain)", "Dairy", 61, 3.5, 4.7, 3.3, 0.0, 4.7, "100g"),
            WorldwideNutritionFact("Greek Yogurt", "Dairy", 87, 10.0, 3.6, 0.4, 0.0, 3.2, "100g"),
            WorldwideNutritionFact("Whey Protein Powder", "Supplement", 400, 80.0, 6.0, 4.0, 0.0, 3.0, "100g (30g scoop = 24g P)"),
            WorldwideNutritionFact("Rolled Oats (Dry)", "Whole Grain", 389, 16.9, 66.3, 6.9, 10.6, 0.0, "100g"),
            WorldwideNutritionFact("Cooked White Rice", "Staple Grain", 130, 2.7, 28.0, 0.3, 0.4, 0.1, "100g"),
            WorldwideNutritionFact("Cooked Brown Rice", "Whole Grain", 112, 2.6, 23.5, 0.9, 1.8, 0.4, "100g"),
            WorldwideNutritionFact("Whole Wheat Roti / Chapati", "Indian Bread", 297, 9.6, 56.0, 3.7, 9.2, 1.2, "100g (~3 rotis)"),
            WorldwideNutritionFact("Dal / Cooked Lentils", "Legume", 116, 9.0, 20.1, 0.4, 7.9, 1.8, "100g"),
            WorldwideNutritionFact("Soya Chunks (Dry)", "Plant Protein", 345, 52.0, 33.0, 0.5, 13.0, 0.0, "100g"),
            WorldwideNutritionFact("Tofu (Firm)", "Plant Protein", 144, 15.8, 2.8, 8.7, 2.3, 0.6, "100g"),
            WorldwideNutritionFact("Fish / Salmon / Rohu", "Lean Seafood", 180, 22.0, 0.0, 9.5, 0.0, 0.0, "100g"),
            WorldwideNutritionFact("Banana", "Fresh Fruit", 89, 1.1, 22.8, 0.3, 2.6, 12.2, "100g (~1 small)"),
            WorldwideNutritionFact("Apple", "Fresh Fruit", 52, 0.3, 13.8, 0.2, 2.4, 10.4, "100g"),
            WorldwideNutritionFact("Avocado", "Healthy Fat", 160, 2.0, 8.5, 14.7, 6.7, 0.7, "100g"),
            WorldwideNutritionFact("Almonds", "Nuts", 579, 21.2, 21.6, 49.9, 12.5, 4.4, "100g"),
            WorldwideNutritionFact("Peanut Butter (Natural)", "Nut Butter", 588, 25.0, 20.0, 50.0, 6.0, 9.0, "100g"),
            WorldwideNutritionFact("Sweet Potato (Boiled)", "Complex Carb", 76, 1.4, 17.7, 0.1, 2.5, 5.7, "100g"),
            WorldwideNutritionFact("Broccoli", "Vegetable", 34, 2.8, 6.6, 0.4, 2.6, 1.7, "100g"),
            WorldwideNutritionFact("Desi Ghee / Olive Oil", "Cooking Fat", 890, 0.0, 0.0, 99.8, 0.0, 0.0, "100g")
        )
        return wholeFoods.firstOrNull { item ->
            val words = item.name.lowercase().split(" ", "/", "(", ")").filter { it.length >= 3 }
            words.any { w -> q.contains(w) }
        }
    }

    private fun generateDietitianResponse(
        question: String,
        profile: UserProfile,
        foodQuery: String?,
        requestedGrams: Float?,
        localFoodMatch: WorldwideNutritionFact?,
        worldwideMatches: List<WorldwideNutritionFact>
    ): String {
        val q = question.lowercase().trim()
        val grams = requestedGrams ?: 100f
        val scale = grams / 100f

        // 1. If we found live worldwide OpenFoodFacts data or a clinical whole-food match, give exact Dietitian breakdown
        if (worldwideMatches.isNotEmpty() || localFoodMatch != null) {
            val sb = StringBuilder()
            sb.appendLine("🥗 **Gloria (Dietitian) • Nutrition Breakdown**")
            sb.appendLine()

            if (localFoodMatch != null) {
                val kcal = (localFoodMatch.caloriesPer100g * scale).roundToInt()
                val p = localFoodMatch.proteinPer100g * scale
                val c = localFoodMatch.carbsPer100g * scale
                val f = localFoodMatch.fatPer100g * scale
                sb.appendLine("**${localFoodMatch.name}** (for **${grams.toInt()}g/ml**):")
                sb.appendLine("• Calories: **$kcal kcal**")
                sb.appendLine("• Protein: **${String.format("%.1f", p)}g** | Carbs: **${String.format("%.1f", c)}g** | Fat: **${String.format("%.1f", f)}g**")
                localFoodMatch.fiberPer100g?.let { fib ->
                    if (fib > 0.0) sb.appendLine("• Fiber: **${String.format("%.1f", fib * scale)}g**")
                }
                sb.appendLine()
            }

            if (worldwideMatches.isNotEmpty()) {
                sb.appendLine("🌍 **Worldwide Food Database (OpenFoodFacts):**")
                worldwideMatches.take(2).forEach { item ->
                    val brand = if (item.brand.isNotBlank()) " — *${item.brand}*" else ""
                    val kcal = (item.caloriesPer100g * scale).roundToInt()
                    val p = item.proteinPer100g * scale
                    val c = item.carbsPer100g * scale
                    val f = item.fatPer100g * scale
                    sb.appendLine("• **${item.name}**$brand (${grams.toInt()}g): **$kcal kcal** | P: **${String.format("%.1f", p)}g** | C: **${String.format("%.1f", c)}g** | F: **${String.format("%.1f", f)}g**")
                }
                sb.appendLine()
            }

            val ref = localFoodMatch ?: worldwideMatches.first()
            val verdict = when {
                ref.proteinPer100g >= 15.0 -> "✅ **Dietitian Assessment:** High-protein food—great for muscle repair after your 6-day gym sessions."
                (ref.sugarPer100g ?: 0.0) >= 15.0 -> "⚠️ **Dietitian Assessment:** High in simple sugars—keep portions controlled and pair with protein/fiber."
                (ref.fiberPer100g ?: 0.0) >= 5.0 -> "✅ **Dietitian Assessment:** Rich in dietary fiber—supports digestion, steady energy, and satiety."
                else -> "ℹ️ **Dietitian Assessment:** Moderate-energy food—fit the portion into your daily **1,750 kcal / 124g protein** budget."
            }
            sb.appendLine(verdict)
            sb.appendLine()
            sb.appendLine("✨ **Gloria's Practical Suggestions:**")
            when {
                ref.proteinPer100g >= 15.0 -> {
                    sb.appendLine("• **Best Timing:** Include this at your **1:45 PM homemade lunch** or **post-workout evening meal** for steady amino acid delivery.")
                    sb.appendLine("• **Smart Pairing:** Pair with 1 bowl of cucumber/tomato salad and 1–2 rotis or 50g rice for balanced micronutrients and digestion.")
                }
                (ref.sugarPer100g ?: 0.0) >= 15.0 -> {
                    sb.appendLine("• **Portion Control:** Limit to **1 small serving** and avoid eating it alone on an empty stomach to prevent energy crashes.")
                    sb.appendLine("• **Healthier Swap:** Pair with **250 ml low-fat protein milk** or **soaked almonds** to slow sugar absorption.")
                }
                ref.carbsPer100g >= 20.0 -> {
                    sb.appendLine("• **Best Timing:** Have this **60–90 minutes pre-workout** or at your **1:45 PM lunch** when insulin sensitivity and training energy demand are highest.")
                    sb.appendLine("• **Protein Pairing:** Combine with boiled eggs or protein milk so the meal stays satiating.")
                }
                else -> {
                    sb.appendLine("• **Portion Tip:** Keep to **${grams.toInt()}g** and balance the rest of your plate with lean protein and fiber-rich vegetables.")
                    sb.appendLine("• **Daily Fit:** Pairs well with your **3–4 L hydration** and 6-day training schedule.")
                }
            }
            sb.appendLine()
            sb.append("💬 *Would you like me to suggest a higher-protein swap or fit this into your 1:45 PM / evening meal?*")
            return sb.toString().trim()
        }

        // 2. Clinical Dietitian & Fitness Consultation by Topic
        val bmr = (10 * profile.weightKg + 6.25 * profile.heightCm - 5 * profile.age + 5).toInt()
        val tdee = (bmr * 1.55f).toInt()
        val targetProtein = (profile.weightKg * 1.8f).toInt().coerceAtLeast(120)

        return when {
            q.contains("who are you") || q.contains("your name") || (q.contains("hi") && q.length <= 12) || (q.contains("hello") && q.length <= 15) -> {
                "Hi ${profile.name}! I'm **Gloria**, your Certified Dietitian & Fitness Coach.\n\nI have **live worldwide nutrition database access** and know your **6-day gym split & 5-meal daily plan**.\n\n✨ **Suggestions to start:**\n• Ask me nutrition facts for any food (e.g., *“150g paneer”* or *“100g oats”*).\n• Ask for meal swaps, pre/post-workout timing, or vitamin/digestion advice."
            }
            q.contains("bmr") || q.contains("tdee") || q.contains("calorie") && (q.contains("need") || q.contains("daily") || q.contains("my")) -> {
                "📊 **Gloria's Clinical Calorie & Macro Assessment:**\nBased on your stats (**${profile.weightKg} kg, ${profile.heightCm.toInt()} cm, age ${profile.age}**, training **${profile.daysPerWeek} days/week**):\n• **BMR:** ~$bmr kcal/day | **Maintenance (TDEE):** ~$tdee kcal/day\n• **Recommended Protein:** **$targetProtein g/day** (~1.8–2.0 g/kg)\n\n✨ **Gloria's Practical Suggestions:**\n• Stick to your **1,750 kcal / 124g protein** schedule on fat-loss days, and add **+200 kcal** (e.g., 1 banana + 15 almonds) on heavy Leg days if you feel low energy.\n• Keep **3–4 L water** steady so metabolism and recovery stay high.\n\n💬 *Are you aiming to lose fat faster or build more muscle mass right now?*"
            }
            q.contains("pre") && q.contains("workout") || q.contains("post") && q.contains("workout") || q.contains("before gym") || q.contains("after gym") -> {
                "⏱️ **Gloria's Pre & Post-Workout Nutrition Timing:**\n• **Pre-Workout (60–90 min before):** Easily digestible carbs + light protein.\n• **Post-Workout (within 60–90 min after):** Fast protein + carbs to refill muscle glycogen.\n\n✨ **Gloria's Practical Suggestions:**\n• **Before Gym:** Take your **3:30 PM 250 ml low-fat protein milk** + **1 medium banana** or black coffee 45 min before training for stronger lifts.\n• **After Gym:** Your **4 whole-egg boiled omelette + 50g rice** is great—add a pinch of salt and 1 bowl of veggies for electrolytes & recovery.\n\n💬 *What time do you usually hit the gym so I can fine-tune your exact meal gap?*"
            }
            q.contains("snack") || q.contains("hungry") || q.contains("craving") || q.contains("sweet") -> {
                "🍏 **Gloria's Smart Snack & Craving Guide:**\nMid-day cravings usually happen when protein or fiber is spaced too far apart.\n\n✨ **Gloria's Practical Suggestions:**\n• **High-Protein Savory:** Roasted makhana (30g) or sprouted moong chaat with lemon & cucumber.\n• **Sweet Craving Fix:** 1 apple or 100g plain curd with a pinch of cinnamon—kills sugar cravings under 120 kcal.\n• **Hydration Check:** Drink **300 ml water** first; mild dehydration often mimics hunger.\n\n💬 *Which time of day do you feel hungriest?*"
            }
            q.contains("vitamin") || q.contains("deficien") || q.contains("b12") || q.contains("iron") || q.contains("calcium") || q.contains("omega") || q.contains("zinc") || q.contains("magnesium") -> {
                "🩺 **Gloria's Micronutrient & Deficiency Guide:**\n• **Vitamin B12 & D:** Whole eggs and fortified milk support B12; get 15–20 min morning sunlight for Vitamin D3.\n• **Calcium:** Your two **250 ml protein milk** servings cover a strong portion of daily calcium.\n\n✨ **Gloria's Practical Suggestions:**\n• Squeeze **fresh lemon juice** over your 1:45 PM dal/sabzi—Vitamin C boosts plant iron absorption.\n• Add **5 walnuts or 10 soaked almonds** in the morning for Omega-3, magnesium, and joint support.\n\n💬 *Do you feel any fatigue, cramps, or hair fall that you'd like me to check diet solutions for?*"
            }
            q.contains("supplement") || q.contains("creatine") || q.contains("whey") || q.contains("bcaa") -> {
                "💊 **Gloria's Evidence-Based Supplement Advice:**\n• **Creatine Monohydrate (3–5g/day):** Proven safe for strength & muscle fullness.\n• **Whey Protein:** Only a convenience tool if food falls short of **$targetProtein g/day**.\n• **Skip BCAAs:** Eggs and protein milk already supply full essential amino acids.\n\n✨ **Gloria's Practical Suggestions:**\n• If taking **Creatine**, take **3–5g daily** after your workout with your evening meal and keep water at **3.5–4 L/day**.\n• Prioritize whole foods first—you already get **~124g protein** naturally from your 5-meal plan.\n\n💬 *Would you like me to check if you need whey based on your current weight goal?*"
            }
            q.contains("bloat") || q.contains("digest") || q.contains("gas") || q.contains("constipat") || q.contains("fiber") -> {
                "🌿 **Gloria's Digestive Health Advice:**\nHigh-protein diets (eggs + milk) need adequate fiber and hydration to digest smoothly.\n\n✨ **Gloria's Practical Suggestions:**\n• Add **1 full bowl of cucumber/carrot/tomato salad + 1 tsp jeera (cumin) in buttermilk** with your 1:45 PM lunch.\n• Sip your **3–4 L water** evenly throughout the day instead of drinking large amounts right with meals.\n• If milk causes heaviness, swap one 250 ml serving for **homemade curd/chaas** or lactose-free protein milk.\n\n💬 *Does the bloating happen after morning eggs, protein milk, or lunch?*"
            }
            q.contains("cholesterol") || q.contains("yolk") || q.contains("how many egg") -> {
                "🥚 **Gloria's Clinical Note on Whole Eggs:**\nEating **6 boiled eggs in the morning + 4 whole eggs in the evening (10/day)** provides ~60g+ complete protein, choline, and Vitamin D.\n\n✨ **Gloria's Practical Suggestions:**\n• If your lipid profile is normal and you lift 6 days/week, whole eggs are generally well tolerated—keep cooking oils minimal (**≤ 1–2 tsp/day**).\n• For leaner fat loss or lower cholesterol, swap **2–3 evening yolks for egg whites** (saves ~110–165 kcal while keeping all protein).\n\n💬 *Would you like me to adjust your evening omelette to a 2 whole + 3 egg-white mix?*"
            }
            q.contains("squat") || q.contains("lower back") || q.contains("back pain") || q.contains("knee") -> {
                "**Gloria's Squat & Lower Back Guide:**\n• **Brace before descending:** Deep belly breath + tight abs.\n• **Track knees over toes** and keep your spine neutral.\n\n✨ **Gloria's Practical Suggestions:**\n• Warm up 5 minutes with bodyweight squats + hip circles before loading the bar.\n• Always complete your **mandatory quad, hamstring, and hip-flexor stretches** at the end of Legs & Shoulders day.\n• Eat a potassium-rich banana or coconut water if muscle tightness hits.\n\n💬 *Is the discomfort during squats, RDLs, or after the workout?*"
            }
            q.contains("leg") || q.contains("shoulder") || q.contains("chest") || q.contains("tricep") || q.contains("back") || q.contains("bicep") || q.contains("stretch") -> {
                "**Gloria's 6-Day Gym Split Coaching:**\n• **Day 1 & 4 (Legs & Shoulders):** Controlled 2–3s eccentric + strict lateral raises.\n• **Day 2 & 5 (Chest & Triceps):** Retracted scapula + steady elbows on tricep work.\n• **Day 3 & 6 (Back & Biceps):** Pull with elbows + zero swinging on curls.\n\n✨ **Gloria's Practical Suggestions:**\n• Never skip the **mandatory 30–45s stretches** at the end of each day—it speeds up recovery so you can train 6 days/week safely.\n• Have your **4-egg omelette + 50g rice** within 60–90 min post-workout.\n\n💬 *Which workout day are you training today?*"
            }
            q.contains("water") || q.contains("hydrat") || q.contains("drink") -> {
                "💧 **Gloria's Hydration Protocol:**\nYour **3–4 L daily target (3,500 ml)** is spot-on for a 6-day gym split.\n\n✨ **Gloria's Practical Suggestions:**\n• **Morning:** 500 ml warm/plain water right after waking.\n• **Gym Session:** 500–750 ml sipped between sets.\n• **Afternoon–Evening:** Finish the remaining 2 L before 9 PM so sleep isn't interrupted.\n\n💬 *Want me to turn on 2-hour Hydration Reminders in Profile?*"
            }
            q.contains("step") || q.contains("walk") || q.contains("jog") || q.contains("cardio") || q.contains("heart") || q.contains("bpm") -> {
                "❤️ **Gloria's Cardio & Heart Rate Guide:**\n• Aim for **7,000–10,000 daily steps** at a steady walking pace (**≤ 6.0 km/h**).\n\n✨ **Gloria's Practical Suggestions:**\n• Do a **15-minute brisk walk after your 1:45 PM lunch or evening meal**—it improves digestion and blood sugar control without tiring your legs for squats.\n• Stay in the **Fat Burn Zone (60–70% max HR)** for recovery walks.\n\n💬 *Would you like to check your heart rate zone right now from the Home screen?*"
            }
            q.contains("fat loss") || q.contains("cut") || q.contains("lose weight") || q.contains("belly") -> {
                "🔥 **Gloria's Fat Loss Nutrition Plan:**\nFat loss comes from a steady **300–400 kcal deficit** while keeping protein high (**$targetProtein g/day**) so you lose fat, not muscle.\n\n✨ **Gloria's Practical Suggestions:**\n• Keep your **6 morning eggs, two 250 ml protein milks, and 1:45 PM homemade lunch** consistent, and keep lunch oil/ghee to **1–2 tsp**.\n• Hit **8,000+ daily steps** and **3.5 L water** daily.\n• Weigh yourself once a week (morning, empty stomach) to track true progress.\n\n💬 *Should I suggest a lower-calorie swap for your lunch or evening meal?*"
            }
            q.contains("muscle") || q.contains("gain") || q.contains("bulk") || q.contains("strength") -> {
                "💪 **Gloria's Muscle Gain Nutrition & Training:**\nBuilding lean muscle requires **$targetProtein g+ protein/day**, progressive overload, and 7–8 hours of sleep.\n\n✨ **Gloria's Practical Suggestions:**\n• Increase your evening rice from **50g to 80–100g** on heavy Leg & Back days if your weight isn't going up.\n• Add **10 soaked almonds or 1 tbsp peanut butter** if you need extra healthy calories.\n• Add 1–2 reps or 1.25–2.5 kg each week on compound lifts.\n\n💬 *Are you trying to lean-bulk slowly or stay at maintenance weight?*"
            }
            else -> {
                "🥗 **Gloria (Certified Dietitian) on “$question”:**\nFor your **${profile.fitnessGoal.displayName}** goal (**${profile.weightKg} kg**, **${profile.daysPerWeek}-day gym split**), consistency across nutrition, hydration, and recovery drives 80% of results.\n\n✨ **Gloria's Practical Suggestions:**\n• Keep protein at **$targetProtein g/day** across your 5 daily meals (eggs, low-fat protein milk, homemade lunch, omelette + rice) and **3–4 L water**.\n• Add **1 bowl of fresh salad/vegetables** to your 1:45 PM lunch for fiber, vitamins, and gut health.\n• For exact **worldwide nutrition facts** on any food or brand, ask e.g. *“nutrition in 100g paneer”* or *“calories in 50g oats”*.\n\n💬 *Tell me a bit more about your goal with this—do you want a meal swap, portion size, or workout adjustment?*"
            }
        }
    }
}
