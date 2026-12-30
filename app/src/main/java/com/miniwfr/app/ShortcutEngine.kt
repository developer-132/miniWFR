package com.miniwfr.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Base64
import androidx.core.app.NotificationCompat
import com.dd.plist.NSArray
import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.NSObject
import com.dd.plist.NSString
import com.dd.plist.PropertyListParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class ShortcutEngine(
    private val context: Context,
    private val log: (String) -> Unit
) {
    private val namedVariables = mutableMapOf<String, Any?>()
    private val magicVariables = mutableMapOf<String, Any?>()
    private var currentInput: Any? = null

    /** Extracts the bplist00 payload, including from signed .shortcut files. */
    fun parseBytes(rawBytes: ByteArray): NSDictionary {
        val magic = byteArrayOf(
            0x62, 0x70, 0x6C, 0x69, 0x73, 0x74, 0x30, 0x30
        ) // "bplist00"

        val startIndex = indexOfBytes(rawBytes, magic)
        val plistBytes = if (startIndex > 0) {
            log("Stripped ${startIndex}-byte signature wrapper.")
            rawBytes.copyOfRange(startIndex, rawBytes.size)
        } else {
            rawBytes
        }

        return PropertyListParser.parse(plistBytes) as? NSDictionary
            ?: throw IllegalArgumentException("Invalid shortcut root dictionary.")
    }

    private fun indexOfBytes(data: ByteArray, pattern: ByteArray): Int {
        if (pattern.isEmpty() || data.size < pattern.size) return -1

        for (i in 0..data.size - pattern.size) {
            var match = true
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) {
                    match = false
                    break
                }
            }
            if (match) return i
        }
        return -1
    }

    suspend fun run(root: NSDictionary, initialInput: Any? = null) {
        namedVariables.clear()
        magicVariables.clear()
        currentInput = initialInput

        val actionsArray = root.objectForKey("WFWorkflowActions") as? NSArray
            ?: throw IllegalArgumentException("Shortcut contains no workflow actions.")

        val actions = (0 until actionsArray.count())
            .mapNotNull { actionsArray.objectAtIndex(it) as? NSDictionary }

        // Map grouped control-flow actions such as If and Repeat.
        val groupMap = mutableMapOf<String, MutableList<Pair<Int, Int>>>()
        actions.forEachIndexed { index, dict ->
            val params =
                dict.objectForKey("WFWorkflowActionParameters") as? NSDictionary
            val groupId = params?.objectForKey("GroupingIdentifier")?.toString()
            val mode =
                (params?.objectForKey("WFControlFlowMode") as? NSNumber)?.intValue()

            if (groupId != null && mode != null) {
                groupMap.getOrPut(groupId) { mutableListOf() }.add(index to mode)
            }
        }

        val repeatCounters = mutableMapOf<String, Int>()
        val repeatMax = mutableMapOf<String, Int>()
        var pc = 0

        while (pc < actions.size) {
            val action = actions[pc]
            val id = action.objectForKey("WFWorkflowActionIdentifier")?.toString().orEmpty()
            val params =
                action.objectForKey("WFWorkflowActionParameters") as? NSDictionary
                    ?: NSDictionary()
            val uuid = params.objectForKey("UUID")?.toString()
            val groupId = params.objectForKey("GroupingIdentifier")?.toString()
            val mode =
                (params.objectForKey("WFControlFlowMode") as? NSNumber)?.intValue() ?: 0

            log("▶ [${pc + 1}/${actions.size}] ${id.removePrefix("is.workflow.actions.")}")

            when (id) {
                "is.workflow.actions.comment",
                "is.workflow.actions.nothing" -> Unit

                "is.workflow.actions.gettext" -> {
                    currentInput = resolveParam(params.objectForKey("WFTextActionText"))
                }

                "is.workflow.actions.number" -> {
                    val number = resolveParam(params.objectForKey("WFNumberActionNumber"))
                    currentInput = number.toDoubleOrNull() ?: 0.0
                }

                "is.workflow.actions.setvariable" -> {
                    val name = resolveParam(params.objectForKey("WFVariableName"))
                    namedVariables[name] = resolveInputOrParam(params.objectForKey("WFInput"))
                }

                "is.workflow.actions.getvariable" -> {
                    val name = resolveParam(params.objectForKey("WFVariable"))
                    currentInput = namedVariables[name] ?: name
                }

                "is.workflow.actions.appendvariable" -> {
                    val name = resolveParam(params.objectForKey("WFVariableName"))
                    val existing = namedVariables[name]?.toString().orEmpty()
                    val addition =
                        resolveInputOrParam(params.objectForKey("WFInput"))?.toString().orEmpty()
                    namedVariables[name] =
                        if (existing.isEmpty()) addition else "$existing\n$addition"
                }

                "is.workflow.actions.text.changecase" -> {
                    val text =
                        resolveInputOrParam(params.objectForKey("text"))?.toString().orEmpty()
                    currentInput = when (resolveParam(params.objectForKey("WFCaseType"))) {
                        "UPPERCASE" -> text.uppercase()
                        "lowercase" -> text.lowercase()
                        "Capitalize Every Word" ->
                            text.split(" ").joinToString(" ") {
                                it.replaceFirstChar(Char::titlecase)
                            }
                        else -> text
                    }
                }

                "is.workflow.actions.text.replace" -> {
                    val text =
                        resolveInputOrParam(params.objectForKey("WFInput"))?.toString().orEmpty()
                    val find = resolveParam(params.objectForKey("WFReplaceTextFind"))
                    val replace = resolveParam(params.objectForKey("WFReplaceTextReplace"))
                    val isRegex =
                        (params.objectForKey("WFReplaceTextRegularExpression") as? NSNumber)
                            ?.boolValue() == true
                    currentInput =
                        if (isRegex) text.replace(Regex(find), replace)
                        else text.replace(find, replace)
                }

                "is.workflow.actions.text.split" -> {
                    val text =
                        resolveInputOrParam(params.objectForKey("text"))?.toString().orEmpty()
                    val separator = when (resolveParam(params.objectForKey("WFTextSeparator"))) {
                        "Spaces" -> " "
                        "Every Character" -> ""
                        "Custom" ->
                            resolveParam(params.objectForKey("WFTextCustomSeparator"))
                        else -> "\n"
                    }
                    currentInput =
                        if (separator.isEmpty()) text.map { it.toString() }
                        else text.split(separator)
                }

                "is.workflow.actions.text.combine" -> {
                    val list = currentInput as? List<*> ?: listOf(currentInput)
                    val separator = when (resolveParam(params.objectForKey("WFTextSeparator"))) {
                        "Spaces" -> " "
                        "Custom" ->
                            resolveParam(params.objectForKey("WFTextCustomSeparator"))
                        else -> "\n"
                    }
                    currentInput = list.joinToString(separator)
                }

                "is.workflow.actions.urlencode" -> {
                    val text =
                        resolveInputOrParam(params.objectForKey("WFInput"))?.toString().orEmpty()
                    val mode = resolveParam(params.objectForKey("WFEncodeMode"))
                    currentInput =
                        if (mode == "Decode") {
                            java.net.URLDecoder.decode(text, "UTF-8")
                        } else {
                            URLEncoder.encode(text, "UTF-8")
                        }
                }

                "is.workflow.actions.base64encode" -> {
                    val text =
                        resolveInputOrParam(params.objectForKey("WFInput"))?.toString().orEmpty()
                    val mode = resolveParam(params.objectForKey("WFEncodeMode"))
                    currentInput =
                        if (mode == "Decode") {
                            String(Base64.decode(text, Base64.DEFAULT))
                        } else {
                            Base64.encodeToString(text.toByteArray(), Base64.NO_WRAP)
                        }
                }

                "is.workflow.actions.math" -> {
                    val a =
                        resolveInputOrParam(params.objectForKey("WFInput"))
                            ?.toString()?.toDoubleOrNull() ?: 0.0
                    val b =
                        resolveParam(params.objectForKey("WFMathOperand"))
                            .toDoubleOrNull() ?: 0.0
                    currentInput = when (resolveParam(params.objectForKey("WFMathOperation"))) {
                        "+" -> a + b
                        "-" -> a - b
                        "×", "*" -> a * b
                        "÷", "/" -> if (b != 0.0) a / b else 0.0
                        else -> a + b
                    }
                }

                "is.workflow.actions.date" -> {
                    currentInput = SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss",
                        Locale.getDefault()
                    ).format(Date())
                }

                "is.workflow.actions.getclipboard" -> {
                    currentInput = readClipboard()
                }

                "is.workflow.actions.setclipboard" -> {
                    val text =
                        resolveInputOrParam(params.objectForKey("WFInput"))?.toString().orEmpty()
                    writeClipboard(text)
                }

                "is.workflow.actions.downloadurl" -> {
                    val urlString =
                        resolveInputOrParam(params.objectForKey("WFURL"))?.toString().orEmpty()
                    val method =
                        resolveParam(params.objectForKey("WFHTTPMethod")).ifEmpty { "GET" }

                    currentInput = withContext(Dispatchers.IO) {
                        val connection =
                            URL(urlString).openConnection() as HttpURLConnection
                        try {
                            connection.requestMethod = method
                            connection.connectTimeout = 10_000
                            connection.readTimeout = 10_000
                            connection.inputStream.bufferedReader().use { it.readText() }
                        } finally {
                            connection.disconnect()
                        }
                    }
                }

                "is.workflow.actions.detect.dictionary" -> {
                    val raw =
                        resolveInputOrParam(params.objectForKey("WFInput"))
                            ?.toString().orEmpty().trim()
                    currentInput =
                        if (raw.startsWith("[")) JSONArray(raw) else JSONObject(raw)
                }

                "is.workflow.actions.getvalueforkey" -> {
                    val key = resolveParam(params.objectForKey("WFDictionaryKey"))
                    val value = resolveInputOrParam(params.objectForKey("WFInput"))
                    currentInput = when (value) {
                        is JSONObject -> value.opt(key)
                        is String -> JSONObject(value).opt(key)
                        else -> null
                    }
                }

                "is.workflow.actions.openurl" -> {
                    val urlString =
                        resolveInputOrParam(params.objectForKey("WFInput"))?.toString().orEmpty()
                    withContext(Dispatchers.Main) {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(urlString))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }

                "is.workflow.actions.openapp" -> {
                    val bundleId = resolveParam(params.objectForKey("WFAppIdentifier"))
                    val androidPackage = mapAppleBundleToAndroid(bundleId)
                    withContext(Dispatchers.Main) {
                        val launchIntent =
                            context.packageManager.getLaunchIntentForPackage(androidPackage)
                        if (launchIntent != null) {
                            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(launchIntent)
                        } else {
                            log("⚠️ App not installed for $bundleId ($androidPackage)")
                        }
                    }
                }

                "is.workflow.actions.alert",
                "is.workflow.actions.showresult" -> {
                    val title =
                        resolveParam(params.objectForKey("WFAlertActionTitle"))
                            .ifEmpty { "miniWFR" }
                    val message =
                        if (id.endsWith("showresult")) {
                            resolveInputOrParam(params.objectForKey("Text"))
                                ?.toString().orEmpty()
                        } else {
                            resolveParam(params.objectForKey("WFAlertActionMessage"))
                        }
                    postNotification(title, message)
                }

                "is.workflow.actions.ask" -> {
                    val prompt =
                        resolveParam(params.objectForKey("WFAskActionPrompt"))
                            .ifEmpty { "Input requested by shortcut" }
                    val defaultValue =
                        resolveParam(params.objectForKey("WFAskActionDefaultAnswer"))
                    log("⚠️ $prompt. Headless mode uses the shortcut's default answer.")
                    currentInput = defaultValue
                }

                "is.workflow.actions.notification" -> {
                    val title =
                        resolveParam(params.objectForKey("WFNotificationActionTitle"))
                            .ifEmpty { "miniWFR" }
                    val body =
                        resolveParam(params.objectForKey("WFNotificationActionBody"))
                            .ifEmpty { currentInput?.toString().orEmpty() }
                    postNotification(title, body)
                }

                "is.workflow.actions.conditional" -> {
                    if (groupId != null) {
                        val branches = groupMap[groupId].orEmpty()
                        val elseIndex = branches.firstOrNull { it.second == 1 }?.first
                        val endIndex = branches.firstOrNull { it.second == 2 }?.first ?: pc

                        when (mode) {
                            0 -> {
                                val conditionCode =
                                    (params.objectForKey("WFCondition") as? NSNumber)
                                        ?.intValue() ?: 4
                                val rhs =
                                    resolveParam(params.objectForKey("WFConditionalActionString"))
                                val lhs =
                                    resolveInputOrParam(params.objectForKey("WFInput"))
                                        ?.toString().orEmpty()

                                if (!evaluateCondition(lhs, conditionCode, rhs)) {
                                    pc = elseIndex ?: endIndex
                                }
                            }

                            1 -> pc = endIndex
                        }
                    }
                }

                "is.workflow.actions.repeat.count" -> {
                    if (groupId != null) {
                        val branches = groupMap[groupId].orEmpty()
                        val startIndex =
                            branches.firstOrNull { it.second == 0 }?.first ?: pc
                        val endIndex =
                            branches.firstOrNull { it.second == 2 }?.first ?: pc

                        if (mode == 0) {
                            val count =
                                resolveParam(params.objectForKey("WFRepeatCount"))
                                    .toIntOrNull() ?: 1
                            repeatMax[groupId] = count
                            repeatCounters[groupId] = 1
                            currentInput = 1
                            if (count <= 0) pc = endIndex
                        } else if (mode == 2) {
                            val current = (repeatCounters[groupId] ?: 1) + 1
                            val max = repeatMax[groupId] ?: 1
                            if (current <= max) {
                                repeatCounters[groupId] = current
                                currentInput = current
                                pc = startIndex
                            }
                        }
                    }
                }

                "is.workflow.actions.exit" -> {
                    log("⏹ Shortcut exited early.")
                    break
                }

                else -> log("⚠️ Unsupported action skipped: $id")
            }

            if (uuid != null) {
                magicVariables[uuid] = currentInput
            }
            pc++
        }

        log("✅ Finished! Final output: ${currentInput ?: "(none)"}")
    }

    private suspend fun readClipboard(): String {
        return try {
            withContext(Dispatchers.Main) {
                val manager =
                    context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                manager.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            }
        } catch (error: Exception) {
            log("⚠️ Clipboard read unavailable: ${error.message}")
            ""
        }
    }

    private suspend fun writeClipboard(text: String) {
        try {
            withContext(Dispatchers.Main) {
                val manager =
                    context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                manager.setPrimaryClip(ClipData.newPlainText("miniWFR", text))
            }
        } catch (error: Exception) {
            log("⚠️ Clipboard write failed: ${error.message}")
        }
    }

    private fun evaluateCondition(
        lhs: String,
        conditionCode: Int,
        rhs: String
    ): Boolean {
        return when (conditionCode) {
            4 -> lhs == rhs
            5 -> lhs != rhs
            99 -> lhs.contains(rhs, ignoreCase = true)
            999 -> !lhs.contains(rhs, ignoreCase = true)
            8 -> lhs.startsWith(rhs, ignoreCase = true)
            9 -> lhs.endsWith(rhs, ignoreCase = true)
            0 -> (lhs.toDoubleOrNull() ?: 0.0) < (rhs.toDoubleOrNull() ?: 0.0)
            2 -> (lhs.toDoubleOrNull() ?: 0.0) > (rhs.toDoubleOrNull() ?: 0.0)
            100 -> lhs.isNotEmpty()
            101 -> lhs.isEmpty()
            else -> lhs.contains(rhs, ignoreCase = true)
        }
    }

    private fun resolveInputOrParam(obj: NSObject?): Any? {
        if (obj == null) return currentInput
        val resolved = resolveParam(obj)
        return resolved.ifEmpty { currentInput }
    }

    private fun resolveParam(obj: NSObject?): String {
        if (obj == null) return ""
        if (obj is NSString || obj is NSNumber) return obj.toString()

        if (obj is NSDictionary) {
            val valueDict =
                obj.objectForKey("Value") as? NSDictionary ?: return obj.toString()
            val attachments =
                valueDict.objectForKey("attachmentsByRange") as? NSDictionary
            val rawString = valueDict.objectForKey("string")?.toString()

            if (rawString != null && attachments != null) {
                var result: String = rawString
                for (key in attachments.allKeys()) {
                    val attachment = attachments.objectForKey(key) as? NSDictionary
                    val value = resolveVariableDict(attachment)
                    result = result.replace("\uFFFC", value)
                }
                return result
            }

            return resolveVariableDict(valueDict)
        }

        return obj.toString()
    }

    private fun resolveVariableDict(dict: NSDictionary?): String {
        if (dict == null) return ""

        return when (dict.objectForKey("Type")?.toString()) {
            "ExtensionInput" -> currentInput?.toString().orEmpty()

            "Variable" -> {
                val name =
                    dict.objectForKey("VariableName")?.toString().orEmpty()
                namedVariables[name]?.toString().orEmpty()
            }

            "ActionOutput" -> {
                val outputUuid =
                    dict.objectForKey("OutputUUID")?.toString().orEmpty()
                magicVariables[outputUuid]?.toString().orEmpty()
            }

            "CurrentDate" -> SimpleDateFormat(
                "yyyy-MM-dd HH:mm",
                Locale.getDefault()
            ).format(Date())

            // Reading the clipboard from here is synchronous and may be restricted
            // while the service is in the background. Use the explicit clipboard action.
            "Clipboard" -> {
                log("⚠️ Clipboard variable is unavailable in headless mode.")
                ""
            }

            else -> dict.objectForKey("string")?.toString() ?: ""
        }
    }

    private fun mapAppleBundleToAndroid(bundleId: String): String {
        return when (bundleId) {
            "com.spotify.client" -> "com.spotify.music"
            "com.google.ios.youtube" -> "com.google.android.youtube"
            "com.atebits.Tweetie2" -> "com.twitter.android"
            "com.burbn.instagram" -> "com.instagram.android"
            "net.whatsapp.WhatsApp" -> "com.whatsapp"
            "ph.telegra.Telegraph" -> "org.telegram.messenger"
            "com.hammerandchisel.discord" -> "com.discord"
            "com.reddit.Reddit" -> "com.reddit.frontpage"
            "com.apple.mobilesafari" -> "com.sec.android.app.sbrowser"
            else -> bundleId
        }
    }

    private fun postNotification(title: String, body: String) {
        try {
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "miniwfr_alerts"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId,
                    "miniWFR Alerts",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                manager.createNotificationChannel(channel)
            }

            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .build()

            manager.notify(UUID.randomUUID().hashCode(), notification)
        } catch (error: Exception) {
            log("⚠️ Could not show notification: ${error.message}")
        }
    }
}