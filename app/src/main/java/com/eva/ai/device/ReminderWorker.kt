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
import com.eva.ai.evaApp
import java.util.concurrent.TimeUnit

/** Fires a local notification at the reminder time. Works fully offline. */
class ReminderWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getLong("id", -1)
        val text = inputData.getString("text") ?: return Result.failure()
        val canNotify = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (canNotify) {
            val open = PendingIntent.getActivity(
                applicationContext, id.toInt(), Intent(applicationContext, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = NotificationCompat.Builder(applicationContext, EvaApp.CH_REMINDERS)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("EVA reminder")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
            applicationContext.getSystemService(NotificationManager::class.java).notify(id.toInt() + 1000, n)
        }
        if (id >= 0) applicationContext.evaApp().locator.db.dao().markReminderDone(id)
        return Result.success()
    }

    companion object {
        /** Note: WorkManager timing is approximate (the OS may delay it a few minutes in Doze / battery saver). */
        fun schedule(ctx: Context, id: Long, text: String, triggerAt: Long) {
            val delay = (triggerAt - System.currentTimeMillis()).coerceAtLeast(0)
            val req = OneTimeWorkRequestBuilder<ReminderWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(workDataOf("id" to id, "text" to text))
                .addTag("reminder_$id")
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("reminder_$id", ExistingWorkPolicy.REPLACE, req)
        }

        fun cancel(ctx: Context, id: Long) {
            WorkManager.getInstance(ctx).cancelUniqueWork("reminder_$id")
        }
    }
}
