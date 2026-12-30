package com.miniwfr.app

import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

interface ShortcutInteraction {
    suspend fun alert(title: String, message: String)
    suspend fun askText(prompt: String, defaultValue: String = ""): String
    suspend fun choose(prompt: String, items: List<String>, title: String = "Choose"): Int
    suspend fun pickImage(): String?
    suspend fun takePhoto(): String?
    suspend fun takeVideo(): String?
}

sealed class InteractionRequest {
    data class Alert(val title: String, val message: String) : InteractionRequest()
    data class Ask(val prompt: String, val defaultValue: String) : InteractionRequest()
    data class Choose(val title: String, val prompt: String, val items: List<String>) :
        InteractionRequest()
    data object PickImage : InteractionRequest()
    data object TakePhoto : InteractionRequest()
    data object TakeVideo : InteractionRequest()
}

object ShortcutInteractionHub : ShortcutInteraction {
    private var activityRef: WeakReference<MainActivity>? = null
    var pending: InteractionRequest? = null
        private set

    fun bind(activity: MainActivity) {
        activityRef = WeakReference(activity)
        pending?.let(activity::showInteraction)
    }

    fun unbind(activity: MainActivity) {
        if (activityRef?.get() === activity) activityRef = null
    }

    fun complete(value: Any?) {
        val deferred = activeDeferred
        activeDeferred = null
        pending = null
        deferred?.resume(value)
    }

    fun cancel(message: String = "Shortcut UI interaction cancelled") {
        val deferred = activeDeferred
        activeDeferred = null
        pending = null
        deferred?.resumeWithException(IllegalStateException(message))
    }

    private var activeDeferred: kotlin.coroutines.Continuation<Any?>? = null

    private suspend fun request(request: InteractionRequest): Any? =
        suspendCancellableCoroutine { continuation ->
            activeDeferred = continuation
            pending = request
            val activity = activityRef?.get()
            if (activity == null) {
                cancel("miniWFR UI is not available")
            } else {
                activity.showInteraction(request)
            }
            continuation.invokeOnCancellation {
                if (activeDeferred === continuation) {
                    activeDeferred = null
                    pending = null
                }
            }
        }

    override suspend fun alert(title: String, message: String) {
        request(InteractionRequest.Alert(title, message))
    }

    override suspend fun askText(prompt: String, defaultValue: String): String =
        request(InteractionRequest.Ask(prompt, defaultValue))?.toString().orEmpty()

    override suspend fun choose(prompt: String, items: List<String>, title: String): Int =
        (request(InteractionRequest.Choose(title, prompt, items)) as? Int) ?: -1

    override suspend fun pickImage(): String? =
        request(InteractionRequest.PickImage)?.toString()

    override suspend fun takePhoto(): String? =
        request(InteractionRequest.TakePhoto)?.toString()

    override suspend fun takeVideo(): String? =
        request(InteractionRequest.TakeVideo)?.toString()
}
