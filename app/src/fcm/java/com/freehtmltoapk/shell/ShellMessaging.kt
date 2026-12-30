package com.freehtmltoapk.shell

import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Messages from Firebase Cloud Messaging. Free HTML to APK sends them DATA-ONLY ([RichPush]), so they always come
 * here, app open or closed, and the app draws them itself ([PushTray]): every layout, button and rule works the same
 * either way. A plain notification message from another sender (the Firebase console) is shown as a standard one.
 */
class ShellMessaging : FirebaseMessagingService() {

    override fun onCreate() {
        // The app's process may have been started just for this message: Firebase is set up from the app's own
        // config (these apps have no google-services.json and no FirebaseInitProvider).
        runCatching {
            if (FirebaseApp.getApps(this).isEmpty()) PushManager.optionsOf(ShellConfig.load(applicationContext).push)?.let { FirebaseApp.initializeApp(applicationContext, it) }
        }
        super.onCreate()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        // A silent "update now" from the owner's Publish (remote update): look at once, show nothing.
        if (data["fhta_update"] != null) {
            runCatching { RemoteUpdate.checkSoon(applicationContext, ShellConfig.load(applicationContext).update, force = true) }
            if (message.notification == null && data["p_v"] == null) return
        }
        val id = message.messageId ?: System.currentTimeMillis().toString()
        if (data["p_v"] != null) { runCatching { PushTray.handle(applicationContext, data, id) }; return }
        // Someone else's plain message (the Firebase console): the standard layout.
        val n = message.notification
        val title = n?.title ?: data["title"] ?: return
        val plain = HashMap(data).apply {
            put("p_v", "1"); put("p_id", id); put("p_title", title); put("p_body", n?.body ?: data["body"].orEmpty())
            (data["url"] ?: data["link"])?.let { put("p_url", it) }
        }
        runCatching { PushTray.handle(applicationContext, plain, id) }
    }

    // Topics belong to the installation; a new token keeps them, so nothing needs to be sent anywhere.
    override fun onNewToken(token: String) = Unit

    companion object {
        const val CHANNEL = PushTray.CH_NORMAL
        internal const val X = "fhta_x_"
        internal const val X_ID = X + "id"
        internal const val X_TITLE = X + "title"
        internal const val X_BODY = X + "body"

        fun channel(context: android.content.Context) = PushTray.channels(context)
    }
}
