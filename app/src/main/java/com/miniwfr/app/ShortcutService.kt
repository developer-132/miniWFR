package com.miniwfr.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*

class ShortcutService : Service() {
    companion object {
        const val EXTRA_URIS = "extra_uris"
        private const val CHANNEL_ID = "shortcut_execution"
        private const val NOTIFICATION_ID = 1001
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var running = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val uris = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableArrayListExtra<Uri>(EXTRA_URIS)
        }.orEmpty()

        if (uris.isNotEmpty()) {
            startForeground(NOTIFICATION_ID, runningNotification("Starting shortcut"))
            runShortcut(uris.first(), startId)
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun runShortcut(uri: Uri, startId: Int) {
        if (running) return

        running = true
        scope.launch {
            try {
                updateNotification("Opening shortcut")
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Could not read shortcut file")

                val engine = ShortcutEngine(applicationContext) { message ->
                    updateNotification(message)
                }.apply {
                    setInteraction(ShortcutInteractionHub)
                }

                val root = engine.parseBytes(bytes)
                engine.run(root)
                updateNotification("Shortcut finished")
            } catch (error: Exception) {
                updateNotification("Error: ${error.message}")
            } finally {
                running = false
                delay(1500)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Shortcut execution",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
    }

    private fun runningNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("miniWFR")
            .setContentText(text)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, runningNotification(text))
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}