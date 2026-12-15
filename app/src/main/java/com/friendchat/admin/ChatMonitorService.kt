package com.friendchat.admin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class ChatMonitorService : Service() {

    companion object {
        private const val SERVICE_CHANNEL_ID = "friend_chat_admin_service"
        private const val ALERT_CHANNEL_ID = "friend_chat_admin_alerts_v2"
        private const val SERVICE_NOTIF_ID = 301
        private const val DB_BASE = "https://my-chat-c6ec1-default-rtdb.asia-southeast1.firebasedatabase.app"
        private const val POLL_INTERVAL_MS = 8000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var isRunning = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            executor.execute {
                try {
                    checkNewMessages()
                } catch (_: Exception) {
                }
            }
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        val notif = buildServiceNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                SERVICE_NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            )
        } else {
            startForeground(SERVICE_NOTIF_ID, notif)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isRunning) {
            isRunning = true
            handler.post(pollRunnable)
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val restartIntent = Intent(applicationContext, BootReceiver::class.java).apply {
            action = "com.friendchat.admin.RESTART_SERVICE"
        }
        sendBroadcast(restartIntent)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacks(pollRunnable)
        val restartIntent = Intent(applicationContext, BootReceiver::class.java).apply {
            action = "com.friendchat.admin.RESTART_SERVICE"
        }
        sendBroadcast(restartIntent)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val serviceChannel = NotificationChannel(
                SERVICE_CHANNEL_ID,
                "Admin Background Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(serviceChannel)

            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val alertChannel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "Friend Chat Admin Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifications for incoming messages in Admin Panel"
                enableLights(true)
                enableVibration(true)
                setSound(soundUri, audioAttrs)
            }
            nm.createNotificationChannel(alertChannel)
        }
    }

    private fun buildServiceNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, SERVICE_CHANNEL_ID)
            .setContentTitle("Friend Chat Admin চালু আছে")
            .setContentText("নতুন মেসেজের জন্য অপেক্ষা করছে...")
            .setSmallIcon(R.drawable.ic_notify)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun fetchChatsJson(): String? {
        val urls = listOf(
            "$DB_BASE/chats.json?orderBy=%22time%22&limitToLast=15",
            "$DB_BASE/chats.json?orderBy=%22%24key%22&limitToLast=15"
        )
        for (rawUrl in urls) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 7000
                    readTimeout = 7000
                }
                if (conn.responseCode in 200..299) {
                    return conn.inputStream.bufferedReader().use { it.readText() }
                }
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    private fun checkNewMessages() {
        val prefs = getSharedPreferences("FriendChatAdminPrefs", Context.MODE_PRIVATE)
        val adminMode = prefs.getString("my_phone", "") ?: ""
        if (adminMode != "ADMIN") return

        val raw = fetchChatsJson() ?: return
        if (raw == "null" || raw.isBlank()) return

        val json = JSONObject(raw)
        val keys = mutableListOf<String>()
        val it = json.keys()
        while (it.hasNext()) {
            keys.add(it.next())
        }
        if (keys.isEmpty()) return
        keys.sort()

        val lastSeenTime = prefs.getLong("last_msg_time", 0L)
        val lastSeenKey = prefs.getString("last_msg_key", "") ?: ""

        var maxTime = lastSeenTime
        var latestKey = lastSeenKey

        if (lastSeenTime == 0L) {
            for (k in keys) {
                val obj = json.optJSONObject(k) ?: continue
                val t = obj.optLong("time", obj.optLong("timestamp", 0L))
                if (t > maxTime) maxTime = t
                latestKey = k
            }
            if (maxTime == 0L) maxTime = System.currentTimeMillis()
            prefs.edit()
                .putLong("last_msg_time", maxTime)
                .putString("last_msg_key", latestKey)
                .apply()
            return
        }

        for (k in keys) {
            val obj = json.optJSONObject(k) ?: continue
            val msgTime = obj.optLong("time", obj.optLong("timestamp", 0L))
            if (msgTime > maxTime) maxTime = msgTime
            if (k > latestKey) latestKey = k

            if (k == lastSeenKey || msgTime <= lastSeenTime) continue
            if (obj.optBoolean("deletedBySender", false)) continue

            val isAdminMsg = obj.optBoolean("isAdmin", false)
            val sender = obj.optString("sender", "User")
            if (isAdminMsg || sender.equals("Admin", ignoreCase = true)) continue

            val to = obj.optString("to", "all").trim()
            val targetPhone = obj.optString("targetPhone", "").trim()
            val targetUserId = obj.optString("targetUserId", "").trim()

            val isForAdminOrPublic =
                to.isEmpty() ||
                to.equals("all", ignoreCase = true) ||
                to.equals("ADMIN_DIRECT", ignoreCase = true) ||
                targetPhone.equals("ADMIN", ignoreCase = true) ||
                targetUserId.equals("ADMIN", ignoreCase = true)

            if (!isForAdminOrPublic) continue

            val type = obj.optString("type", "text")
            val text = if (type == "audio") {
                "🎤 নতুন ভয়েস মেসেজ পাঠিয়েছে"
            } else {
                obj.optString("text", "নতুন মেসেজ")
            }

            val prefix = if (to.equals("ADMIN_DIRECT", ignoreCase = true)) {
                "📩 প্রাইভেট মেসেজ ($sender)"
            } else {
                "💬 $sender"
            }
            showAlertNotification(k.hashCode(), prefix, text)
        }

        prefs.edit()
            .putLong("last_msg_time", maxTime)
            .putString("last_msg_key", latestKey)
            .apply()
    }

    private fun showAlertNotification(notifId: Int, title: String, body: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setSound(soundUri)
            .setContentIntent(pendingIntent)
            .build()

        nm.notify(notifId, notif)
    }
}
