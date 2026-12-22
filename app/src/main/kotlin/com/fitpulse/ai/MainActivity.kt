package com.fitpulse.ai

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.fitpulse.ai.data.FitnessRepository
import com.fitpulse.ai.data.ReminderScheduler
import com.fitpulse.ai.data.StepCounterManager
import com.fitpulse.ai.data.WorkoutMusicPlayer
import com.fitpulse.ai.ui.theme.FitPulseAITheme

class MainActivity : ComponentActivity() {

    private lateinit var repository: FitnessRepository
    private var stepCounterManager: StepCounterManager? = null

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val activityGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            results[Manifest.permission.ACTIVITY_RECOGNITION] == true ||
                StepCounterManager.hasActivityPermission(this)
        } else true

        repository.updateStepTrackingStatus(activityGranted)
        if (activityGranted) {
            StepCounterManager.scheduleBackgroundSync(applicationContext)
            StepCounterManager.triggerImmediateSync(applicationContext)
            stepCounterManager?.start()
        }

        val notifGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            results[Manifest.permission.POST_NOTIFICATIONS] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (notifGranted) {
            ReminderScheduler.applySettings(applicationContext, repository.reminderSettings.value)
        }
        if (StepCounterManager.hasLocationPermission(this) && activityGranted) {
            stepCounterManager?.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repository = FitnessRepository(applicationContext)
        stepCounterManager = StepCounterManager(
            context = applicationContext,
            onStepsChanged = { steps ->
                repository.updateDeviceSteps(steps)
            },
            onSpeedStateChanged = { paused, speedKmh ->
                repository.updateSpeedAutoPause(paused, speedKmh)
            }
        )

        val hasActivityPermission = StepCounterManager.hasActivityPermission(this)
        repository.updateStepTrackingStatus(hasActivityPermission)

        val missingPermissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !hasActivityPermission) {
            missingPermissions.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (!StepCounterManager.hasLocationPermission(this)) {
            missingPermissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        if (hasActivityPermission) {
            StepCounterManager.scheduleBackgroundSync(applicationContext)
            StepCounterManager.triggerImmediateSync(applicationContext)
        }
        ReminderScheduler.applySettings(applicationContext, repository.reminderSettings.value)

        if (missingPermissions.isNotEmpty()) {
            permissionsLauncher.launch(missingPermissions.toTypedArray())
        }

        enableEdgeToEdge()
        setContent {
            FitPulseAITheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    MainNavigation(sharedRepository = repository)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        repository.refreshStepsFromDb()
        val hasPermission = StepCounterManager.hasActivityPermission(this)
        repository.updateStepTrackingStatus(hasPermission)
        if (hasPermission) {
            StepCounterManager.scheduleBackgroundSync(applicationContext)
            stepCounterManager?.start()
        }
    }

    override fun onPause() {
        stepCounterManager?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        WorkoutMusicPlayer.release()
        super.onDestroy()
    }
}
