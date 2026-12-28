package com.fitpulse.ai.data

import android.content.Context
import com.fitpulse.ai.data.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.roundToInt

class FitnessRepository(private val context: Context? = null) {

    private val db: LocalDatabase? = context?.let { LocalDatabase(it.applicationContext) }
    private val coachService = AiCoachService()

    private val _userProfile = MutableStateFlow(UserProfile())
    val userProfile: StateFlow<UserProfile> = _userProfile.asStateFlow()

    private val _workoutDays = MutableStateFlow<List<WorkoutDay>>(emptyList())
    val workoutDays: StateFlow<List<WorkoutDay>> = _workoutDays.asStateFlow()

    private val _selectedDayIndex = MutableStateFlow(0)
    val selectedDayIndex: StateFlow<Int> = _selectedDayIndex.asStateFlow()

    private val _nutritionPlan = MutableStateFlow<NutritionPlan?>(null)
    val nutritionPlan: StateFlow<NutritionPlan?> = _nutritionPlan.asStateFlow()

    private val _loggedFoods = MutableStateFlow<List<LoggedFoodItem>>(emptyList())
    val loggedFoods: StateFlow<List<LoggedFoodItem>> = _loggedFoods.asStateFlow()

    private val _weightLogs = MutableStateFlow<List<WeightLogEntry>>(emptyList())
    val weightLogs: StateFlow<List<WeightLogEntry>> = _weightLogs.asStateFlow()

    private val _muscleRecoveries = MutableStateFlow<Map<MuscleGroup, MuscleRecoveryState>>(emptyMap())
    val muscleRecoveries: StateFlow<Map<MuscleGroup, MuscleRecoveryState>> = _muscleRecoveries.asStateFlow()

    private val _dailyScore = MutableStateFlow(DailyFitnessScore())
    val dailyScore: StateFlow<DailyFitnessScore> = _dailyScore.asStateFlow()

    private val _dailyTargets = MutableStateFlow(DailyTargets())
    val dailyTargets: StateFlow<DailyTargets> = _dailyTargets.asStateFlow()

    private val _dailySteps = MutableStateFlow(0)
    val dailySteps: StateFlow<Int> = _dailySteps.asStateFlow()

    private val _workoutSessions = MutableStateFlow<List<WorkoutSession>>(emptyList())
    val workoutSessions: StateFlow<List<WorkoutSession>> = _workoutSessions.asStateFlow()

    private val _chatMessages = MutableStateFlow<List<AiChatMessage>>(emptyList())
    val chatMessages: StateFlow<List<AiChatMessage>> = _chatMessages.asStateFlow()

    private val _reminderSettings = MutableStateFlow(ReminderSettings())
    val reminderSettings: StateFlow<ReminderSettings> = _reminderSettings.asStateFlow()

    private val _transformationPhotos = MutableStateFlow(TransformationPhotos())
    val transformationPhotos: StateFlow<TransformationPhotos> = _transformationPhotos.asStateFlow()

    private val _heartRateLogs = MutableStateFlow<List<HeartRateLogEntry>>(emptyList())
    val heartRateLogs: StateFlow<List<HeartRateLogEntry>> = _heartRateLogs.asStateFlow()

    private val _dailyStepHistory = MutableStateFlow<List<DailyStepRecord>>(emptyList())
    val dailyStepHistory: StateFlow<List<DailyStepRecord>> = _dailyStepHistory.asStateFlow()

    private val _stepTrackingEnabled = MutableStateFlow(true)
    val stepTrackingEnabled: StateFlow<Boolean> = _stepTrackingEnabled.asStateFlow()

    private val _stepAutoPaused = MutableStateFlow(false)
    val stepAutoPaused: StateFlow<Boolean> = _stepAutoPaused.asStateFlow()

    private val _currentSpeedKmh = MutableStateFlow(0f)
    val currentSpeedKmh: StateFlow<Float> = _currentSpeedKmh.asStateFlow()

    private var lastStepsDateKey: String = LocalDatabase.todayDateKey()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    init {
        loadOrInitialize()
    }

