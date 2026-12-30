package com.miniwfr.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uris = mutableListOf<Uri>()

        if (intent?.action == Intent.ACTION_SEND) {
            val sharedUri = if (android.os.Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            sharedUri?.let(uris::add)
        } else {
            intent?.data?.let(uris::add)
        }

        if (uris.isNotEmpty()) {
            Intent(this, ShortcutService::class.java).apply {
                putParcelableArrayListExtra(ShortcutService.EXTRA_URIS, ArrayList(uris))
                startForegroundServiceCompat(this)
            }
        }

        finish()
    }

    private fun startForegroundServiceCompat(serviceIntent: Intent) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }
}