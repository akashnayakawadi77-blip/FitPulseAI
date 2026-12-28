package com.fitpulse.ai.data.model

import kotlinx.serialization.Serializable

@Serializable
enum class FitnessGoal(val displayName: String, val description: String) {
    MUSCLE_BUILD("Build Muscle", "Hypertrophy focus, progressive overload, high protein"),
    FAT_LOSS("Fat Loss", "High calorie burn, moderate weights, caloric deficit"),
    STRENGTH("Pure Strength", "Heavy compound lifts (1-5 reps), longer rest periods"),
    ENDURANCE("Endurance & Tone", "Circuit training, higher reps (15-20), short rest")
}

@Serializable
enum class FitnessLevel(val displayName: String) {
    BEGINNER("Beginner (0-1 year)"),
    INTERMEDIATE("Intermediate (1-3 years)"),
    ADVANCED("Advanced (3+ years)")
}

@Serializable
enum class WorkoutEnvironment(val displayName: String) {
    FULL_GYM("Full Commercial Gym"),
    DUMBBELLS_HOME("Home (Dumbbells Only)"),
    BODYWEIGHT("Home (Bodyweight & Calisthenics)")
}

@Serializable
data class UserProfile(
    val name: String = "Fitness Warrior",
    val age: Int = 25,
    val weightKg: Float = 75.0f,
    val heightCm: Float = 178.0f,
    val fitnessGoal: FitnessGoal = FitnessGoal.MUSCLE_BUILD,
    val fitnessLevel: FitnessLevel = FitnessLevel.INTERMEDIATE,
    val workoutEnvironment: WorkoutEnvironment = WorkoutEnvironment.FULL_GYM,
    val daysPerWeek: Int = 6,
    val geminiApiKey: String = "",
    val onboardingCompleted: Boolean = false,
    val profilePhotoPath: String = "",
    val gymStartDateMillis: Long = 1796063400000L // Dec 1, 2026 00:00:00 IST
)

@Serializable
data class DailyStepRecord(
    val dateKey: String,
    val steps: Int,
    val caloriesBurned: Int = 0,
    val distanceKm: Float = 0f
)

@Serializable
data class TransformationPhotos(
    val beforePhotoPath: String = "",
    val beforeDate: String = "",
    val beforeWeightKg: Float = 0f,
    val afterPhotoPath: String = "",
    val afterDate: String = "",
    val afterWeightKg: Float = 0f
)

@Serializable
data class MealScanResult(
    val name: String,
    val calories: Int,
    val proteinGrams: Int,
    val carbsGrams: Int,
    val fatGrams: Int,
    val servingDesc: String = "1 plate",
    val note: String = "",
    val usedGeminiVision: Boolean = false
)

@Serializable
data class FullBackupData(
    val userProfile: UserProfile,
    val workoutDays: List<WorkoutDay>,
    val weightLogs: List<WeightLogEntry>,
    val workoutSessions: List<WorkoutSession>,
    val reminderSettings: ReminderSettings
)

@Serializable
data class LoggedFoodItem(
    val id: String,
    val name: String,
    val mealType: String,
    val calories: Int,
    val proteinGrams: Int,
    val carbsGrams: Int,
    val fatGrams: Int,
    val servingDesc: String = "1 serving",
    val timestamp: Long = System.currentTimeMillis(),
    val dateKey: String = ""
)

@Serializable
data class FoodCatalogItem(
    val id: String,
    val name: String,
    val category: String,
    val servingDesc: String,
    val calories: Int,
    val proteinGrams: Int,
    val carbsGrams: Int,
    val fatGrams: Int
)

@Serializable
data class ReminderSettings(
    val workoutReminderEnabled: Boolean = true,
    val workoutReminderHour: Int = 6,
    val workoutReminderMinute: Int = 0,
    val waterReminderEnabled: Boolean = false,
    val dailySummaryEnabled: Boolean = true,
    val dailySummaryHour: Int = 20,
    val dailySummaryMinute: Int = 0
)

@Serializable
data class Exercise(
    val id: String,
    val name: String,
    val targetMuscle: String,
    val sets: Int,
    val reps: String,
    val restSeconds: Int = 60,
    val weightKg: Float = 20.0f,
    val coachingTip: String,
    val isCompleted: Boolean = false
)

@Serializable
data class WorkoutDay(
    val id: String,
    val dayTitle: String,
    val focusArea: String,
    val exercises: List<Exercise>
)

@Serializable
data class MealPlanItem(
    val title: String,
    val mealType: String,
    val calories: Int,
    val proteinGrams: Int,
    val carbsGrams: Int,
    val fatGrams: Int,
    val suggestion: String
)