    private fun loadOrInitialize() {
        val today = LocalDatabase.todayDateKey()
        val savedProfile = db?.loadUserProfile()
        var profile = savedProfile ?: UserProfile()
        if (db != null && !db.hasFlag("v342_gym_start_dec1_applied")) {
            profile = profile.copy(gymStartDateMillis = defaultGymStartMillis())
            db.saveUserProfile(profile)
            db.setFlag("v342_gym_start_dec1_applied")
        }
        _userProfile.value = profile

        val savedDays = db?.loadWorkoutDays()
        val savedNutrition = db?.loadNutritionPlan()
        if (savedDays != null && savedNutrition != null && db.hasFlag("v300_plan_applied")) {
            _workoutDays.value = savedDays
            _nutritionPlan.value = savedNutrition
            if (!db.hasFlag("v350_exercise_targets_applied")) {
                val refreshedDays = coachService.generateSmartFallbackPlan(profile).first
                _workoutDays.value = refreshedDays
                db.saveWorkoutDays(refreshedDays)
                db.setFlag("v350_exercise_targets_applied")
            }
        } else {
            val updatedProfile = profile.copy(daysPerWeek = 6)
            _userProfile.value = updatedProfile
            db?.saveUserProfile(updatedProfile)
            val initialPlan = coachService.generateSmartFallbackPlan(updatedProfile)
            _workoutDays.value = initialPlan.first
            val preservedWater = savedNutrition?.currentWaterMl ?: 0
            _nutritionPlan.value = initialPlan.second.copy(currentWaterMl = preservedWater)
            db?.saveWorkoutDays(_workoutDays.value)
            _nutritionPlan.value?.let { db?.saveNutritionPlan(it) }
            db?.setFlag("v300_plan_applied")
        }

        val lastDateBeforeToday = db?.loadLastActiveDate()
        val istDayIndex = getIndianCalendarDayIndex(_workoutDays.value.size)
        if (db != null && (!db.hasFlag("v340_ist_calendar_applied") || (lastDateBeforeToday != null && lastDateBeforeToday != today))) {
            _selectedDayIndex.value = istDayIndex
            db.saveSelectedDayIndex(istDayIndex)
            db.setFlag("v340_ist_calendar_applied")
        } else {
            _selectedDayIndex.value = (db?.loadSelectedDayIndex() ?: istDayIndex)
                .coerceIn(0, (_workoutDays.value.size - 1).coerceAtLeast(0))
        }

        val savedWeights = db?.loadWeightLogs().orEmpty()
        if (savedWeights.isNotEmpty()) {
            _weightLogs.value = savedWeights
        } else {
            val dateFormat = SimpleDateFormat("MMM dd", Locale.getDefault())
            val now = System.currentTimeMillis()
            val entry = WeightLogEntry(now, dateFormat.format(Date(now)), profile.weightKg)
            _weightLogs.value = listOf(entry)
            db?.insertWeightLog(entry)
        }

        val savedRecoveries = db?.loadMuscleRecoveries()
        if (savedRecoveries != null && savedRecoveries.isNotEmpty()) {
            _muscleRecoveries.value = savedRecoveries
        } else {
            val defaults = defaultRecoveries()
            _muscleRecoveries.value = defaults
            db?.saveMuscleRecoveries(defaults)
        }

        val savedMessages = db?.loadChatMessages()
        if (savedMessages != null && savedMessages.isNotEmpty()) {
            _chatMessages.value = savedMessages
        } else {
            val welcome = listOf(
                AiChatMessage(
                    id = "welcome_msg",
                    isUser = false,
                    message = "👋 Hi ${profile.name}! I'm Gloria, your personal AI Fitness Coach. Ask me anything about your 6-day gym split, stretching, eggs & protein milk diet, steps, or heart rate!"
                )
            )
            _chatMessages.value = welcome
            db?.saveChatMessages(welcome)
        }

        _workoutSessions.value = db?.loadWorkoutSessions().orEmpty()
        _loggedFoods.value = db?.loadLoggedFoodsForDate(today).orEmpty()
        val loadedReminders = db?.loadReminderSettings() ?: ReminderSettings()
        if (db != null && !db.hasFlag("v340_morning_notif_applied")) {
            val shifted = loadedReminders.copy(workoutReminderHour = 6, workoutReminderMinute = 0)
            _reminderSettings.value = shifted
            db.saveReminderSettings(shifted)
            db.setFlag("v340_morning_notif_applied")
        } else {
            _reminderSettings.value = loadedReminders
        }
        _transformationPhotos.value = db?.loadTransformationPhotos() ?: TransformationPhotos()
        _heartRateLogs.value = db?.loadHeartRateLogs().orEmpty()
        if (db != null && !db.hasFlag("step_reset_v281_done")) {
            context?.let { StepCounterManager.resetAllStepData(it) } ?: db.clearAllStepData()
            db.setFlag("step_reset_v281_done")
        }
        if (db != null && !db.hasFlag("v341_today_step_reset_done")) {
            context?.let { StepCounterManager.resetTodayStepsOnly(it) } ?: db.clearTodayStepsOnly(today)
            db.setFlag("v341_today_step_reset_done")
        }
        _dailyStepHistory.value = db?.loadDailyStepHistory().orEmpty()

        // Handle daily rollover for water & steps
        val lastDate = db?.loadLastActiveDate()
        if (lastDate != null && lastDate != today) {
            _nutritionPlan.update { it?.copy(currentWaterMl = 0) }
            _nutritionPlan.value?.let { db?.saveNutritionPlan(it) }
            _dailySteps.value = 0
            db?.saveDailySteps(today, 0)
        } else {
            _dailySteps.value = db?.loadDailySteps(today) ?: 0
        }
        db?.saveLastActiveDate(today)

        recalculateMetrics()
    }

