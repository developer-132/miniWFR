package com.miniwfr.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.view.KeyEvent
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
    private var interaction: ShortcutInteraction? = null
    private val namedVariables = mutableMapOf<String, Any?>()
    private val magicVariables = mutableMapOf<String, Any?>()
    private var currentInput: Any? = null

    fun setInteraction(handler: ShortcutInteraction) {
        interaction = handler
    }

    private fun ui(): ShortcutInteraction =
        interaction ?: ShortcutInteractionHub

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

                "is.workflow.actions.choosefrommenu" -> {
                    if (groupId != null) {
                        val branches = groupMap[groupId].orEmpty()
                        val endIndex =
                            branches.firstOrNull { it.second == 2 }?.first
                                ?: (pc + 1)

                        if (mode == 0) {
                            val menuItems = params.objectForKey("WFMenuItems") as? NSArray
                            val branchMarkers = branches.filter {
                                it.second == 1 && it.first > pc && it.first < endIndex
                            }
                            val items = menuItems?.let(::resolveMenuItems)
                                .orEmpty()
                                .ifEmpty {
                                    branchMarkers.map { resolveMenuBranchTitle(actions[it.first]) }
                                }
                            val prompt =
                                resolveParam(params.objectForKey("WFMenuPrompt"))
                                    .ifEmpty { "Choose" }
                            val selected = ui().choose(prompt, items)
                            val selectedTitle = items.getOrNull(selected)

                            val selectedMarker = branchMarkers.getOrNull(selected)?.first
                            val normalizedTitle = normalizeMenuTitle(selectedTitle.orEmpty())
                            val matchingBranch = selectedMarker?.takeIf {
                                normalizeMenuTitle(resolveMenuBranchTitle(actions[it])) ==
                                    normalizedTitle
                            } ?: branchMarkers.firstOrNull { (index, _) ->
                                normalizeMenuTitle(resolveMenuBranchTitle(actions[index])) ==
                                    normalizedTitle
                            }?.first

                            val fallbackBranch =
                                branchMarkers.firstOrNull { (index, branchMode) ->
                                    branchMode == 1 &&
                                        resolveMenuBranchTitle(actions[index])
                                            .contains("Other", ignoreCase = true)
                                }?.first

                            pc = when {
                                selected < 0 -> endIndex
                                matchingBranch != null -> matchingBranch
                                selectedMarker != null && selectedMarker < endIndex ->
                                    selectedMarker
                                else -> fallbackBranch ?: endIndex
                            }
                        } else if (mode == 1) {
                            // Branches not chosen are skipped when execution reaches their marker.
                            pc = endIndex
                        }
                    }
                }

                "is.workflow.actions.choosefromlist" -> {
                    val prompt =
                        resolveParam(params.objectForKey("WFChooseFromListActionPrompt"))
                            .ifEmpty { "Choose an item" }
                    val values = resolveInputList(resolveInputOrParam(params.objectForKey("WFInput")))
                    val labels = values.map(::describeListItem)
                    val selected = ui().choose(prompt, labels)
                    currentInput = if (selected >= 0) values.getOrNull(selected) else null
                }

                "is.workflow.actions.dictionary" -> {
                    val dictValue =
                        params.objectForKey("WFItems") as? NSDictionary
                    currentInput = resolveDictionary(dictValue)
                }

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

                "is.workflow.actions.text.match" -> {
                    val pattern =
                        resolveParam(params.objectForKey("WFMatchTextPattern"))
                    val text =
                        resolveInputOrParam(params.objectForKey("text"))?.toString().orEmpty()
                    currentInput = try {
                        Regex(pattern).findAll(text).map { it.value }.toList()
                    } catch (_: Exception) {
                        emptyList<String>()
                    }
                }

                "is.workflow.actions.getitemfromlist" -> {
                    val list = resolveInputList(resolveInputOrParam(params.objectForKey("WFInput")))
                        .ifEmpty { resolveInputList(currentInput) }
                    val index =
                        resolveParam(params.objectForKey("WFItemIndex"))
                            .toIntOrNull()
                            ?: resolveParam(params.objectForKey("WFGetItemFromList"))
                                .toIntOrNull()
                            ?: 0
                    currentInput =
                        if (index >= 0) list.getOrNull(index)
                        else list.lastOrNull()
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
                    val selectedApp = params.objectForKey("WFSelectedApp")
                        ?: params.objectForKey("WFAppIdentifier")
                    val bundleId = if (isAskValue(selectedApp)) {
                        ui().askText("Which app?")
                    } else {
                        resolveParam(selectedApp)
                    }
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

                "is.workflow.actions.searchweb" -> {
                    val queryParam = params.objectForKey("WFInputText")
                    val query = if (isAskValue(queryParam)) {
                        ui().askText("What to search for?")
                    } else {
                        resolveInputOrParam(queryParam)?.toString().orEmpty()
                    }
                    val destination = params.objectForKey("WFSearchWebDestination")
                    val engineName = if (isAskValue(destination)) {
                        ui().askText("Which search engine?", "Google")
                    } else {
                        resolveParam(destination)
                    }
                    val baseUrl = when (engineName.lowercase()) {
                        "bing" -> "https://www.bing.com/search?q="
                        "duckduckgo" -> "https://duckduckgo.com/?q="
                        "yahoo" -> "https://search.yahoo.com/search?p="
                        "brave" -> "https://search.brave.com/search?q="
                        else -> "https://www.google.com/search?q="
                    }
                    withContext(Dispatchers.Main) {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(baseUrl + URLEncoder.encode(query, "UTF-8")))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }

                "is.workflow.actions.showwebpage" -> {
                    val urlParam = params.objectForKey("WFURL")
                    val urlString = if (isAskValue(urlParam)) {
                        ui().askText("What URL?")
                    } else {
                        resolveInputOrParam(urlParam)?.toString().orEmpty()
                    }
                    withContext(Dispatchers.Main) {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(urlString))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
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
                    ui().alert(title, message)
                }

                "is.workflow.actions.ask" -> {
                    val prompt =
                        resolveParam(params.objectForKey("WFAskActionPrompt"))
                            .ifEmpty { "Input requested by shortcut" }
                    val defaultValue =
                        resolveParam(params.objectForKey("WFAskActionDefaultAnswer"))
                    currentInput = ui().askText(prompt, defaultValue)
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

                "is.workflow.actions.selectphoto" -> {
                    currentInput = ui().pickImage()
                }

                "is.workflow.actions.previewdocument" -> {
                    val value =
                        resolveInputOrParam(params.objectForKey("WFInput"))
                            ?.toString().orEmpty()
                    if (value.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(value))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                }

                "is.workflow.actions.filter.contacts" -> {
                    currentInput = readContacts()
                }

                "is.workflow.actions.filter.reminders" -> {
                    currentInput = readReminderEntries()
                }

                "com.apple.mobilephone.call" -> {
                    val contact = resolveInputOrParam(params.objectForKey("WFCallContact"))
                    val phone = (contact as? ContactEntry)?.phone
                        ?: contact?.toString().orEmpty()
                    withContext(Dispatchers.Main) {
                        context.startActivity(
                            Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phone)}"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }

                "is.workflow.actions.sendmessage" -> {
                    val recipient = resolveInputOrParam(params.objectForKey("WFSendMessageActionRecipients"))
                    val phone = (recipient as? ContactEntry)?.phone
                        ?: recipient?.toString().orEmpty()
                    val textParam = params.objectForKey("WFSendMessageContent")
                    val text = if (isAskValue(textParam)) {
                        ui().askText("What to say?")
                    } else {
                        resolveParam(textParam)
                    }
                    withContext(Dispatchers.Main) {
                        context.startActivity(
                            Intent(Intent.ACTION_SENDTO).apply {
                                data = Uri.parse("smsto:${Uri.encode(phone)}")
                                putExtra("sms_body", text)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                    }
                }

                "is.workflow.actions.takephoto" -> {
                    currentInput = ui().takePhoto()
                }

                "is.workflow.actions.takevideo" -> {
                    val qualityParam = params.objectForKey("WFCameraCaptureQuality")
                    if (isAskValue(qualityParam)) ui().askText("What should the quality be?", "High")
                    currentInput = ui().takeVideo()
                }

                "is.workflow.actions.savetocameraroll" -> {
                    val value =
                        resolveInputOrParam(params.objectForKey("WFInput"))?.toString().orEmpty()
                    log("Saved media remains at $value")
                }

                "is.workflow.actions.properties.reminders" -> {
                    val reminder =
                        resolveInputOrParam(params.objectForKey("WFInput"))
                    val property = resolveParam(params.objectForKey("WFContentItemPropertyName"))
                    currentInput = when (reminder) {
                        is ReminderEntry -> when (property) {
                            "Title" -> reminder.title
                            "Notes" -> reminder.notes
                            "Due Date", "Deadline" -> reminder.due
                            else -> reminder.title
                        }
                        else -> reminder?.toString().orEmpty()
                    }
                }

                "is.workflow.actions.pausemusic" -> {
                    sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                }

                "is.workflow.actions.skipback" -> {
                    sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                }

                "is.workflow.actions.skipforward" -> {
                    sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                }

                "is.workflow.actions.setvolume" -> {
                    val volumeParam = params.objectForKey("WFVolume")
                    val volumeText = if (isAskValue(volumeParam)) {
                        ui().askText("How loud?", "50")
                    } else {
                        resolveParam(volumeParam)
                    }
                    val percent =
                        volumeText.toDoubleOrNull()?.let { if (it > 1.0) it else it * 100.0 }
                            ?: 50.0
                    setVolume(percent)
                }

                "is.workflow.actions.getipaddress" -> {
                    val source =
                        resolveParam(params.objectForKey("WFIPAddressSourceOption"))
                    currentInput = if (source == "Local") getLocalIp() else getExternalIp()
                }

                "is.workflow.actions.reboot" -> {
                    val modeParam = params.objectForKey("WFShutdownMode")
                    val mode = if (isAskValue(modeParam)) {
                        ui().askText("What do you want to do?", "Shutdown")
                    } else {
                        resolveParam(modeParam)
                    }
                    log("⚠️ Device power actions are restricted by Android: $mode")
                }

                "is.workflow.actions.waittoreturn" -> {
                    ui().alert(
                        "miniOS Paused",
                        "Return to miniWFR to continue the shortcut."
                    )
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

    private data class ContactEntry(val name: String, val phone: String) {
        override fun toString(): String = name
    }

    private data class ReminderEntry(val title: String, val notes: String, val due: String)
    private data class DictionaryEntry(val label: String, val value: String) {
        override fun toString(): String = value
    }

    private fun resolveMenuBranchTitle(action: NSDictionary): String {
        val params =
            action.objectForKey("WFWorkflowActionParameters") as? NSDictionary
                ?: return ""
        return resolveParam(params.objectForKey("WFMenuItemTitle"))
            .ifEmpty { resolveParam(params.objectForKey("WFMenuItemAttributedTitle")) }
    }

    private fun normalizeMenuTitle(title: String): String =
        title.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

    private fun resolveMenuItems(items: NSArray): List<String> {
        val result = mutableListOf<String>()
        for (index in 0 until items.count()) {
            val item = items.objectAtIndex(index)
            result += when (item) {
                is NSString, is NSNumber -> item.toString()
                is NSDictionary -> resolveParam(
                    item.objectForKey("WFMenuItemTitle")
                        ?: item.objectForKey("WFMenuItemAttributedTitle")
                        ?: item.objectForKey("Title")
                        ?: item.objectForKey("title")
                        ?: item
                )
                else -> item.toString()
            }
        }
        return result
    }

    private fun resolveDictionary(dict: NSDictionary?): Map<String, Any?> {
        if (dict == null) return emptyMap()
        val items = dict.objectForKey("WFDictionaryFieldValueItems") as? NSArray
            ?: return emptyMap()
        val result = mutableMapOf<String, Any?>()
        for (index in 0 until items.count()) {
            val item = items.objectAtIndex(index) as? NSDictionary ?: continue
            val key = resolveParam(item.objectForKey("WFKey"))
            val value = item.objectForKey("WFValue")
            result[key] = resolveParam(value)
        }
        return result
    }

    private fun resolveInputList(input: Any?): List<Any?> {
        return when (input) {
            null -> emptyList()
            is List<*> -> input
            is JSONArray -> (0 until input.length()).map { input.opt(it) }
            is NSArray -> (0 until input.count()).map { input.objectAtIndex(it) }
            is Map<*, *> -> input.entries.map {
                DictionaryEntry(it.key?.toString().orEmpty(), it.value?.toString().orEmpty())
            }
            else -> listOf(input)
        }
    }

    private fun describeListItem(item: Any?): String {
        return when (item) {
            null -> "(empty)"
            is ContactEntry -> item.name
            is ReminderEntry -> item.title
            is DictionaryEntry -> item.label
            is NSDictionary -> {
                val titleKeys = listOf("Name", "Title", "Label")
                titleKeys.firstNotNullOfOrNull { key ->
                    item.objectForKey(key)?.toString()
                } ?: item.toString()
            }
            is JSONObject -> item.optString("title", item.optString("name", item.toString()))
            else -> item.toString()
        }
    }

    private fun isAskValue(obj: NSObject?): Boolean {
        if (obj !is NSDictionary) return false
        val value = obj.objectForKey("Value") as? NSDictionary
        if (value?.objectForKey("Type")?.toString() == "Ask") return true
        return obj.objectForKey("Type")?.toString() == "Ask"
    }

    private fun readContacts(): List<ContactEntry> {
        val result = mutableListOf<ContactEntry>()
        try {
            val cursor = context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
            )
            cursor?.use {
                val nameColumn =
                    it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberColumn =
                    it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (it.moveToNext()) {
                    val name = it.getString(nameColumn)
                    val phone = it.getString(numberColumn)
                    if (!name.isNullOrBlank() && !phone.isNullOrBlank()) {
                        result += ContactEntry(name, phone)
                    }
                }
            }
        } catch (error: Exception) {
            log("⚠️ Could not read contacts: ${error.message}")
        }
        return result
    }

    private fun readReminderEntries(): List<ReminderEntry> {
        val result = mutableListOf<ReminderEntry>()
        try {
            val start = System.currentTimeMillis()
            val end = start + 1000L * 60 * 60 * 24 * 365
            val uri = CalendarContract.Instances.CONTENT_URI
                .buildUpon()
                .appendPath(start.toString())
                .appendPath(end.toString())
                .build()
            val cursor = context.contentResolver.query(
                uri,
                arrayOf(
                    CalendarContract.Instances.TITLE,
                    CalendarContract.Instances.DESCRIPTION,
                    CalendarContract.Instances.BEGIN
                ),
                null,
                null,
                "${CalendarContract.Instances.BEGIN} DESC"
            )
            cursor?.use {
                val titleColumn = it.getColumnIndex(CalendarContract.Instances.TITLE)
                val notesColumn = it.getColumnIndex(CalendarContract.Instances.DESCRIPTION)
                val beginColumn = it.getColumnIndex(CalendarContract.Instances.BEGIN)
                while (it.moveToNext()) {
                    val title = it.getString(titleColumn).orEmpty()
                    val notes = it.getString(notesColumn).orEmpty()
                    val begin = it.getLong(beginColumn)
                    val due = SimpleDateFormat(
                        "yyyy-MM-dd HH:mm",
                        Locale.getDefault()
                    ).format(Date(begin))
                    result += ReminderEntry(title, notes, due)
                }
            }
        } catch (error: Exception) {
            log("⚠️ Could not read calendar reminders: ${error.message}")
        }
        return result
    }

    private fun sendMediaKey(keyCode: Int) {
        val intent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
            putExtra(
                Intent.EXTRA_KEY_EVENT,
                android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_DOWN,
                    keyCode
                )
            )
        }
        context.sendOrderedBroadcast(intent, null)
    }

    private suspend fun setVolume(percent: Double) {
        withContext(Dispatchers.Main) {
            val manager =
                context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val index =
                (manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) *
                    percent.coerceIn(0.0, 100.0) / 100.0).toInt()
            manager.setStreamVolume(
                AudioManager.STREAM_MUSIC,
                index,
                0
            )
        }
    }

    private suspend fun getExternalIp(): String =
        withContext(Dispatchers.IO) {
            try {
                URL("https://api.ipify.org").openStream()
                    .bufferedReader().use { it.readText().trim() }
            } catch (error: Exception) {
                "Unavailable"
            }
        }

    private fun getLocalIp(): String {
        val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
        while (interfaces.hasMoreElements()) {
            val addresses = interfaces.nextElement().inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (!address.isLoopbackAddress && address is java.net.Inet4Address) {
                    return address.hostAddress.orEmpty()
                }
            }
        }
        return "Unavailable"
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
        if (obj is NSDictionary) {
            val valueDict = obj.objectForKey("Value") as? NSDictionary
            if (valueDict?.objectForKey("Type")?.toString() == "ActionOutput") {
                val outputUuid = valueDict.objectForKey("OutputUUID")?.toString().orEmpty()
                return magicVariables[outputUuid]
            }
            if (valueDict?.objectForKey("Type")?.toString() == "Variable") {
                val name =
                    valueDict.objectForKey("VariableName")?.toString().orEmpty()
                return namedVariables[name]
            }
        }
        val resolved = resolveParam(obj)
        return resolved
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
                for (key in attachments.allKeys().sortedBy { attachmentRangeStart(it.toString()) }) {
                    val attachment = attachments.objectForKey(key) as? NSDictionary
                    val value = resolveVariableDict(attachment)
                    result = result.replaceFirst("\uFFFC", value)
                }
                return result
            }

            return resolveVariableDict(valueDict)
        }

        return obj.toString()
    }

    private fun resolveVariableDict(dict: NSDictionary?): String {
        if (dict == null) return ""
        val nestedValue = dict.objectForKey("WFValue") as? NSDictionary
        if (nestedValue != null) {
            return resolveParam(nestedValue)
        }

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

            "CurrentDate" -> {
                val aggrandizements =
                    dict.objectForKey("Aggrandizements") as? NSArray
                var datePattern = "yyyy-MM-dd HH:mm"
                var dateStyle: String? = null
                var timeStyle: String? = null
                aggrandizements?.let {
                    for (index in 0 until it.count()) {
                        val item = it.objectAtIndex(index) as? NSDictionary ?: continue
                        dateStyle = item.objectForKey("WFDateFormatStyle")?.toString()
                            ?: dateStyle
                        timeStyle = item.objectForKey("WFTimeFormatStyle")?.toString()
                            ?: timeStyle
                    }
                }
                datePattern = when (dateStyle) {
                    "Short" -> "M/d/yy"
                    "Long" -> "MMMM d, yyyy"
                    "Relative" -> "yyyy-MM-dd"
                    else -> "yyyy-MM-dd"
                }
                if (timeStyle != null && timeStyle != "None") {
                    datePattern += when (timeStyle) {
                        "Short" -> " h:mm a"
                        "Medium", "Long" -> " hh:mm:ss a"
                        else -> " HH:mm"
                    }
                }
                SimpleDateFormat(datePattern, Locale.getDefault()).format(Date())
            }

            "DeviceDetails" -> {
                val property = dict.objectForKey("PropertyName")?.toString()
                when (property) {
                    "Name" -> android.provider.Settings.Global.getString(
                        context.contentResolver,
                        "device_name"
                    ).orEmpty()
                    "Device Model" -> Build.MODEL
                    "OS" -> "Android"
                    "System Version" -> Build.VERSION.RELEASE
                    "System Build Number" -> Build.DISPLAY
                    else -> Build.MODEL
                }
            }

            "Ask" -> ""

            // Reading the clipboard from here is synchronous and may be restricted
            // while the service is in the background. Use the explicit clipboard action.
            "Clipboard" -> {
                log("⚠️ Clipboard variable is unavailable in headless mode.")
                ""
            }

            else -> dict.objectForKey("string")?.toString() ?: ""
        }
    }

    private fun attachmentRangeStart(key: String): Int =
        Regex("\\d+").find(key)?.value?.toIntOrNull() ?: Int.MAX_VALUE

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