package com.miniwfr.app

import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    private var pendingCaptureUri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentLayout()
        ShortcutInteractionHub.bind(this)

        val uris = collectSharedUris(intent)

        if (uris.isNotEmpty()) {
            Intent(this, ShortcutService::class.java).apply {
                putParcelableArrayListExtra(ShortcutService.EXTRA_URIS, ArrayList(uris))
                clipData = android.content.ClipData.newUri(
                    contentResolver,
                    "Shortcut files",
                    uris.first()
                ).apply {
                    uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) }
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startForegroundServiceCompat(this)
            }
        } else {
            showIdleScreen()
        }
    }

    override fun onDestroy() {
        ShortcutInteractionHub.unbind(this)
        super.onDestroy()
    }

    private fun setContentLayout(status: String = "miniWFR\nWaiting for shortcut actions...") {
        val root = FrameLayout(this).apply { setPadding(48, 48, 48, 48) }
        val text = TextView(this).apply {
            text = status
            textSize = 18f
        }
        root.addView(text)
        setContentView(root)
    }

    private fun showIdleScreen() {
        AlertDialog.Builder(this)
            .setTitle("miniWFR")
            .setMessage("Open or share an Apple .shortcut file to run it.")
            .setPositiveButton("OK", null)
            .setOnDismissListener { /* Keep the UI available for service interactions. */ }
            .show()
    }

    private fun collectSharedUris(source: Intent?): List<Uri> {
        if (source == null) return emptyList()

        val uris = linkedSetOf<Uri>()
        when (source.action) {
            Intent.ACTION_SEND -> {
                val stream = if (android.os.Build.VERSION.SDK_INT >= 33) {
                    source.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    source.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                }
                stream?.let(uris::add)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val streams = if (android.os.Build.VERSION.SDK_INT >= 33) {
                    source.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    source.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                }
                streams?.let(uris::addAll)
            }
        }

        source.data?.let(uris::add)
        source.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index).uri?.let(uris::add)
            }
        }
        return uris.toList()
    }

    fun showInteraction(request: InteractionRequest) {
        runOnUiThread {
            when (request) {
                is InteractionRequest.Alert -> {
                    AlertDialog.Builder(this)
                        .setTitle(request.title)
                        .setMessage(request.message)
                        .setCancelable(false)
                        .setPositiveButton("OK") { _, _ -> ShortcutInteractionHub.complete(Unit) }
                        .show()
                }
                is InteractionRequest.Ask -> {
                    val input = EditText(this).apply { setText(request.defaultValue) }
                    val container = FrameLayout(this).apply {
                        setPadding(48, 16, 48, 16)
                        addView(input)
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Input")
                        .setMessage(request.prompt)
                        .setView(container)
                        .setCancelable(false)
                        .setNegativeButton("Cancel") { _, _ ->
                            ShortcutInteractionHub.complete(request.defaultValue)
                        }
                        .setPositiveButton("OK") { _, _ ->
                            ShortcutInteractionHub.complete(input.text.toString())
                        }
                        .show()
                }
                is InteractionRequest.Choose -> {
                    showChooseScreen(request)
                }
                InteractionRequest.PickImage -> {
                    startActivityForResult(
                        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "image/*"
                        },
                        2001
                    )
                }
                InteractionRequest.TakePhoto -> {
                    pendingCaptureUri = createMediaUri("image/jpeg", "image")
                    startActivityForResult(
                        Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                            putExtra(MediaStore.EXTRA_OUTPUT, pendingCaptureUri)
                        },
                        2002
                    )
                }
                InteractionRequest.TakeVideo -> {
                    startActivityForResult(Intent(MediaStore.ACTION_VIDEO_CAPTURE), 2003)
                }
            }
        }
    }

    private fun showChooseScreen(request: InteractionRequest.Choose) {
        val padding = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        root.addView(
            TextView(this).apply {
                text = request.title
                textSize = 24f
            }
        )
        if (request.prompt.isNotBlank()) {
            root.addView(
                TextView(this).apply {
                    text = request.prompt
                    textSize = 16f
                    setPadding(0, padding / 2, 0, padding / 2)
                }
            )
        }

        val options = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        request.items.forEachIndexed { index, item ->
            options.addView(
                TextView(this).apply {
                    text = item
                    textSize = 18f
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    minHeight = (56 * resources.displayMetrics.density).toInt()
                    setPadding(padding / 2, 0, padding / 2, 0)
                    isClickable = true
                    isFocusable = true
                    setBackgroundResource(android.R.drawable.list_selector_background)
                    setOnClickListener {
                        setContentLayout("miniWFR\nShortcut is running...")
                        ShortcutInteractionHub.complete(index)
                    }
                }
            )
        }
        root.addView(
            ScrollView(this).apply {
                addView(options)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            }
        )
        root.addView(
            TextView(this).apply {
                text = "Cancel"
                textSize = 16f
                gravity = android.view.Gravity.CENTER
                minHeight = (48 * resources.displayMetrics.density).toInt()
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    setContentLayout("miniWFR\nShortcut is running...")
                    ShortcutInteractionHub.complete(-1)
                }
            }
        )
        setContentView(root)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            2001 -> ShortcutInteractionHub.complete(
                if (resultCode == RESULT_OK) data?.data?.toString() else null
            )
            2002 -> ShortcutInteractionHub.complete(
                if (resultCode == RESULT_OK) pendingCaptureUri?.toString() else null
            )
            2003 -> ShortcutInteractionHub.complete(
                if (resultCode == RESULT_OK) data?.data?.toString() else null
            )
        }
    }

    private fun createMediaUri(mimeType: String, kind: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "miniWFR-$kind-${System.currentTimeMillis()}")
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
        }
        val collection = if (mimeType.startsWith("video")) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        return contentResolver.insert(collection, values)
    }

    private fun startForegroundServiceCompat(serviceIntent: Intent) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }
}