    private fun defaultRecoveries(): Map<MuscleGroup, MuscleRecoveryState> = mapOf(
        MuscleGroup.CHEST to MuscleRecoveryState(MuscleGroup.CHEST, 95, 48),
        MuscleGroup.BACK to MuscleRecoveryState(MuscleGroup.BACK, 90, 48),
        MuscleGroup.SHOULDERS to MuscleRecoveryState(MuscleGroup.SHOULDERS, 92, 48),
        MuscleGroup.BICEPS to MuscleRecoveryState(MuscleGroup.BICEPS, 100, 72),
        MuscleGroup.TRICEPS to MuscleRecoveryState(MuscleGroup.TRICEPS, 95, 48),
        MuscleGroup.QUADS to MuscleRecoveryState(MuscleGroup.QUADS, 85, 36),
        MuscleGroup.HAMSTRINGS to MuscleRecoveryState(MuscleGroup.HAMSTRINGS, 88, 36),
        MuscleGroup.GLUTES to MuscleRecoveryState(MuscleGroup.GLUTES, 90, 36),
        MuscleGroup.CALVES to MuscleRecoveryState(MuscleGroup.CALVES, 100, 72),
        MuscleGroup.CORE to MuscleRecoveryState(MuscleGroup.CORE, 95, 36)
    )

    private fun recalculateMetrics() {
        val plan = _nutritionPlan.value
        val foods = _loggedFoods.value
        val totalCals = foods.sumOf { it.calories }
        val totalProtein = foods.sumOf { it.proteinGrams }
        val waterLiters = (plan?.currentWaterMl ?: 0) / 1000f
        val targetWaterLiters = (plan?.waterTargetMl ?: 3000) / 1000f
        val steps = _dailySteps.value
        val stepTarget = 10000
        val profile = _userProfile.value
        val strideMeters = ((profile.heightCm * 0.415f) / 100f).coerceIn(0.55f, 0.95f)
        val stepDistanceKm = (steps * strideMeters) / 1000f
        val stepCaloriesBurned = (stepDistanceKm * profile.weightKg * 0.72f).roundToInt()

        _dailyTargets.value = DailyTargets(
            targetCalories = plan?.dailyCalories ?: 2200,
            loggedCalories = totalCals,
            targetProteinGrams = plan?.proteinTargetGrams ?: 140,
            loggedProteinGrams = totalProtein,
            targetWaterLiters = targetWaterLiters,
            loggedWaterLiters = waterLiters,
            targetSteps = stepTarget,
            loggedSteps = steps,
            stepCaloriesBurned = stepCaloriesBurned,
            stepDistanceKm = stepDistanceKm
        )

        val recoveries = _muscleRecoveries.value.values
        val avgRecovery = if (recoveries.isNotEmpty()) {
            recoveries.map { it.freshnessPercent }.average().roundToInt()
        } else 90

        val sessionsThisWeek = countSessionsThisWeek()
        val targetDays = _userProfile.value.daysPerWeek.coerceAtLeast(1)
        val currentDay = _workoutDays.value.getOrNull(_selectedDayIndex.value)
        val todayCompletionRatio = if (currentDay != null && currentDay.exercises.isNotEmpty()) {
            currentDay.exercises.count { it.isCompleted }.toFloat() / currentDay.exercises.size
        } else 0f

        val consistencyPct = (((sessionsThisWeek.toFloat() / targetDays) * 80f) + (todayCompletionRatio * 20f))
            .roundToInt()
            .coerceIn(20, 100)

        val waterScore = if (targetWaterLiters > 0f) (waterLiters / targetWaterLiters).coerceIn(0f, 1f) * 100f else 0f
        val calTarget = (plan?.dailyCalories ?: 2200).toFloat()
        val nutritionScore = if (totalCals > 0) (totalCals / calTarget).coerceIn(0f, 1f) * 100f else 40f

        val overall = ((avgRecovery * 0.35f) + (consistencyPct * 0.35f) + (waterScore * 0.15f) + (nutritionScore * 0.15f))
            .roundToInt()
            .coerceIn(10, 100)

        val status = when {
            overall >= 85 -> "Peak Condition"
            overall >= 70 -> "Good Progress"
            overall >= 50 -> "Building Momentum"
            else -> "Time to Recharge"
        }
        val readiness = when {
            avgRecovery >= 80 -> "Optimal Readiness"
            avgRecovery >= 55 -> "Moderate Readiness"
            else -> "Recovery Focus"
        }

        _dailyScore.value = DailyFitnessScore(
            score = overall,
            maxScore = 100,
            status = status,
            readiness = readiness,
            recoveryContribution = avgRecovery,
            consistencyContribution = consistencyPct
        )
    }

