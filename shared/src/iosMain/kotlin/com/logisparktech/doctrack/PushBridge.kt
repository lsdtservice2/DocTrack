package com.logisparktech.doctrack

import com.logisparktech.doctrack.core.push.PushMessageHandler
import com.logisparktech.doctrack.core.push.PushPayload
import com.logisparktech.doctrack.core.push.PushRegistrar
import com.logisparktech.doctrack.core.push.pushData
import com.logisparktech.doctrack.di.APP_SCOPE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatform
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

// Called from Swift (iosApp/iosApp/AppDelegate.swift) as PushBridgeKt.onPushToken / onRemoteNotification.

/** Firebase gave this install a (new) FCM registration token. */
fun onPushToken(token: String) {
    initDocTrack()
    KoinPlatform.getKoin().get<PushRegistrar>().onNewToken(token)
}

/**
 * A remote notification was delivered to the app (pushes with `content-available`, also in the
 * background). For expiry reminders it syncs, so the document is up to date when the reminder is
 * tapped, then calls [completion] on the main thread with true when the sync completed (Swift
 * reports .newData / .noData to iOS).
 */
fun onRemoteNotification(userInfo: Map<Any?, *>, completion: (Boolean) -> Unit) {
    initDocTrack()
    val koin = KoinPlatform.getKoin()
    when (userInfo.pushData()[PushPayload.KEY_TYPE]) {
        PushPayload.TYPE_DOCUMENT_EXPIRY -> koin.get<CoroutineScope>(APP_SCOPE).launch {
            val done = koin.get<PushMessageHandler>().syncNow()
            dispatch_async(dispatch_get_main_queue()) { completion(done) }
        }
        else -> completion(false)
    }
}
