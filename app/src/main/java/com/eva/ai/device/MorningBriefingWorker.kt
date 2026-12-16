package com.eva.ai.device

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import com.eva.ai.EvaApp
import com.eva.ai.MainActivity
import com.eva.ai.data.MessageEntity
import com.eva.ai.data.SessionEntity
import com.eva.ai.evaApp
import kotlinx.coroutines.flow.first
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Scheduled daily Morning Briefing background agent (OpenJarvis-style Operative).
 * Gathers live weather, pending reminders, and top headlines, saves them to EVA chat history,
 * posts a rich notification, and reschedules itself for the next morning.
 */
class MorningBriefingWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val loc = applicationContext.evaApp().locator
        val s = loc.settings.flow.first()
        val isManual = inputData.getBoolean("manual", false)

        val summary = buildBriefing(applicationContext, s.briefingCity, s.userName)

        // Save briefing as a session in EVA history so tapping notification lets user read/continue it.
        val now = System.currentTimeMillis()
        val dateLabel = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("d MMM"))
        val sid = loc.db.dao().insertSession(SessionEntity(title = "Morning Briefing · $dateLabel", updatedAt = now, voice = false))
        loc.db.dao().insertMessage(MessageEntity(sessionId = sid, role = "model", text = summary, live = true, ts = now))

        val canNotify = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (canNotify) {
            val open = PendingIntent.getActivity(
                applicationContext, 9001, Intent(applicationContext, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = NotificationCompat.Builder(applicationContext, EvaApp.CH_REMINDERS)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("EVA Morning Briefing")
                .setContentText(summary.lines().firstOrNull().orEmpty())
                .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
            applicationContext.getSystemService(NotificationManager::class.java).notify(9001, n)
        }

        // Reschedule for tomorrow if recurring briefing is still enabled.
        if (!isManual && s.briefingEnabled) {
            scheduleNext(applicationContext, s.briefingHour, s.briefingMinute)
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "eva_morning_briefing"

        suspend fun buildBriefing(ctx: Context, city: String, userName: String): String {
            val loc = ctx.evaApp().locator
            val sb = StringBuilder()
            val greet = if (userName.isNotBlank()) "Good morning, $userName!" else "Good morning!"
            sb.appendLine(greet)

            val reminders = loc.db.dao().upcomingRemindersNow()
            if (reminders.isNotEmpty()) {
                sb.appendLine("\nReminders:")
                reminders.take(4).forEach { sb.appendLine("• ${it.text}") }
            }

            if (loc.isOnlineNow()) {
                runCatching { loc.live.weather(city.ifBlank { "Ahmedabad" }) }.getOrNull()?.let { w ->
                    sb.appendLine("\nWeather:\n$w")
                }
                runCatching { loc.live.news(null) }.getOrNull()?.let { news ->
                    val shortNews = news.lines().take(4).joinToString("\n")
                    sb.appendLine("\n$shortNews")
                }
            } else {
                sb.appendLine("\n(Offline: weather & headlines will load once internet is back.)")
            }
            return sb.toString().trim()
        }

        fun scheduleNext(ctx: Context, hour: Int, minute: Int) {
            val now = ZonedDateTime.now()
            var target = now.withHour(hour.coerceIn(0, 23)).withMinute(minute.coerceIn(0, 59)).withSecond(0).withNano(0)
            if (!target.isAfter(now.plusMinutes(1))) target = target.plusDays(1)
            val delayMs = Duration.between(now, target).toMillis().coerceAtLeast(60_000L)
            val req = OneTimeWorkRequestBuilder<MorningBriefingWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .addTag(WORK_NAME)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        }

        fun runNow(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<MorningBriefingWorker>()
                .setInputData(workDataOf("manual" to true))
                .build()
            WorkManager.getInstance(ctx).enqueue(req)
        }

        fun cancel(ctx: Context) {
            WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME)
        }
    }
}