    fun countSessionsThisWeek(): Int {
        val cal = Calendar.getInstance().apply {
            firstDayOfWeek = Calendar.MONDAY
            set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val weekStart = cal.timeInMillis
        return _workoutSessions.value.count { it.startTimeMillis >= weekStart }
    }

    fun getWeeklyActiveDays(): List<Boolean> {
        val cal = Calendar.getInstance()
        cal.firstDayOfWeek = Calendar.MONDAY
        cal.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)

        val sessions = _workoutSessions.value
        val result = MutableList(7) { false }
        for (i in 0 until 7) {
            val dayStart = cal.timeInMillis
            cal.add(Calendar.DAY_OF_YEAR, 1)
            val dayEnd = cal.timeInMillis
            result[i] = sessions.any { it.startTimeMillis in dayStart until dayEnd }
        }
        return result
    }

    suspend fun completeOnboarding(profile: UserProfile) {
        val completed = profile.copy(onboardingCompleted = true)
        _userProfile.value = completed
        db?.saveUserProfile(completed)

        val dateFormat = SimpleDateFormat("MMM dd", Locale.getDefault())
        val entry = WeightLogEntry(System.currentTimeMillis(), dateFormat.format(Date()), completed.weightKg)
        _weightLogs.value = listOf(entry)
        db?.insertWeightLog(entry)

        generateNewPlan()
        recalculateMetrics()
    }

    fun selectWorkoutDay(index: Int) {
        if (index in _workoutDays.value.indices) {
            _selectedDayIndex.value = index
            db?.saveSelectedDayIndex(index)
            recalculateMetrics()
        }
    }

    fun toggleExerciseCompleted(dayIndex: Int, exerciseId: String) {
        var changedTargetMuscle: String? = null
        var nowCompleted = false
        _workoutDays.update { days ->
            days.mapIndexed { idx, day ->
                if (idx == dayIndex) {
                    val updatedExercises = day.exercises.map { ex ->
                        if (ex.id == exerciseId) {
                            val newCompleted = !ex.isCompleted
                            changedTargetMuscle = ex.targetMuscle
                            nowCompleted = newCompleted
                            ex.copy(isCompleted = newCompleted)
                        } else ex
                    }
                    day.copy(exercises = updatedExercises)
                } else {
                    day
                }
            }
        }
        db?.saveWorkoutDays(_workoutDays.value)

        changedTargetMuscle?.let { target ->
            val group = MuscleGroup.fromTargetMuscle(target)
            _muscleRecoveries.update { map ->
                val current = map[group] ?: MuscleRecoveryState(group, 100, 72)
                val newFreshness = if (nowCompleted) {
                    (current.freshnessPercent - 25).coerceAtLeast(15)
                } else {
                    (current.freshnessPercent + 25).coerceAtMost(100)
                }
                map + (group to current.copy(
                    freshnessPercent = newFreshness,
                    hoursSinceTrained = if (nowCompleted) 0 else current.hoursSinceTrained
                ))
            }
            db?.saveMuscleRecoveries(_muscleRecoveries.value)
        }
        recalculateMetrics()
    }

    fun updateExerciseWeightAndReps(dayIndex: Int, exerciseId: String, newWeight: Float, newReps: String) {
        _workoutDays.update { days ->
            days.mapIndexed { idx, day ->
                if (idx == dayIndex) {
                    val updatedExercises = day.exercises.map { ex ->
                        if (ex.id == exerciseId) ex.copy(weightKg = newWeight, reps = newReps) else ex
                    }
                    day.copy(exercises = updatedExercises)
                } else {
                    day
                }
            }
        }
        db?.saveWorkoutDays(_workoutDays.value)
    }

