package com.miniwfr.app

import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.dd.plist.NSArray
import com.dd.plist.NSDictionary
import com.dd.plist.PropertyListParser

class MainActivity : AppCompatActivity() {

    private lateinit var logView: TextView

    private val pickFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { parseShortcut(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }

        val btn = Button(this).apply {
            text = "Open .shortcut File"
            setOnClickListener { pickFile.launch("*/*") }
        }

        logView = TextView(this).apply {
            text = "miniWFR ready. Pick a .shortcut file to inspect its actions."
            setPadding(0, 32, 0, 0)
        }

        val scroll = ScrollView(this).apply { addView(logView) }
        layout.addView(btn)
        layout.addView(scroll)
        setContentView(layout)
    }

    private fun parseShortcut(uri: Uri) {
        try {
            contentResolver.openInputStream(uri)?.use { stream ->
                val root = PropertyListParser.parse(stream) as? NSDictionary
                val actions = root?.objectForKey("WFWorkflowActions") as? NSArray
                if (actions == null) {
                    logView.text = "No WFWorkflowActions found."
                    return
                }
                val sb = StringBuilder("Found ${actions.count()} actions:\n\n")
                for (i in 0 until actions.count()) {
                    val action = actions.objectAtIndex(i) as? NSDictionary
                    val id = action?.objectForKey("WFWorkflowActionIdentifier")?.toString() ?: "Unknown"
                    sb.append("${i + 1}. $id\n")
                }
                logView.text = sb.toString()
            }
        } catch (e: Exception) {
            logView.text = "Error reading file (may be iOS 15+ signed): ${e.message}"
        }
    }
}
