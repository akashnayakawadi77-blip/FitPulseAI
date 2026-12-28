package com.fitpulse.ai.ui.components

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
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
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.fitpulse.ai.data.CameraPpgAnalyzer
import com.fitpulse.ai.data.FitnessRepository
import com.fitpulse.ai.data.HeartRateEvaluation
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
    val userProfile by repository.userProfile.collectAsState()

    var weightKg by remember(userProfile.weightKg) { mutableStateOf(userProfile.weightKg) }
    var heightCm by remember(userProfile.heightCm) { mutableStateOf(userProfile.heightCm) }
    val bmiReport = remember(weightKg, heightCm) {
        repository.calculateBmiReport(weightKg = weightKg, heightCm = heightCm)
    }

    var selectedActivity by remember { mutableStateOf(CardioActivityType.RESTING) }
    var manualOverride by remember { mutableStateOf(false) }
    var elapsedSeconds by remember { mutableStateOf(0) }
    var sessionSteps by remember { mutableStateOf(0) }
    val recentStepTimestamps = remember { mutableStateListOf<Long>() }

    var currentBpm by remember { mutableStateOf(78) }
    var currentHrvMs by remember { mutableStateOf(0) }
    var currentRecovery by remember { mutableStateOf("Tap Measure Finger Pulse for HRV") }
    var manualBpmInput by remember { mutableStateOf("78") }
    var hrSourceLabel by remember {
        mutableStateOf(
            if (monitor.hasHardwareHeartRateSensor()) "Auto Hardware HR Sensor Active"
            else "Exact BMI + Finger Pulse Oximeter"
        )
    }

    var isScanningPulse by remember { mutableStateOf(false) }
    var usePrecision30s by remember { mutableStateOf(true) }
    var fingerDetected by remember { mutableStateOf(false) }
    var signalQualityPct by remember { mutableStateOf(0) }
    var scanTotalSeconds by remember { mutableStateOf(30) }
    var scanSecondsLeft by remember { mutableStateOf(30) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            ppgAnalyzer.reset()
            fingerDetected = false
            signalQualityPct = 0
            scanTotalSeconds = if (usePrecision30s) 30 else 12
            scanSecondsLeft = scanTotalSeconds
            isScanningPulse = true
            hrSourceLabel = "Rest fingertip lightly over rear flash"
        } else {
            hrSourceLabel = "Camera permission needed for optical flash sensor"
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
                val stepsIn10s = recentStepTimestamps.size
                selectedActivity = when {
                    stepsIn10s >= 22 -> CardioActivityType.JOGGING
                    stepsIn10s >= 4 -> CardioActivityType.WALKING
                    else -> CardioActivityType.RESTING
                }
            }
        }

        onDispose {
            monitor.release()
        }
    }

    // Hidden optical finger pulse oximeter (no camera preview shown on screen)
    DisposableEffect(isScanningPulse) {
        val executor = Executors.newSingleThreadExecutor()
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        if (isScanningPulse) {
            cameraProviderFuture.addListener({
                runCatching {
                    val provider = cameraProviderFuture.get()
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                        .also { imgAnalysis ->
                            imgAnalysis.setAnalyzer(executor) { imageProxy ->
                                val reading = ppgAnalyzer.processImage(imageProxy)
                                fingerDetected = reading.fingerDetected
                                signalQualityPct = reading.signalQualityPct
                                reading.bpm?.let {
                                    currentBpm = it
                                    manualBpmInput = it.toString()
                                }
                                reading.hrvMs?.let { currentHrvMs = it }
                                reading.recoveryStatus?.let { currentRecovery = it }
                            }
                        }
                    provider.unbindAll()
                    val camera = provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        analysis
                    )
                    camera.cameraControl.enableTorch(true)
                }
            }, ContextCompat.getMainExecutor(context))
        }

        onDispose {
            runCatching {
                if (cameraProviderFuture.isDone) {
                    cameraProviderFuture.get().unbindAll()
                }
            }
            executor.shutdown()
        }
    }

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

    LaunchedEffect(isScanningPulse) {
        if (isScanningPulse) {
            while (scanSecondsLeft > 0 && isScanningPulse) {
                delay(1000L)
                scanSecondsLeft -= 1
            }
            if (isScanningPulse) {
                isScanningPulse = false
                hrSourceLabel = "Finger Pulse & HRV Complete"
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

    val bmiColor = when {
        bmiReport.bmi < 18.5f -> ElectricCyan
        bmiReport.bmi < 23.0f -> NeonGreen
        bmiReport.bmi < 25.0f -> EnergeticAmber
        else -> FireOrange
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
                verticalArrangement = Arrangement.spacedBy(12.dp)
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
                                text = "BMI & Pulse Oximeter",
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

                // Section 1: Exact BMI & Indian Health Report
                GlassCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 18.dp, borderColor = bmiColor.copy(alpha = 0.35f)) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text("EXACT BMI (INDIAN SCALE)", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    text = String.format("%.1f", bmiReport.bmi),
                                    color = bmiColor,
                                    fontSize = 32.sp,
                                    fontWeight = FontWeight.Black
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(bmiColor.copy(alpha = 0.16f))
                                        .border(1.dp, bmiColor.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    Text(bmiReport.indianCategory, color = bmiColor, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Healthy: ${String.format("%.1f", bmiReport.idealMinKg)}–${String.format("%.1f", bmiReport.idealMaxKg)} kg",
                                    color = TextSecondary,
                                    fontSize = 10.sp
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(GymDarkCard)
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                IconButton(
                                    onClick = { weightKg = (weightKg - 0.5f).coerceAtLeast(30f) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.Default.Remove, contentDescription = "Decrease weight", tint = TextSecondary, modifier = Modifier.size(16.dp))
                                }
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("Weight", color = TextSecondary, fontSize = 10.sp)
                                    Text("${String.format("%.1f", weightKg)} kg", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }
                                IconButton(
                                    onClick = { weightKg = (weightKg + 0.5f).coerceAtMost(220f) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = "Increase weight", tint = NeonGreen, modifier = Modifier.size(16.dp))
                                }
                            }

                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(GymDarkCard)
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                IconButton(
                                    onClick = { heightCm = (heightCm - 1f).coerceAtLeast(110f) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.Default.Remove, contentDescription = "Decrease height", tint = TextSecondary, modifier = Modifier.size(16.dp))
                                }
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("Height", color = TextSecondary, fontSize = 10.sp)
                                    Text("${heightCm.toInt()} cm", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }
                                IconButton(
                                    onClick = { heightCm = (heightCm + 1f).coerceAtMost(230f) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = "Increase height", tint = ElectricCyan, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }

                // Auto-Detected Activity Mode Indicator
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
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = activity.displayName,
                                    tint = if (selected) NeonGreen else TextSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = activity.displayName,
                                    color = if (selected) NeonGreen else TextSecondary,
                                    fontSize = 11.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                // Today's Auto-Tracked Steps & Burn
                GlassCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 18.dp) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("TODAY'S STEPS", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            Text("${dailyTargets.loggedSteps}", color = ElectricViolet, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("DISTANCE", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            Text("${String.format("%.2f", dailyTargets.stepDistanceKm)} km", color = ElectricCyan, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("BURNED", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            Text("${dailyTargets.stepCaloriesBurned} kcal", color = EnergeticAmber, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
                        }
                    }
                }

                // Finger Pulse Oximeter Card (Clean UI, No Camera Preview Shown)
                GlassCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 18.dp) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text(
                                    text = "$currentBpm",
                                    color = FireOrange,
                                    fontSize = 34.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "BPM",
                                    color = TextSecondary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(bottom = 6.dp)
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(zoneColor.copy(alpha = 0.16f))
                                        .border(1.dp, zoneColor.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                                        .padding(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text("$zoneLabel Zone", color = zoneColor, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = if (currentHrvMs > 0) "HRV: $currentHrvMs ms • $currentRecovery" else currentRecovery,
                                    color = ElectricCyan,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }

                        // Low / Stable / High Status Indicators + Approved Ranges for BPM & HRV
                        val bpmStatus = HeartRateEvaluation.evaluateBpm(currentBpm, selectedActivity)
                        val hrvStatus = HeartRateEvaluation.evaluateHrv(currentHrvMs)
                        val bpmBadgeColor = when (bpmStatus.level) {
                            "Stable" -> NeonGreen
                            "Low" -> ElectricCyan
                            else -> FireOrange
                        }
                        val hrvBadgeColor = when (hrvStatus.level) {
                            "Stable" -> NeonGreen
                            "High" -> ElectricCyan
                            "Low" -> FireOrange
                            else -> TextSecondary
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(GymDarkCard)
                                    .border(1.dp, bpmBadgeColor.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("BPM Status", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                    Text(
                                        text = if (bpmStatus.level == "Stable") "Stable ✓" else bpmStatus.level,
                                        color = bpmBadgeColor,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.ExtraBold
                                    )
                                }
                                Text(bpmStatus.approvedRange, color = TextSecondary, fontSize = 10.sp)
                            }

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(GymDarkCard)
                                    .border(1.dp, hrvBadgeColor.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("HRV Status", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                    Text(
                                        text = if (hrvStatus.level == "Stable") "Stable ✓" else hrvStatus.level,
                                        color = hrvBadgeColor,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.ExtraBold
                                    )
                                }
                                Text(hrvStatus.approvedRange, color = TextSecondary, fontSize = 10.sp)
                            }
                        }

                        // Clean Pulse Oximeter Wave / Progress View when scanning (No Camera Preview!)
                        if (isScanningPulse) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(FireOrange.copy(alpha = 0.12f))
                                    .border(
                                        1.5.dp,
                                        if (fingerDetected) NeonGreen else FireOrange.copy(alpha = 0.6f),
                                        RoundedCornerShape(16.dp)
                                    )
                                    .padding(14.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(if (fingerDetected) NeonGreen else EnergeticAmber)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = if (fingerDetected) "Finger ✓ • Signal Quality: $signalQualityPct% (${scanSecondsLeft}s)"
                                        else "Cover Rear Camera & Flash Lightly (${scanSecondsLeft}s)",
                                        color = if (fingerDetected) NeonGreen else TextPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { ((scanTotalSeconds - scanSecondsLeft) / scanTotalSeconds.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp)),
                                    color = if (fingerDetected) NeonGreen else FireOrange,
                                    trackColor = GymDarkCard
                                )
                            }
                        }

                        // Scan Mode Selector: 30s Precision HRV vs 12s Quick BPM
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (usePrecision30s) NeonGreen.copy(alpha = 0.16f) else GymDarkCard)
                                    .border(1.dp, if (usePrecision30s) NeonGreen else GymDarkBorder, RoundedCornerShape(10.dp))
                                    .clickable(enabled = !isScanningPulse) { usePrecision30s = true }
                                    .padding(vertical = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "30s Precision HRV (90%+)",
                                    color = if (usePrecision30s) NeonGreen else TextSecondary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (!usePrecision30s) ElectricCyan.copy(alpha = 0.16f) else GymDarkCard)
                                    .border(1.dp, if (!usePrecision30s) ElectricCyan else GymDarkBorder, RoundedCornerShape(10.dp))
                                    .clickable(enabled = !isScanningPulse) { usePrecision30s = false }
                                    .padding(vertical = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "12s Quick BPM",
                                    color = if (!usePrecision30s) ElectricCyan else TextSecondary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        // Guided Steps for Accurate Finger Pulse & HRV Reading
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(GymDarkCard)
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "HOW TO GET 90%+ ACCURATE HRV & STRESS:",
                                color = ElectricCyan,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text("1. Sit still for 30 sec and breathe calmly.", color = TextSecondary, fontSize = 11.sp)
                            Text("2. Rest index fingertip lightly over rear camera & flash — do NOT press hard.", color = TextSecondary, fontSize = 11.sp)
                            Text("3. Keep Signal Quality ≥ 80% for ${if (usePrecision30s) 30 else 12} sec until flash turns off.", color = TextSecondary, fontSize = 11.sp)
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = {
                                    if (isScanningPulse) {
                                        isScanningPulse = false
                                        hrSourceLabel = "Pulse Scan Stopped"
                                    } else {
                                        val granted = ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.CAMERA
                                        ) == PackageManager.PERMISSION_GRANTED
                                        if (granted) {
                                            ppgAnalyzer.reset()
                                            fingerDetected = false
                                            signalQualityPct = 0
                                            scanTotalSeconds = if (usePrecision30s) 30 else 12
                                            scanSecondsLeft = scanTotalSeconds
                                            isScanningPulse = true
                                            hrSourceLabel = "Finger Pulse Oximeter Active"
                                        } else {
                                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(
                                    imageVector = if (isScanningPulse) Icons.Default.Stop else Icons.Default.Fingerprint,
                                    contentDescription = null,
                                    tint = FireOrange,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (isScanningPulse) "Stop Pulse" else "Measure Finger Pulse",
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
                                modifier = Modifier.width(110.dp)
                            )
                        }
                    }
                }

                // Save Button
                GradientPrimaryButton(
                    text = "Save BMI & Pulse Health Log",
                    onClick = {
                        isScanningPulse = false
                        repository.updateHeightAndWeight(weightKg, heightCm)
                        repository.logHeartRate(
                            bpm = currentBpm,
                            activityType = selectedActivity,
                            stepsDuringSession = sessionSteps,
                            durationSeconds = elapsedSeconds,
                            hrvMs = currentHrvMs,
                            recoveryStatus = if (currentHrvMs > 0) currentRecovery else ""
                        )
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