    fun completeWorkoutSession(dayIndex: Int, rpe: Int = 7, notes: String = "") {
        val day = _workoutDays.value.getOrNull(dayIndex) ?: return
        val completedExercises = day.exercises.filter { it.isCompleted }.ifEmpty { day.exercises }
        val totalVolume = completedExercises.sumOf { ex ->
            val avgReps = ex.reps.filter { it.isDigit() || it == '-' }
                .split("-")
                .mapNotNull { it.toIntOrNull() }
                .let { if (it.isEmpty()) 10.0 else it.average() }
            (ex.sets * avgReps * ex.weightKg.coerceAtLeast(1f)).toDouble()
        }.toFloat()

        val now = System.currentTimeMillis()
        val session = WorkoutSession(
            id = "session_$now",
            planId = day.id,
            title = day.dayTitle,
            startTimeMillis = now,
            endTimeMillis = now,
            totalVolumeKg = totalVolume,
            completedExercisesCount = completedExercises.size,
            totalExercisesCount = day.exercises.size,
            perceivedExertionRpe = rpe,
            userNotes = notes
        )
        _workoutSessions.update { listOf(session) + it }
        db?.insertWorkoutSession(session)

        // Reset completed checkboxes for the next time this day is trained
        _workoutDays.update { days ->
            days.mapIndexed { idx, d ->
                if (idx == dayIndex) {
                    d.copy(exercises = d.exercises.map { it.copy(isCompleted = false) })
                } else d
            }
        }
        db?.saveWorkoutDays(_workoutDays.value)
        recalculateMetrics()
    }

    fun addWaterIntake(amountMl: Int) {
        _nutritionPlan.update { plan ->
            plan?.copy(currentWaterMl = (plan.currentWaterMl + amountMl).coerceAtLeast(0))
        }
        _nutritionPlan.value?.let { db?.saveNutritionPlan(it) }
        recalculateMetrics()
    }

    fun resetWaterIntake() {
        _nutritionPlan.update { plan -> plan?.copy(currentWaterMl = 0) }
        _nutritionPlan.value?.let { db?.saveNutritionPlan(it) }
        recalculateMetrics()
    }

    fun logFood(item: LoggedFoodItem) {
        val today = LocalDatabase.todayDateKey()
        val normalized = item.copy(dateKey = today)
        _loggedFoods.update { listOf(normalized) + it }
        db?.insertLoggedFood(normalized)
        recalculateMetrics()
    }

    fun deleteLoggedFood(id: String) {
        _loggedFoods.update { list -> list.filterNot { it.id == id } }
        db?.deleteLoggedFood(id)
        recalculateMetrics()
    }

    fun calculateHeartRateZone(bpm: Int, age: Int = _userProfile.value.age): String {
        val maxHr = (220 - age.coerceIn(15, 90)).coerceAtLeast(130)
        val ratio = bpm.toFloat() / maxHr.toFloat()
        return when {
            ratio < 0.50f -> "Resting"
            ratio < 0.60f -> "Warm-Up"
            ratio < 0.70f -> "Fat Burn"
            ratio < 0.85f -> "Cardio"
            else -> "Peak"
        }
    }

    fun estimateCardioCalories(activityType: CardioActivityType, durationSeconds: Int, steps: Int = 0): Int {
        val weightKg = _userProfile.value.weightKg.coerceIn(35f, 200f)
        val hours = durationSeconds.coerceAtLeast(0) / 3600f
        val timeCalories = (activityType.metValue * weightKg * hours).roundToInt()
        if (timeCalories > 0) return timeCalories
        return (steps * 0.04f * (weightKg / 70f)).roundToInt()
    }

    fun logHeartRate(
        bpm: Int,
        activityType: CardioActivityType,
        stepsDuringSession: Int = 0,
        durationSeconds: Int = 0,
        hrvMs: Int = 0,
        recoveryStatus: String = ""
    ) {
        val clampedBpm = bpm.coerceIn(40, 220)
        val zone = calculateHeartRateZone(clampedBpm)
        val calories = estimateCardioCalories(activityType, durationSeconds, stepsDuringSession)
        val now = System.currentTimeMillis()
        val dateDisplay = SimpleDateFormat("MMM dd, hh:mm a", Locale.getDefault()).format(Date(now))
        val entry = HeartRateLogEntry(
            id = "hr_${now}_${UUID.randomUUID().toString().take(6)}",
            bpm = clampedBpm,
            activityType = activityType,
            zoneLabel = zone,
            stepsDuringSession = stepsDuringSession.coerceAtLeast(0),
            caloriesBurned = calories,
            durationSeconds = durationSeconds.coerceAtLeast(0),
            timestamp = now,
            dateDisplay = dateDisplay,
            hrvMs = hrvMs.coerceAtLeast(0),
            recoveryStatus = recoveryStatus
        )
        _heartRateLogs.update { listOf(entry) + it }
        db?.saveHeartRateLogs(_heartRateLogs.value)
        if (stepsDuringSession > 0) {
            addSteps(stepsDuringSession)
        }
    }

