package com.eva.ai

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

fun android.content.Context.evaApp(): EvaApp = applicationContext as EvaApp

class EvaApp : Application() {
    lateinit var locator: ServiceLocator
        private set

    override fun onCreate() {
        super.onCreate()
        locator = ServiceLocator(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_REMINDERS, "Reminders", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_WAKE, "Hey EVA listening", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_WAKE_ALERT, "Hey EVA activated", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_OVERLAY, "EVA floating orb", NotificationManager.IMPORTANCE_LOW))
    }

    companion object {
        const val CH_REMINDERS = "eva_reminders"
        const val CH_WAKE = "eva_wake"
        const val CH_WAKE_ALERT = "eva_wake_alert"
        const val CH_OVERLAY = "eva_overlay"
    }
}
