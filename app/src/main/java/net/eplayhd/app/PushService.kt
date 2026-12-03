package net.eplayhd.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.net.HttpURLConnection
import java.net.URL

class PushService : FirebaseMessagingService() {

    companion object {
        const val PREFS = "eplayhd"
        const val KEY_INBOX = "push_inbox"
        const val KEY_UNREAD = "push_unread"

        /** A saved push: title, body, url, received-at millis. */
        data class SavedPush(val title: String, val body: String, val url: String, val time: Long)

        fun loadInbox(context: Context): List<SavedPush> {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_INBOX, "[]").orEmpty()
            return try {
                val arr = org.json.JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    SavedPush(
                        o.optString("t"), o.optString("b"),
                        o.optString("u"), o.optLong("ts")
                    )
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun clearInbox(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_INBOX).putInt(KEY_UNREAD, 0).apply()
        }

        fun markRead(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_UNREAD, 0).apply()
        }

        fun savePush(context: Context, title: String, body: String, url: String) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val list = loadInbox(context).toMutableList()
            list.add(
                0,
                SavedPush(title, body, url, System.currentTimeMillis())
            )
            val arr = org.json.JSONArray()
            list.take(50).forEach { p ->
                arr.put(
                    org.json.JSONObject().apply {
                        put("t", p.title); put("b", p.body)
                        put("u", p.url); put("ts", p.time)
                    }
                )
            }
            prefs.edit()
                .putString(KEY_INBOX, arr.toString())
                .putInt(KEY_UNREAD, prefs.getInt(KEY_UNREAD, 0) + 1)
                .apply()
        }
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        DeviceRegistration.register(this, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val title = message.notification?.title ?: message.data["title"] ?: "ePlayHD"
        val body = message.notification?.body ?: message.data["body"] ?: ""
        val url = message.data["url"] ?: message.data["path"] ?: "https://eplayhd.net/"
        // Image: FCM notification image, or the "image" data key the
        // server sends. Either way it is optional — a failed download
        // just means a plain notification, never a crash.
        val imageUrl = message.notification?.imageUrl?.toString()
            ?.takeIf { it.startsWith("https://") }
            ?: message.data["image"]?.takeIf { it.startsWith("https://") }
            ?: ""
        savePush(this, title, body, url)
        showNotification(title, body, url, imageUrl)
    }

    /** Download the notification picture, or null on any failure. */
    private fun downloadBitmap(imageUrl: String): Bitmap? {
        if (imageUrl.isBlank()) return null
        return try {
            val conn = (URL(imageUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
            }
            try {
                if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
                BitmapFactory.decodeStream(conn.inputStream)
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun showNotification(title: String, body: String, url: String, imageUrl: String = "") {
        val channelId = "eplayhd_live"
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "Live matches & updates",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            manager.createNotificationChannel(channel)
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_URL, url)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(pending)
            .setAutoCancel(true)
        val picture = downloadBitmap(imageUrl)
        if (picture != null) {
            builder.setStyle(
                NotificationCompat.BigPictureStyle().bigPicture(picture).setSummaryText(body)
            )
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }
        val notification = builder.build()
        manager.notify(System.currentTimeMillis().toInt(), notification)
    }
}
