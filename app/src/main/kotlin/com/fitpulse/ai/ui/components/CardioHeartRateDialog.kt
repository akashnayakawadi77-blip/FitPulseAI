package com.fitpulse.ai.ui.components

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsRun
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.fitpulse.ai.data.CameraPpgAnalyzer
import com.fitpulse.ai.data.FitnessRepository
import com.fitpulse.ai.data.HeartRateMonitor
import com.fitpulse.ai.data.model.CardioActivityType
import com.fitpulse.ai.ui.theme.*
import kotlinx.coroutines.delay
import java.util.concurrent.Executors

@Composable
fun CardioHeartRateDialog(
    repository: FitnessRepository,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val monitor = remember { HeartRateMonitor(context) }
    val ppgAnalyzer = remember { CameraPpgAnalyzer() }
    val dailyTargets by repository.dailyTargets.collectAsState()

    var selectedActivity by remember { mutableStateOf(CardioActivityType.RESTING) }
    var manualOverride by remember { mutableStateOf(false) }
    var elapsedSeconds by remember { mutableStateOf(0) }
    var sessionSteps by remember { mutableStateOf(0) }
    val recentStepTimestamps = remember { mutableStateListOf<Long>() }

    var currentBpm by remember { mutableStateOf(78) }
    var manualBpmInput by remember { mutableStateOf("78") }
    var hrSourceLabel by remember {
        mutableStateOf(
            if (monitor.hasHardwareHeartRateSensor()) "Auto Hardware HR Sensor Active"
            else "Auto Step Detection • Camera PPG / Manual HR"
        )
    }

    var isScanningCamera by remember { mutableStateOf(false) }
    var fingerDetected by remember { mutableStateOf(false) }
    var scanSecondsLeft by remember { mutableStateOf(12) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            ppgAnalyzer.reset()
            scanSecondsLeft = 12
            isScanningCamera = true
            hrSourceLabel = "Place fingertip over rear camera"
        } else {
            hrSourceLabel = "Camera permission denied — use manual BPM"
        }
    }

    val bodySensorLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && monitor.hasHardwareHeartRateSensor()) {
            monitor.startHardwareHeartRate { bpm ->
                currentBpm = bpm
                manualBpmInput = bpm.toString()
                hrSourceLabel = "Live Hardware HR Sensor"
            }
        }
    }

    // Automatically start hardware HR + live step detector as soon as dialog opens
    DisposableEffect(Unit) {
        if (monitor.hasHardwareHeartRateSensor()) {
            val hasBodySensor = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BODY_SENSORS
            ) == PackageManager.PERMISSION_GRANTED
            if (hasBodySensor) {
                monitor.startHardwareHeartRate { bpm ->
                    currentBpm = bpm
                    manualBpmInput = bpm.toString()
                    hrSourceLabel = "Live Hardware HR Sensor"
                }
            } else {
                bodySensorLauncher.launch(Manifest.permission.BODY_SENSORS)
            }
        }

        monitor.startSessionStepDetector {
            sessionSteps += 1
            val now = System.currentTimeMillis()
            recentStepTimestamps.add(now)
            recentStepTimestamps.removeAll { now - it > 10_000L }

            if (!manualOverride) {
                // Classify Resting / Walking / Jogging automatically from 10-second step cadence
                val stepsIn10s = recentStepTimestamps.size
                selectedActivity = when {
                    stepsIn10s >= 22 -> CardioActivityType.JOGGING // >= ~132 steps/min
                    stepsIn10s >= 4 -> CardioActivityType.WALKING
                    else -> CardioActivityType.RESTING
                }
            }
        }

        onDispose {
            monitor.release()
        }
    }

    // Automatic session timer + idle cadence decay (returns to Resting when user stops moving)
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000L)
            elapsedSeconds += 1
            val now = System.currentTimeMillis()
            recentStepTimestamps.removeAll { now - it > 10_000L }
            if (!manualOverride && recentStepTimestamps.isEmpty()) {
                selectedActivity = CardioActivityType.RESTING
            }
        }
    }

    // Camera PPG countdown timer
    LaunchedEffect(isScanningCamera) {
        if (isScanningCamera) {
            while (scanSecondsLeft > 0 && isScanningCamera) {
                delay(1000L)
                scanSecondsLeft -= 1
            }
            if (isScanningCamera) {
                isScanningCamera = false
                hrSourceLabel = "Camera PPG Scan Complete"
            }
        }
    }

    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val heartScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.18f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = (60_000 / currentBpm.coerceIn(45, 190)).coerceIn(300, 1200)),
            repeatMode = RepeatMode.Reverse
        ),
        label = "heartBeat"
    )

    val zoneLabel = repository.calculateHeartRateZone(currentBpm)
    val zoneColor = when (zoneLabel) {
        "Peak" -> FireOrange
        "Cardio" -> EnergeticAmber
        "Fat Burn" -> NeonGreen
        "Warm-Up" -> ElectricCyan
        else -> ElectricViolet
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .clip(RoundedCornerShape(24.dp))
                .background(GymDarkSurface)
                .border(1.dp, GymDarkBorder, RoundedCornerShape(24.dp))
                .padding(20.dp)
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Favorite,
                            contentDescription = null,
                            tint = FireOrange,
                            modifier = Modifier
                                .size(24.dp)
                                .scale(heartScale)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "Auto Activity & Heart Rate",
                                color = TextPrimary,
                                fontWeight = FontWeight.Bold,
                                fontSize = 18.sp
                            )
                            Text(
                                text = hrSourceLabel,
                                color = TextSecondary,
                                fontSize = 11.sp
                            )
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = TextSecondary)
                    }
                }

                // Auto-Detected Activity Mode Indicator (tap to override if desired)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CardioActivityType.entries.forEach { activity ->
                        val selected = selectedActivity == activity
                        val icon = when (activity) {
                            CardioActivityType.WALKING -> Icons.AutoMirrored.Filled.DirectionsWalk
                            CardioActivityType.JOGGING -> Icons.AutoMirrored.Filled.DirectionsRun
                            CardioActivityType.RESTING -> Icons.Default.SelfImprovement
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (selected) NeonGreen.copy(alpha = 0.18f) else GymDarkCard)
                                .border(
                                    1.dp,
                                    if (selected) NeonGreen else GymDarkBorder,
                                    RoundedCornerShape(14.dp)
                                )
                                .clickable {
                                    selectedActivity = activity
                                    manualOverride = true
                                }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = activity.displayName,
                                    tint = if (selected) NeonGreen else TextSecondary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = activity.displayName,
                                    color = if (selected) NeonGreen else TextSecondary,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                // Automatic Today's Steps & Calories Card (No Start Button Needed)
                GlassCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 18.dp) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (manualOverride) "ACTIVITY: ${selectedActivity.displayName.uppercase()}"
                                else "AUTO-DETECTED: ${selectedActivity.displayName.uppercase()}",
                                color = NeonGreen,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "24/7 Sensor Active",
                                color = ElectricCyan,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text("TODAY'S STEPS", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    text = "${dailyTargets.loggedSteps}",
                                    color = ElectricViolet,
                                    fontSize = 24.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("DISTANCE", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    text = "${String.format("%.2f", dailyTargets.stepDistanceKm)} km",
                                    color = ElectricCyan,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text("BURNED", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    text = "${dailyTargets.stepCaloriesBurned} kcal",
                                    color = EnergeticAmber,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                        }
                    }
                }

                // Heart Rate Measurement Card
                GlassCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 18.dp) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text(
                                    text = "$currentBpm",
                                    color = FireOrange,
                                    fontSize = 36.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "BPM",
                                    color = TextSecondary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(bottom = 6.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(zoneColor.copy(alpha = 0.16f))
                                    .border(1.dp, zoneColor.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    text = "$zoneLabel Zone",
                                    color = zoneColor,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        if (isScanningCamera) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(110.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .border(1.dp, FireOrange.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
                            ) {
                                AndroidView(
                                    factory = { ctx ->
                                        val previewView = PreviewView(ctx)
                                        val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                                        val executor = Executors.newSingleThreadExecutor()
                                        cameraProviderFuture.addListener({
                                            runCatching {
                                                val provider = cameraProviderFuture.get()
                                                val preview = Preview.Builder().build().also {
                                                    it.surfaceProvider = previewView.surfaceProvider
                                                }
                                                val analysis = ImageAnalysis.Builder()
                                                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                                    .build()
                                                    .also { imgAnalysis ->
                                                        imgAnalysis.setAnalyzer(executor) { imageProxy ->
                                                            val (detected, bpm) = ppgAnalyzer.processImage(imageProxy)
                                                            fingerDetected = detected
                                                            if (bpm != null) {
                                                                currentBpm = bpm
                                                                manualBpmInput = bpm.toString()
                                                            }
                                                        }
                                                    }
                                                provider.unbindAll()
                                                val camera = provider.bindToLifecycle(
                                                    lifecycleOwner,
                                                    CameraSelector.DEFAULT_BACK_CAMERA,
                                                    preview,
                                                    analysis
                                                )
                                                camera.cameraControl.enableTorch(true)
                                            }
                                        }, ContextCompat.getMainExecutor(ctx))
                                        previewView
                                    },
                                    modifier = Modifier.fillMaxSize()
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Black.copy(alpha = 0.45f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = if (fingerDetected) "Measuring pulse... ${scanSecondsLeft}s"
                                        else "Cover rear camera & flash gently (${scanSecondsLeft}s)",
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = {
                                    if (isScanningCamera) {
                                        isScanningCamera = false
                                        hrSourceLabel = "Scan Stopped"
                                    } else {
                                        val granted = ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.CAMERA
                                        ) == PackageManager.PERMISSION_GRANTED
                                        if (granted) {
                                            ppgAnalyzer.reset()
                                            scanSecondsLeft = 12
                                            isScanningCamera = true
                                            hrSourceLabel = "Camera PPG Pulse Scan"
                                        } else {
                                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(
                                    imageVector = if (isScanningCamera) Icons.Default.Stop else Icons.Default.CameraAlt,
                                    contentDescription = null,
                                    tint = FireOrange,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (isScanningCamera) "Stop Scan" else "Camera Pulse",
                                    color = TextPrimary,
                                    fontSize = 12.sp
                                )
                            }

                            OutlinedTextField(
                                value = manualBpmInput,
                                onValueChange = { raw ->
                                    val filtered = raw.filter { it.isDigit() }.take(3)
                                    manualBpmInput = filtered
                                    filtered.toIntOrNull()?.let { parsed ->
                                        if (parsed in 40..220) {
                                            currentBpm = parsed
                                        }
                                    }
                                },
                                label = { Text("Manual BPM", fontSize = 11.sp) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.width(115.dp)
                            )
                        }
                    }
                }

                // Save Heart Rate Button
                GradientPrimaryButton(
                    text = "Save Heart Rate Log",
                    onClick = {
                        isScanningCamera = false
                        repository.logHeartRate(
                            bpm = currentBpm,
                            activityType = selectedActivity,
                            stepsDuringSession = sessionSteps,
                            durationSeconds = elapsedSeconds
                        )
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