    fun calculateBmiReport(
        weightKg: Float = _userProfile.value.weightKg,
        heightCm: Float = _userProfile.value.heightCm
    ): BmiReport {
        val safeWeight = weightKg.coerceIn(25f, 250f)
        val heightM = (heightCm.coerceIn(100f, 240f) / 100f)
        val bmi = safeWeight / (heightM * heightM)
        val indianCategory = when {
            bmi < 18.5f -> "Underweight"
            bmi < 23.0f -> "Normal (Healthy)"
            bmi < 25.0f -> "Overweight (At Risk)"
            else -> "Obese"
        }
        val idealMin = 18.5f * heightM * heightM
        val idealMax = 22.9f * heightM * heightM
        return BmiReport(
            bmi = bmi,
            indianCategory = indianCategory,
            idealMinKg = idealMin,
            idealMaxKg = idealMax
        )
    }

    fun updateHeightAndWeight(weightKg: Float, heightCm: Float) {
        val safeWeight = weightKg.coerceIn(25f, 250f)
        val safeHeight = heightCm.coerceIn(100f, 240f)
        val updated = _userProfile.value.copy(weightKg = safeWeight, heightCm = safeHeight)
        _userProfile.value = updated
        db?.saveUserProfile(updated)
        logCurrentWeight(safeWeight)
        recalculateMetrics()
    }

    fun deleteHeartRateLog(id: String) {
        _heartRateLogs.update { list -> list.filterNot { it.id == id } }
        db?.saveHeartRateLogs(_heartRateLogs.value)
    }

    fun addSteps(delta: Int) {
        val today = LocalDatabase.todayDateKey()
        val updated = (_dailySteps.value + delta).coerceAtLeast(0)
        _dailySteps.value = updated
        db?.saveDailySteps(today, updated)
        recalculateMetrics()
        persistTodayStepHistory(today, updated)
    }

    fun updateStepTrackingStatus(enabled: Boolean) {
        _stepTrackingEnabled.value = enabled
    }

    fun updateSpeedAutoPause(paused: Boolean, speedKmh: Float) {
        _stepAutoPaused.value = paused
        _currentSpeedKmh.value = speedKmh
    }

    fun updateDeviceSteps(steps: Int) {
        val today = LocalDatabase.todayDateKey()
        val isNewDay = today != lastStepsDateKey
        if (isNewDay || steps >= _dailySteps.value) {
            lastStepsDateKey = today
            _dailySteps.value = steps.coerceAtLeast(0)
            db?.saveDailySteps(today, _dailySteps.value)
            db?.saveLastActiveDate(today)
            recalculateMetrics()
            persistTodayStepHistory(today, _dailySteps.value)
        }
    }

    fun getIndianCalendarDayIndex(totalDays: Int): Int {
        if (totalDays <= 0) return 0
        val istCal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata"))
        val rawIndex = when (istCal.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> 0
            Calendar.TUESDAY -> 1
            Calendar.WEDNESDAY -> 2
            Calendar.THURSDAY -> 3
            Calendar.FRIDAY -> 4
            Calendar.SATURDAY -> 5
            else -> 0 // Sunday rest -> start week cleanly on Day 1
        }
        return rawIndex.coerceIn(0, (totalDays - 1).coerceAtLeast(0))
    }

    fun refreshStepsFromDb() {
        val today = LocalDatabase.todayDateKey()
        val isNewDay = today != lastStepsDateKey
        lastStepsDateKey = today
        if (isNewDay) {
            val istIdx = getIndianCalendarDayIndex(_workoutDays.value.size)
            _selectedDayIndex.value = istIdx
            db?.saveSelectedDayIndex(istIdx)
        }
        val savedToday = db?.loadDailySteps(today)
        _dailySteps.value = when {
            savedToday != null -> savedToday
            isNewDay -> 0
            else -> _dailySteps.value
        }
        _dailyStepHistory.value = db?.loadDailyStepHistory().orEmpty()
        recalculateMetrics()
    }

