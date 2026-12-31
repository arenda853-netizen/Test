package com.smartclicker.app.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.smartclicker.app.MainActivity
import com.smartclicker.app.R
import com.smartclicker.app.service.FloatingOverlayService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NotificationHelper @Inject constructor(@ApplicationContext private val context: Context) {
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    fun ensureChannel() {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
    }

    fun buildForegroundNotification(): Notification {
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            context, 1,
            Intent(context, FloatingOverlayService::class.java)
                .setAction(FloatingOverlayService.ACTION_STOP_EVERYTHING),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.fgs_notification_title))
            .setContentText(context.getString(R.string.fgs_notification_text))
            .setContentIntent(open)
            .addAction(0, context.getString(R.string.stop_action), stop)
            .setOngoing(true)
            .build()
    }

    fun showErrorNotification(title: String, text: String) {
        ensureChannel()
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(2002, n) }
    }

    private companion object { const val CHANNEL = "clicker" }
}
