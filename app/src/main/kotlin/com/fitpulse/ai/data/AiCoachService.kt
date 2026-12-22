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
        if (profile.geminiApiKey.isNotBlank()) {
            try {
                val prompt = """
                    You are Gloria, a warm, knowledgeable, certified Personal Fitness Coach and Sports Nutritionist.
                    User profile:
                    - Name: ${profile.name}, Age: ${profile.age}, Weight: ${profile.weightKg}kg, Height: ${profile.heightCm}cm
                    - Primary Goal: ${profile.fitnessGoal.displayName}
                    - Fitness Level: ${profile.fitnessLevel.displayName}
                    - Schedule: ${profile.daysPerWeek} days/week (${profile.workoutEnvironment.displayName})
                    
                    User question: "$question"
                    
                    Answer the exact question directly in 2-3 clear, practical paragraphs with bullet points. Be specific and encouraging.
                """.trimIndent()

                val responseJson = callGeminiApi(profile.geminiApiKey, prompt)
                val text = extractTextFromGeminiResponse(responseJson)
                if (!text.isNullOrBlank()) return@withContext text
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // Question-aware smart offline coach response from Gloria
        generateSmartAdvice(question, profile)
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
            Exercise("ex_leg_press", "Leg Press", "Legs", 3, "10-12", restSec, 100f, "Keep feet shoulder-width, avoid locking knees at the top."),
            Exercise("ex_rdl", "Romanian Deadlift (RDL)", "Hamstrings", 3, repRange, restSec, 45f, "Hinge at hips, feel a deep hamstring stretch."),
            Exercise("ex_calf_raise", "Standing Calf Raises", "Calves", 4, "15", 30, 40f, "Pause 2 seconds at the bottom stretch and top squeeze."),
            Exercise("ex_ohp", "Standing Overhead Press", "Shoulders", 4, repRange, restSec, 30f, "Brace your core and press straight overhead."),
            Exercise("ex_lat_raise", "Dumbbell Lateral Raises", "Side Delts", 4, "12-15", 45, 8f, "Lead with elbows, pause briefly at shoulder height."),
            Exercise("ex_stretch_ls", "Mandatory Stretching (Quads, Hamstrings, Shoulders)", "Mobility & Recovery", 2, "30-45s", 15, 0f, "Hold quad, hamstring, calf, and cross-body shoulder stretches slowly.")
        )

        val chestTricepsExercises = listOf(
            Exercise("ex_bench", "Barbell Bench Press", "Chest", 4, repRange, restSec, 50f, "Keep shoulder blades retracted and elbows at 45 degrees."),
            Exercise("ex_incline_db", "Incline Dumbbell Press", "Upper Chest", 3, repRange, restSec, 18f, "Angle bench to 30 degrees and control the lowering phase."),
            Exercise("ex_chest_fly", "Cable Chest Flys", "Chest", 3, "12-15", 45, 12f, "Squeeze inner chest smoothly without swinging."),
            Exercise("ex_tricep_push", "Cable Tricep Pushdown", "Triceps", 3, "10-12", 45, 20f, "Keep elbows pinned to your ribs throughout."),
            Exercise("ex_skull_crush", "EZ Bar Skullcrushers", "Triceps", 3, "10-12", 45, 18f, "Lower bar to forehead level with upper arms steady."),
            Exercise("ex_stretch_ct", "Mandatory Stretching (Chest Doorway & Overhead Tricep)", "Mobility & Recovery", 2, "30-45s", 15, 0f, "Stretch pecs and triceps gently to prevent tightness.")
        )

        val backBicepsExercises = listOf(
            Exercise("ex_lat_pulldown", "Lat Pulldown (Wide Grip)", "Lats", 4, repRange, restSec, 45f, "Pull bar down to upper chest, drive elbows down."),
            Exercise("ex_seated_row", "Seated Cable Row", "Mid Back", 3, repRange, restSec, 40f, "Squeeze your shoulder blades together at full contraction."),
            Exercise("ex_db_row", "Single-Arm Dumbbell Row", "Back", 3, repRange, restSec, 20f, "Pull elbow toward your hip, keep torso flat."),
            Exercise("ex_face_pull", "Rope Face Pulls", "Rear Delts / Posture", 3, "15", 45, 15f, "Pull rope towards eye level and rotate hands outward."),
            Exercise("ex_bicep_curl", "Incline Dumbbell Bicep Curls", "Biceps", 3, "10-12", 45, 10f, "Full elbow extension at the bottom for maximum stretch."),
            Exercise("ex_hammer_curl", "Dumbbell Hammer Curls", "Biceps & Forearms", 3, "10-12", 45, 12f, "Keep palms neutral and control the descent."),
            Exercise("ex_stretch_bb", "Mandatory Stretching (Lats Hang, Upper Back & Bicep)", "Mobility & Recovery", 2, "30-45s", 15, 0f, "Dead hang / child's pose for lats and wall stretch for biceps.")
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

    private fun generateSmartAdvice(question: String, profile: UserProfile): String {
        val q = question.lowercase().trim()
        val proteinTarget = (profile.weightKg * 1.8f).toInt().coerceAtLeast(120)
        return when {
            q.contains("who are you") || q.contains("your name") || q.contains("hi") && q.length <= 12 || q.contains("hello") && q.length <= 15 -> {
                "Hi ${profile.name}! I'm **Gloria**, your personal AI Fitness & Nutrition Coach.\n\nAsk me anything about your 6-day gym split (Legs & Shoulders, Chest & Triceps, Back & Biceps), form & stretching, eggs & protein milk diet, steps, or heart rate!"
            }
            q.contains("squat") || q.contains("lower back") || q.contains("back pain") || q.contains("knee") -> {
                "**Gloria's Squat & Lower Back Guide:**\n• **Brace before descending:** Take a deep breath into your belly (not chest) and tighten your abs like bracing for a punch.\n• **Track knees over toes:** Push your knees slightly outward so they align with your 2nd/3rd toe.\n• **Neutral spine:** Keep your chest proud and avoid rounding your lower back at the bottom ('butt wink').\n• **Finish with stretching:** Never skip your hip-flexor, hamstring, and quad stretches after Legs & Shoulders day!"
            }
            q.contains("leg") || q.contains("quad") || q.contains("hamstring") || q.contains("calf") || q.contains("calves") -> {
                "**Gloria's Leg Day Tips (Day 1 & Day 4):**\n• Warm up with 5 minutes of brisk walking + bodyweight squats before loading the barbell.\n• Control the lowering (eccentric) phase for 2–3 seconds on Squats, Leg Press, and RDLs.\n• For calves, pause 2 seconds at the bottom stretch so the Achilles doesn't bounce the weight.\n• Always complete your mandatory quad, hamstring, and calf stretches at the end."
            }
            q.contains("shoulder") || q.contains("delt") || q.contains("lateral") || q.contains("overhead") -> {
                "**Gloria's Shoulder Tips:**\n• On **Overhead Press**, squeeze your glutes and abs so your lower back doesn't arch.\n• On **Lateral Raises**, use a lighter weight with strict control—lead with your elbows and stop at shoulder height.\n• Cross-body shoulder stretches after your session keep your rotator cuff healthy."
            }
            q.contains("chest") || q.contains("bench") || q.contains("tricep") -> {
                "**Gloria's Chest & Triceps Tips (Day 2 & Day 5):**\n• **Bench & Incline Press:** Pull your shoulder blades back and down into the bench and keep elbows tucked ~45°.\n• **Cable Flys:** Keep a slight bend in your elbows and squeeze your inner chest at the center.\n• **Triceps:** Keep your upper arms locked in place on pushdowns and skullcrushers, then finish with overhead tricep & chest doorway stretches."
            }
            q.contains("back") || q.contains("lat") || q.contains("bicep") || q.contains("row") || q.contains("pull") -> {
                "**Gloria's Back & Biceps Tips (Day 3 & Day 6):**\n• Think of your hands as **hooks** and pull with your elbows on Lat Pulldowns and Rows.\n• Pause for 1 second at peak contraction when squeezing your shoulder blades together.\n• On **Bicep Curls**, keep your elbows pinned to your sides—no swinging—and finish with a dead hang / bicep wall stretch."
            }
            q.contains("stretch") || q.contains("mobility") || q.contains("warm") || q.contains("flexibility") -> {
                "**Gloria's Mandatory Stretching Routine:**\n• Hold each stretch for **30–45 seconds** without bouncing while breathing slowly.\n• **Legs & Shoulders:** Standing quad stretch, seated hamstring stretch, calf wall stretch, and cross-body shoulder stretch.\n• **Chest & Triceps:** Doorway pec stretch + overhead tricep stretch.\n• **Back & Biceps:** Dead hang or child's pose for lats + palms-away wall stretch for biceps."
            }
            q.contains("egg") || q.contains("milk") || q.contains("rice") || q.contains("protein") || q.contains("diet") || q.contains("meal") || q.contains("eat") || q.contains("food") || q.contains("nutrition") -> {
                "**Gloria's Nutrition Breakdown:**\nYour current daily schedule gives you roughly **1,750 kcal & ~124g protein** from:\n• **Morning (by 9 AM):** 6 boiled eggs (~36g protein)\n• **11:30 AM & 3:30 PM:** Two 250 ml servings of low-fat protein milk (~36g protein total)\n• **1:45 PM:** Homemade lunch (~24g protein)\n• **Evening:** 4-egg boiled omelette + 50g rice (~28g protein)\n\nTarget **${proteinTarget}g protein/day** if you want extra muscle recovery—adding a scoop of curd/paneer or 50g extra dal at lunch easily bridges any gap."
            }
            q.contains("water") || q.contains("hydrat") || q.contains("drink") -> {
                "**Gloria's Hydration Guide:**\n• Your **3–4 L daily target (3,500 ml)** is ideal for a 6-day gym split.\n• Drink 500 ml right after waking up, 500–750 ml during your gym session, and sip steadily through the afternoon."
            }
            q.contains("step") || q.contains("walk") || q.contains("jog") || q.contains("cardio") || q.contains("heart") || q.contains("bpm") -> {
                "**Gloria's Cardio & Heart Rate Guide:**\n• Aim for **7,000–10,000 daily steps** at a comfortable pace (≤ 6 km/h) for fat burn and active recovery.\n• **Heart Rate Zones:** Fat Burn is roughly **60–70% of max HR** (`220 - age`), while Cardio is **70–85%**."
            }
            q.contains("fat loss") || q.contains("cut") || q.contains("lose weight") || q.contains("belly") -> {
                "**Gloria's Fat Loss Protocol:**\n• Stay consistent with your **6-day lifting split** to keep muscle while burning fat.\n• Keep protein high (**120–140g/day**) from your eggs, protein milk, and homemade meals.\n• Hit **8,000+ daily steps** and **3–4 L water**—fat loss comes from steady daily habits, not crash dieting."
            }
            q.contains("muscle") || q.contains("gain") || q.contains("bulk") || q.contains("strength") || q.contains("weight") -> {
                "**Gloria's Muscle & Strength Tips:**\n• Focus on **progressive overload**: once you hit the top of your rep range cleanly on all sets, increase weight by 1.25–2.5 kg next session.\n• Eat your post-gym **4-egg omelette + rice** within 1–2 hours of training and aim for **7–8 hours of sleep**."
            }
            q.contains("sore") || q.contains("recovery") || q.contains("rest") || q.contains("sleep") || q.contains("tired") -> {
                "**Gloria's Recovery Advice:**\n• Muscle grows during rest, not during the workout—aim for **7–8 hours of sleep** nightly.\n• Keep drinking **3–4 L water** and don't skip your mandatory post-workout stretches to reduce soreness (DOMS)."
            }
            else -> {
                "**Gloria's Coaching Note on “$question”:**\n• For your **6-day gym split** and **${profile.fitnessGoal.displayName}** goal, focus on clean form, controlled reps (2s down, 1s up), and completing your mandatory stretches after every session.\n• Keep hitting your **5 daily meals** (6 eggs, protein milk, homemade lunch, omelette + rice) and **3–4 L water**.\n\n*Tip: Tap the Key icon at the top right to add a free Gemini API key if you also want live cloud AI answers for any custom topic!*"
            }
        }
    }
}
