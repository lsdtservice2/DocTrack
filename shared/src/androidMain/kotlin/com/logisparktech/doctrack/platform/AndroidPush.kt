package com.logisparktech.doctrack.platform

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.logisparktech.doctrack.core.push.PushMessageHandler
import com.logisparktech.doctrack.core.push.PushPayload
import com.logisparktech.doctrack.core.push.PushPlatformInfo
import com.logisparktech.doctrack.core.push.PushRegistrar
import com.logisparktech.doctrack.shared.R
import org.koin.mp.KoinPlatform

/** Channel for server-sent pushes (expiry reminders, tests); also the FCM default channel (see the manifest). */
internal const val ALERTS_CHANNEL_ID = "doctrack_alerts"
private const val TAG = "DocTrackPush"

fun ensureAlertsChannel(context: Context, name: String, description: String) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val channel = NotificationChannel(ALERTS_CHANNEL_ID, name, NotificationManager.IMPORTANCE_HIGH).apply {
            this.description = description
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
}

/**
 * Asks Firebase for the current token. Does nothing until google-services.json is added to the
 * app (Firebase is then not initialised), so the app still works without push.
 */
internal fun fetchPushToken(context: Context) {
    if (FirebaseApp.getApps(context).isEmpty()) {
        Log.i(TAG, "Firebase is not configured (no google-services.json); push notifications are off.")
        return
    }
    val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    FirebaseMessaging.getInstance().token
        .addOnSuccessListener { token ->
            // Debug builds only: lets you send a test message from the Firebase console.
            if (debuggable) Log.d(TAG, "FCM token: $token")
            KoinPlatform.getKoin().get<PushRegistrar>().onNewToken(token)
        }
        .addOnFailureListener { Log.w(TAG, "Could not get the FCM token", it) }
}

/** Routes a tap on a server push (FCM puts its data in the launch intent's extras). Returns true when [intent] was one. */
internal fun handlePushIntent(intent: Intent?): Boolean {
    val type = intent?.getStringExtra(PushPayload.KEY_TYPE) ?: return false
    if (type != PushPayload.TYPE_DOCUMENT_EXPIRY && type != PushPayload.TYPE_TEST) return false
    val handler = KoinPlatform.getKoin().get<PushMessageHandler>()
    val remoteId = handler.documentToOpen(
        mapOf(PushPayload.KEY_TYPE to type, PushPayload.KEY_DOCUMENT_ID to intent.getStringExtra(PushPayload.KEY_DOCUMENT_ID).orEmpty())
    )
    listOf(PushPayload.KEY_TYPE, PushPayload.KEY_DOCUMENT_ID, PushPayload.KEY_EXPIRY_DATE, PushPayload.KEY_DAYS_LEFT)
        .forEach(intent::removeExtra)
    remoteId?.let(handler::openDocument)
    return true
}

/**
 * Receives FCM messages. The server's pushes are notification messages: they arrive here only while
 * the app is in the foreground (shown by [showAlert]); in the background Android shows them itself
 * and a tap opens the app with the data as intent extras ([handlePushIntent]).
 */
class DocTrackMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        ensureKoin(applicationContext)
        KoinPlatform.getKoin().get<PushRegistrar>().onNewToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        ensureKoin(applicationContext)
        KoinPlatform.getKoin().get<PushMessageHandler>().onMessage(message.data)
        val notification = message.notification ?: return
        showAlert(
            context = applicationContext,
            key = message.messageId ?: message.data.toString(),
            title = notification.title,
            body = notification.body,
            data = message.data,
        )
    }
}

private fun showAlert(context: Context, key: String, title: String?, body: String?, data: Map<String, String>) {
    if (Build.VERSION.SDK_INT >= 33 &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) return

    val id = key.hashCode()
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
        data.forEach { (k, v) -> putExtra(k, v) }
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
    val content = launch?.let {
        PendingIntent.getActivity(context, id, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
    val notification = NotificationCompat.Builder(context, ALERTS_CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_doctrack)
        .setContentTitle(title)
        .setContentText(body)
        .setStyle(NotificationCompat.BigTextStyle().bigText(body))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(content)
        .build()
    runCatching { NotificationManagerCompat.from(context).notify(PUSH_TAG, id, notification) }
}

private const val PUSH_TAG = "doctrack_push"
