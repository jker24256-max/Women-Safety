package com.example.safestep

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class NearbyAlertMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PENDING_FCM_TOKEN_KEY, token)
            .apply()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        if (message.data["type"] != NEARBY_EMERGENCY_TYPE) return

        val latitude = message.data["latitude"]?.toDoubleOrNull() ?: return
        val longitude = message.data["longitude"]?.toDoubleOrNull() ?: return
        val expiresAt = message.data["expiresAt"]?.toLongOrNull() ?: return
        if (System.currentTimeMillis() > expiresAt) return

        showEmergencyNotification(
            message.data["mapUrl"] ?: "https://maps.google.com/?q=$latitude,$longitude",
            message.data["title"] ?: "Nearby Panchii emergency",
            message.data["body"] ?: "An opted-in person nearby needs help."
        )
    }

    private fun showEmergencyNotification(mapUrl: String, title: String, body: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Nearby emergency alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts from nearby people who opted in to Panchii"
                }
            )
        }

        val mapIntent = Intent(Intent.ACTION_VIEW, Uri.parse(mapUrl))
        val pendingIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            mapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    private companion object {
        const val PREFERENCES_NAME = "safestep_preferences"
        const val PENDING_FCM_TOKEN_KEY = "pending_fcm_token"
        const val CHANNEL_ID = "nearby_emergency_alerts"
        const val NEARBY_EMERGENCY_TYPE = "nearby_emergency"
        const val NOTIFICATION_ID = 2101
    }
}