@Serializable
data class NutritionPlan(
    val dailyCalories: Int,
    val proteinTargetGrams: Int,
    val carbsTargetGrams: Int,
    val fatTargetGrams: Int,
    val waterTargetMl: Int = 3000,
    val currentWaterMl: Int = 1250,
    val meals: List<MealPlanItem>
)

@Serializable
data class WeightLogEntry(
    val timestamp: Long,
    val dateDisplay: String,
    val weightKg: Float
)

@Serializable
data class DailyFitnessScore(
    val score: Int = 78,
    val maxScore: Int = 100,
    val status: String = "Good Progress",
    val readiness: String = "Optimal Readiness",
    val recoveryContribution: Int = 84,
    val consistencyContribution: Int = 75
)

@Serializable
data class DailyTargets(
    val targetCalories: Int = 2200,
    val loggedCalories: Int = 1850,
    val targetProteinGrams: Int = 140,
    val loggedProteinGrams: Int = 95,
    val targetWaterLiters: Float = 2.5f,
    val loggedWaterLiters: Float = 1.8f,
    val targetSteps: Int = 10000,
    val loggedSteps: Int = 6200,
    val stepCaloriesBurned: Int = 0,
    val stepDistanceKm: Float = 0f
)

@Serializable
enum class CardioActivityType(val displayName: String, val metValue: Float) {
    WALKING("Walking", 3.5f),
    JOGGING("Jogging", 7.0f),
    RESTING("Resting", 1.2f)
}

@Serializable
data class HeartRateLogEntry(
    val id: String,
    val bpm: Int,
    val activityType: CardioActivityType = CardioActivityType.WALKING,
    val zoneLabel: String = "Fat Burn",
    val stepsDuringSession: Int = 0,
    val caloriesBurned: Int = 0,
    val durationSeconds: Int = 0,
    val timestamp: Long = System.currentTimeMillis(),
    val dateDisplay: String = "",
    val hrvMs: Int = 0,
    val recoveryStatus: String = ""
)

@Serializable
data class BmiReport(
    val bmi: Float,
    val indianCategory: String,
    val idealMinKg: Float,
    val idealMaxKg: Float
)

@Serializable
data class WorkoutSession(
    val id: String,
    val planId: String,
    val title: String,
    val startTimeMillis: Long,
    val endTimeMillis: Long = 0,
    val totalVolumeKg: Float = 0f,
    val completedExercisesCount: Int = 0,
    val totalExercisesCount: Int = 0,
    val perceivedExertionRpe: Int = 7, // 1-10
    val userNotes: String = ""
)

@Serializable
data class AiChatMessage(
    val id: String,
    val isUser: Boolean,
    val message: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Serializable
enum class MuscleGroup(val displayName: String, val category: String) {
    CHEST("Chest", "Upper"),
    BACK("Back & Lats", "Upper"),
    SHOULDERS("Shoulders", "Upper"),
    BICEPS("Biceps", "Arms"),
    TRICEPS("Triceps", "Arms"),
    QUADS("Quads", "Legs"),
    HAMSTRINGS("Hamstrings", "Legs"),
    GLUTES("Glutes", "Legs"),
    CALVES("Calves", "Legs"),
    CORE("Abs & Core", "Core");

    companion object {
        fun fromTargetMuscle(target: String): MuscleGroup {
            val t = target.lowercase()
            return when {
                t.contains("hamstring") || t.contains("rdl") -> HAMSTRINGS
                t.contains("calf") || t.contains("calves") -> CALVES
                t.contains("glute") && !t.contains("quad") && !t.contains("leg") -> GLUTES
                t.contains("quad") || t.contains("leg") || t.contains("squat") || t.contains("lunge") || t.contains("thigh") -> QUADS
                t.contains("shoulder") || t.contains("delt") || t.contains("overhead") || t.contains("lateral") -> SHOULDERS
                t.contains("chest") || t.contains("pec") || t.contains("bench") || t.contains("fly") -> CHEST
                t.contains("tricep") || t.contains("pushdown") || t.contains("skullcrush") -> TRICEPS
                t.contains("back") || t.contains("lat") || t.contains("row") || t.contains("pulldown") || t.contains("posterior") -> BACK
                t.contains("bicep") || t.contains("brachialis") || t.contains("forearm") || t.contains("curl") -> BICEPS
                t.contains("core") || t.contains("ab") || t.contains("oblique") || t.contains("plank") || t.contains("mobility") || t.contains("stretch") -> CORE
                else -> CORE
            }
        }
    }
}

@Serializable
data class MuscleRecoveryState(
    val muscle: MuscleGroup,
    val freshnessPercent: Int, // 0 to 100
    val hoursSinceTrained: Int,
    val statusLabel: String = when {
        freshnessPercent >= 80 -> "Fresh (Peak)"
        freshnessPercent >= 50 -> "Recovering"
        else -> "Fatigued"
    }
)
