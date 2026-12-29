package com.miniwfr.app

import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var logView: TextView
    private lateinit var engine: ShortcutEngine

    private val pickFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { runShortcutFromUri(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        engine = ShortcutEngine(this) { line ->
            runOnUiThread {
                logView.append("$line\n")
            }
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }

        val btn = Button(this).apply {
            text = "Pick & Run .shortcut File"
            setOnClickListener { pickFile.launch("*/*") }
        }

        logView = TextView(this).apply {
            text = "miniWFR (iOS 17 Engine) ready.\n\n"
            setPadding(0, 32, 0, 0)
        }

        val scroll = ScrollView(this).apply { addView(logView) }
        layout.addView(btn)
        layout.addView(scroll)
        setContentView(layout)

        // Handle .shortcut files opened directly from Samsung My Files / Share Sheet
        intent?.data?.let { runShortcutFromUri(it) }
    }

    private fun runShortcutFromUri(uri: Uri) {
        logView.text = "Loading shortcut...\n"
        lifecycleScope.launch {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Could not read file")
                val root = engine.parseBytes(bytes)
                engine.run(root)
            } catch (e: Exception) {
                logView.append("❌ Error: ${e.message}\n")
            }
        }
    }
}
