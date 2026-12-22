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
import com.fitpulse.ai.data.StepCounterManager
import com.fitpulse.ai.data.WorkoutMusicPlayer
import com.fitpulse.ai.ui.theme.FitPulseAITheme

class MainActivity : ComponentActivity() {

    private lateinit var repository: FitnessRepository
    private var stepCounterManager: StepCounterManager? = null

    private val activityRecognitionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        repository.updateStepTrackingStatus(granted)
        if (granted) {
            StepCounterManager.scheduleBackgroundSync(applicationContext)
            StepCounterManager.triggerImmediateSync(applicationContext)
            stepCounterManager?.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repository = FitnessRepository(applicationContext)
        stepCounterManager = StepCounterManager(applicationContext) { steps ->
            repository.updateDeviceSteps(steps)
        }

        val hasPermission = StepCounterManager.hasActivityPermission(this)
        repository.updateStepTrackingStatus(hasPermission)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (hasPermission) {
                StepCounterManager.scheduleBackgroundSync(applicationContext)
                StepCounterManager.triggerImmediateSync(applicationContext)
            } else {
                activityRecognitionLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
            }
        } else {
            StepCounterManager.scheduleBackgroundSync(applicationContext)
            StepCounterManager.triggerImmediateSync(applicationContext)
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
