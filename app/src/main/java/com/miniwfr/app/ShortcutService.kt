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
    private val pendingUris = ArrayDeque<Uri>()
    private var running = false
    private var latestStartId = 0

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val uris = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableArrayListExtra<Uri>(EXTRA_URIS)
        }.orEmpty()

        if (uris.isNotEmpty()) {
            startForeground(NOTIFICATION_ID, runningNotification("Starting shortcut"))
            pendingUris.addAll(uris)
            runNextShortcut()
        } else if (!running && pendingUris.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(startId)
        }

        return START_NOT_STICKY
    }

    private fun runNextShortcut() {
        if (running) return

        val uri = if (pendingUris.isEmpty()) null else pendingUris.removeFirst()
        if (uri == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(latestStartId)
            return
        }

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
                if (pendingUris.isEmpty()) delay(1500)
                running = false
                if (pendingUris.isNotEmpty()) {
                    runNextShortcut()
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(latestStartId)
                }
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