    fun resetStepsFromToday() {
        context?.let { StepCounterManager.resetAllStepData(it) } ?: db?.clearAllStepData()
        lastStepsDateKey = LocalDatabase.todayDateKey()
        _dailySteps.value = 0
        _dailyStepHistory.value = emptyList()
        recalculateMetrics()
    }

    fun getGymJourneyDays(): Int = calculateGymJourneyDays(_userProfile.value.gymStartDateMillis)

    companion object {
        private val IST_TZ: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")

        fun defaultGymStartMillis(): Long {
            return Calendar.getInstance(IST_TZ).apply {
                set(2026, Calendar.DECEMBER, 1, 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }

        fun calculateGymJourneyDays(startMillis: Long, nowMillis: Long = System.currentTimeMillis()): Int {
            val dayMs = 24L * 60L * 60L * 1000L
            val startCal = Calendar.getInstance(IST_TZ).apply {
                timeInMillis = startMillis
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val nowCal = Calendar.getInstance(IST_TZ).apply {
                timeInMillis = nowMillis
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val diffDays = ((nowCal.timeInMillis - startCal.timeInMillis) / dayMs).toInt()
            return (diffDays + 1).coerceAtLeast(1)
        }
    }

    fun getGymPhaseLabel(days: Int = getGymJourneyDays()): String = when {
        days <= 14 -> "Phase 1 • Foundation & Form"
        days <= 30 -> "Phase 2 • Habit & Progressive Overload"
        days <= 60 -> "Phase 3 • Strength & Hypertrophy"
        else -> "Phase 4 • Athlete Momentum"
    }

    fun getWeeklySessionsCount(): Int = countSessionsThisWeek()

    fun setGymJourneyDays(days: Int) {
        val safeDays = days.coerceIn(1, 3650)
        val dayMs = 24L * 60L * 60L * 1000L
        val newStart = System.currentTimeMillis() - ((safeDays - 1).toLong() * dayMs)
        val updated = _userProfile.value.copy(gymStartDateMillis = newStart)
        _userProfile.value = updated
        db?.saveUserProfile(updated)
    }

    private fun persistTodayStepHistory(dateKey: String, steps: Int) {
        val targets = _dailyTargets.value
        db?.upsertDailyStepRecord(
            DailyStepRecord(
                dateKey = dateKey,
                steps = steps,
                caloriesBurned = targets.stepCaloriesBurned,
                distanceKm = targets.stepDistanceKm
            )
        )
        _dailyStepHistory.value = db?.loadDailyStepHistory().orEmpty()
    }

    fun logCurrentWeight(weight: Float) {
        val dateFormat = SimpleDateFormat("MMM dd", Locale.getDefault())
        val todayDisplay = dateFormat.format(Date())
        val entry = WeightLogEntry(
            timestamp = System.currentTimeMillis(),
            dateDisplay = todayDisplay,
            weightKg = weight
        )
        _weightLogs.update { logs ->
            listOf(entry) + logs.filterNot { it.dateDisplay == todayDisplay }
        }
        db?.insertWeightLog(entry)
        _userProfile.update { it.copy(weightKg = weight) }
        db?.saveUserProfile(_userProfile.value)
    }

    fun deleteWeightLog(timestamp: Long) {
        _weightLogs.update { logs -> logs.filterNot { it.timestamp == timestamp } }
        db?.deleteWeightLog(timestamp)
    }

    fun updateProfile(newProfile: UserProfile) {
        _userProfile.value = newProfile
        db?.saveUserProfile(newProfile)
        recalculateMetrics()
    }

    fun updateReminderSettings(settings: ReminderSettings) {
        _reminderSettings.value = settings
        db?.saveReminderSettings(settings)
    }

    fun updateProfilePhoto(path: String) {
        _userProfile.update { it.copy(profilePhotoPath = path) }
        db?.saveUserProfile(_userProfile.value)
    }

    fun updateBeforePhoto(path: String) {
        val dateStr = SimpleDateFormat("MMM dd, yyyy", Locale.getDefault()).format(Date())
        val updated = _transformationPhotos.value.copy(
            beforePhotoPath = path,
            beforeDate = dateStr,
            beforeWeightKg = _userProfile.value.weightKg
        )
        _transformationPhotos.value = updated
        db?.saveTransformationPhotos(updated)
    }

    fun updateAfterPhoto(path: String) {
        val dateStr = SimpleDateFormat("MMM dd, yyyy", Locale.getDefault()).format(Date())
        val updated = _transformationPhotos.value.copy(
            afterPhotoPath = path,
            afterDate = dateStr,
            afterWeightKg = _userProfile.value.weightKg
        )
        _transformationPhotos.value = updated
        db?.saveTransformationPhotos(updated)
    }

    suspend fun generateNewPlan() {
        _isGenerating.value = true
        try {
            val (days, nutrition) = coachService.generateWorkoutAndNutrition(_userProfile.value)
            val existingWater = _nutritionPlan.value?.currentWaterMl ?: 0
            val updatedNutrition = nutrition.copy(currentWaterMl = existingWater)
            _workoutDays.value = days
            _nutritionPlan.value = updatedNutrition
            _selectedDayIndex.value = 0
            db?.saveWorkoutDays(days)
            db?.saveNutritionPlan(updatedNutrition)
            db?.saveSelectedDayIndex(0)
            recalculateMetrics()
        } finally {
            _isGenerating.value = false
        }
    }

    suspend fun sendChatMessage(userText: String) {
        val userMsg = AiChatMessage(
            id = "user_${UUID.randomUUID()}",
            isUser = true,
            message = userText
        )
        _chatMessages.update { it + userMsg }
        db?.saveChatMessages(_chatMessages.value)

        val coachReply = coachService.askCoach(userText, _userProfile.value)
        val aiMsg = AiChatMessage(
            id = "ai_${UUID.randomUUID()}",
            isUser = false,
            message = coachReply
        )
        _chatMessages.update { it + aiMsg }
        db?.saveChatMessages(_chatMessages.value)
    }

    fun clearChatHistory() {
        val welcome = listOf(
            AiChatMessage(
                id = "welcome_${UUID.randomUUID()}",
                isUser = false,
                message = "👋 Chat cleared! I'm Gloria — ask me anything about your 6-day gym workouts, stretching, diet, or recovery."
            )
        )
        _chatMessages.value = welcome
        db?.saveChatMessages(welcome)
    }

    suspend fun analyzeMealPhoto(imageBytes: ByteArray): MealScanResult {
        return coachService.analyzeMealPhoto(imageBytes, _userProfile.value.geminiApiKey)
    }

    fun resetAllData() {
        db?.clearAllData()
        _workoutSessions.value = emptyList()
        _loggedFoods.value = emptyList()
        _dailySteps.value = 0
        _heartRateLogs.value = emptyList()
        _dailyStepHistory.value = emptyList()
        loadOrInitialize()
    }

    fun exportProgressCsv(): String {
        val sb = StringBuilder()
        sb.appendLine("Type,Date,Title/Metric,Value")
        _weightLogs.value.forEach { w ->
            sb.appendLine("Weight,${w.dateDisplay},Body Weight,${w.weightKg} kg")
        }
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        _workoutSessions.value.forEach { s ->
            sb.appendLine("Workout,${dateFmt.format(Date(s.startTimeMillis))},${s.title},${s.totalVolumeKg.toInt()} kg volume (${s.completedExercisesCount}/${s.totalExercisesCount} exercises)")
        }
        _loggedFoods.value.forEach { f ->
            sb.appendLine("Food,${f.dateKey},${f.name},${f.calories} kcal / ${f.proteinGrams}g P")
        }
        return sb.toString()
    }

    fun exportFullBackupJson(): String {
        val backup = FullBackupData(
            userProfile = _userProfile.value,
            workoutDays = _workoutDays.value,
            weightLogs = _weightLogs.value,
            workoutSessions = _workoutSessions.value,
            reminderSettings = _reminderSettings.value
        )
        return Json { prettyPrint = true; encodeDefaults = true }.encodeToString(backup)
    }

    fun importFullBackupJson(rawJson: String): Boolean {
        return try {
            val backup = Json { ignoreUnknownKeys = true }.decodeFromString<FullBackupData>(rawJson)
            _userProfile.value = backup.userProfile
            _workoutDays.value = backup.workoutDays
            _weightLogs.value = backup.weightLogs
            _workoutSessions.value = backup.workoutSessions
            _reminderSettings.value = backup.reminderSettings

            db?.saveUserProfile(backup.userProfile)
            db?.saveWorkoutDays(backup.workoutDays)
            backup.weightLogs.forEach { db?.insertWeightLog(it) }
            backup.workoutSessions.forEach { db?.insertWorkoutSession(it) }
            db?.saveReminderSettings(backup.reminderSettings)
            recalculateMetrics()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }
}
