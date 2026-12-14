package com.example.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.AppRuntimeContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground Service keeping the offline HTTP TTS server (`http://127.0.0.1:1212`) alive
 * while companion apps such as Sae Core or local scripts stream speech in the background.
 */
class LocalTtsServerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServerAndService()
            return START_NOT_STICKY
        }

        val bindAllOverride = if (intent?.hasExtra(EXTRA_BIND_ALL) == true) {
            intent.getBooleanExtra(EXTRA_BIND_ALL, false)
        } else {
            null
        }

        val initialNotification = buildNotification("Starting offline TTS server on port 1212...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        val container = AppRuntimeContainer.get(applicationContext)
        serviceScope.launch {
            val result = container.startHttpServer(bindAllOverride)
            val nm = getSystemService(NotificationManager::class.java)
            result.onSuccess { status ->
                nm?.notify(
                    NOTIFICATION_ID,
                    buildNotification("Listening on ${status.displayEndpoint} • ${status.activeVoiceLabel}"),
                )
            }.onFailure { err ->
                nm?.notify(
                    NOTIFICATION_ID,
                    buildNotification("Failed to start server: ${err.message ?: "Port 1212 busy"}"),
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }

        return START_STICKY
    }

    private fun stopServerAndService() {
        val container = AppRuntimeContainer.get(applicationContext)
        serviceScope.launch {
            container.stopHttpServer()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Local TTS HTTP Server",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Keeps the local offline HTTP TTS streaming endpoint active on port 1212"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            100,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, LocalTtsServerService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentPendingIntent)
            .addAction(0, "Stop Server", stopPendingIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "local_tts_http_server"
        private const val NOTIFICATION_ID = 1212
        const val ACTION_START = "com.example.server.ACTION_START"
        const val ACTION_STOP = "com.example.server.ACTION_STOP"
        const val EXTRA_BIND_ALL = "extra_bind_all"

        fun start(context: Context, bindAllInterfaces: Boolean? = null) {
            val intent = Intent(context, LocalTtsServerService::class.java).apply {
                action = ACTION_START
                if (bindAllInterfaces != null) {
                    putExtra(EXTRA_BIND_ALL, bindAllInterfaces)
                }
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, LocalTtsServerService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
