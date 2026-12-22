package com.fitpulse.ai.data

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.fitpulse.ai.MainActivity
import com.fitpulse.ai.R
import com.fitpulse.ai.data.model.ReminderSettings
import com.fitpulse.ai.data.model.UserProfile
import java.util.Calendar
import kotlin.math.roundToInt

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val type = intent.getStringExtra("reminder_type") ?: "daily_summary"
        val (title, body) = when (type) {
            "water" -> "Hydration Check 💧" to "Drink 250 ml of water to stay on track with your recovery target."
            "workout" -> "Time to Train! 💪" to "Your FitPanda workout is ready. Let's build momentum today!"
            else -> buildDailySummaryContent(context)
        }

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "fitpulse_reminders"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "FitPanda Daily Updates & Reminders",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            manager.createNotificationChannel(channel)
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            type.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()

        manager.notify(type.hashCode(), notification)
    }

    private fun buildDailySummaryContent(context: Context): Pair<String, String> {
        val db = LocalDatabase(context.applicationContext)
        val today = LocalDatabase.todayDateKey()
        val steps = db.loadDailySteps(today)
        val profile = db.loadUserProfile() ?: UserProfile()
        val strideMeters = ((profile.heightCm * 0.415f) / 100f).coerceIn(0.55f, 0.95f)
        val distanceKm = (steps * strideMeters) / 1000f
        val stepCalories = (distanceKm * profile.weightKg * 0.72f).roundToInt()

        val plan = db.loadNutritionPlan()
        val waterLiters = (plan?.currentWaterMl ?: 0) / 1000f
        val latestHr = db.loadHeartRateLogs().firstOrNull()

        val parts = mutableListOf(
            "Steps: $steps ($stepCalories kcal • ${String.format("%.1f", distanceKm)} km)",
            "Water: ${String.format("%.1f", waterLiters)}L"
        )
        if (latestHr != null) {
            parts.add("Last HR: ${latestHr.bpm} BPM (${latestHr.zoneLabel})")
        }
        return "FitPanda Daily Update 🐼" to parts.joinToString(" • ")
    }
}

object ReminderScheduler {
    private const val REQ_WORKOUT = 1001
    private const val REQ_WATER = 1002
    private const val REQ_DAILY_SUMMARY = 1003

    fun applySettings(context: Context, settings: ReminderSettings) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        scheduleDailyAlarm(
            context = context,
            alarmManager = alarmManager,
            requestCode = REQ_WORKOUT,
            type = "workout",
            enabled = settings.workoutReminderEnabled,
            hour = settings.workoutReminderHour,
            minute = settings.workoutReminderMinute
        )

        scheduleDailyAlarm(
            context = context,
            alarmManager = alarmManager,
            requestCode = REQ_DAILY_SUMMARY,
            type = "daily_summary",
            enabled = settings.dailySummaryEnabled,
            hour = settings.dailySummaryHour,
            minute = settings.dailySummaryMinute
        )

        val waterIntent = PendingIntent.getBroadcast(
            context,
            REQ_WATER,
            Intent(context, ReminderReceiver::class.java).putExtra("reminder_type", "water"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (settings.waterReminderEnabled) {
            val startAt = System.currentTimeMillis() + (2 * 60 * 60 * 1000L)
            alarmManager.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                startAt,
                2 * 60 * 60 * 1000L,
                waterIntent
            )
        } else {
            alarmManager.cancel(waterIntent)
        }
    }

    fun sendDailyUpdateNow(context: Context) {
        val intent = Intent(context, ReminderReceiver::class.java)
            .putExtra("reminder_type", "daily_summary")
        ReminderReceiver().onReceive(context, intent)
    }

    private fun scheduleDailyAlarm(
        context: Context,
        alarmManager: AlarmManager,
        requestCode: Int,
        type: String,
        enabled: Boolean,
        hour: Int,
        minute: Int
    ) {
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, ReminderReceiver::class.java).putExtra("reminder_type", type),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (enabled) {
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) {
                    add(Calendar.DAY_OF_YEAR, 1)
                }
            }
            alarmManager.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                cal.timeInMillis,
                AlarmManager.INTERVAL_DAY,
                pendingIntent
            )
        } else {
            alarmManager.cancel(pendingIntent)
        }
    }
}
