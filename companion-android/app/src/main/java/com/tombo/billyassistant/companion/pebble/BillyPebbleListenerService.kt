package com.tombo.billyassistant.companion.pebble

import android.util.Log
import com.tombo.billyassistant.companion.agent.CompanionAgent
import com.tombo.billyassistant.companion.agent.CompanionAgentResult
import com.tombo.billyassistant.companion.agent.GeminiClient
import com.tombo.billyassistant.companion.agent.tools.PluginCatalog
import com.tombo.billyassistant.companion.agent.tools.PluginsCompanionTool
import com.tombo.billyassistant.companion.UpdateCheck
import com.tombo.billyassistant.companion.agent.tools.ClarificationCard
import com.tombo.billyassistant.companion.agent.tools.WatchWeatherCurrent
import com.tombo.billyassistant.companion.agent.tools.WatchImage
import com.tombo.billyassistant.companion.agent.tools.WatchMediaSpec
import com.tombo.billyassistant.companion.agent.tools.shortPickerLabel
import com.tombo.billyassistant.companion.diagnostics.DiagnosticsLog
import com.tombo.billyassistant.companion.diagnostics.ProblemReporter
import com.tombo.billyassistant.companion.navigation.MirrorBridge
import io.rebble.pebblekit2.client.BasePebbleListenerService
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionary
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.ReceiveResult
import io.rebble.pebblekit2.common.model.WatchIdentifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import io.rebble.pebblekit2.common.model.TransmissionResult

private const val CLARIFICATION_DICTATE_OPTION = "Dictate..."

class BillyPebbleListenerService : BasePebbleListenerService() {
    override suspend fun onMessageReceived(
        watchappUUID: UUID,
        data: PebbleDictionary,
        watch: WatchIdentifier,
    ): ReceiveResult {
        if (watchappUUID == PebbleMapsLink.APP_UUID) {
            // Mirror mode: Pebble Maps' notes for Billy, sent out through the watch (CMD_RELAY_OUT)
            PebbleWatchStore(this).saveLastWatch(watch)
            if (data.intValue(PebbleMapsLink.KEY_CMD) == PebbleMapsLink.CMD_RELAY_OUT) {
                MirrorBridge.onPebbleMaps(
                    this,
                    kind = data.intValue(PebbleMapsLink.KEY_NUM) ?: 0,
                    text = data.textValue(PebbleMapsLink.KEY_TEXT).orEmpty(),
                    mode = data.intValue(PebbleMapsLink.KEY_MODE) ?: 0,
                    flags = data.intValue(PebbleMapsLink.KEY_IDX) ?: 0,
                )
            }
            return ReceiveResult.Ack
        }
        if (watchappUUID == FaceLink.APP_UUID) {
            // The AdaptiveInfo watchface asking for the user's Gemini, passed on by the watch. Its other
            // messages are for its own phone code, which hears them too: Ack them all (a Nack from here
            // would reach the watch as a failed send).
            PebbleWatchStore(this).saveLastWatch(watch)
            FaceLink.onAnyMessage(this, data, watch)
            return ReceiveResult.Ack
        }
        if (watchappUUID != BillyPebbleProtocol.APP_UUID) {
            return ReceiveResult.Nack
        }
        PebbleWatchStore(this).saveLastWatch(watch)
        if (BillyPebbleProtocol.companionVersionCode <= 1) {
            BillyPebbleProtocol.companionVersionCode = UpdateCheck.installedVersionCode(this)
        }
        UpdateCheck.checkInBackground(this)

        // Watch-tool relay traffic (see WatchToolRelay). Results complete a
        // pending call; our own bounced requests are ignored.
        data.textValue(BillyPebbleProtocol.JS_TOOL_RESULT)?.let { raw ->
            WatchToolRelayResults.complete(raw)
            return ReceiveResult.Ack
        }
        if (data[BillyPebbleProtocol.JS_TOOL_REQUEST] != null) {
            return ReceiveResult.Ack
        }

        val prompt = data.textValue(BillyPebbleProtocol.PROMPT)
        if (prompt == null) {
            // The watch's settings report (after a change on the watch, its settings page or Billy's Billy tab)
            if (com.tombo.billyassistant.companion.sync.BillyWatchSettings.record(this, data)) {
                return ReceiveResult.Ack
            }
            if (data[BillyPebbleProtocol.WATCH_READY] == null) {
                return ReceiveResult.Ack
            }
            // Billy just opened on the watch: settings changed in the Billy tab can go now.
            com.tombo.billyassistant.companion.sync.BillyWatchSettings.flush(this)
            val sender = DefaultPebbleSender(this)
            try {
                sender.sendAndroidCompanionReady(watch, null)
                val pendingPrompt = PendingWatchPromptStore(this).pop()
                if (pendingPrompt != null) {
                    sender.sendPrompt(pendingPrompt, watch)
                }
            } finally {
                sender.close()
            }
            return ReceiveResult.Ack
        }
        val runtime = data.textValue(BillyPebbleProtocol.ASSISTANT_RUNTIME) ?: RUNTIME_AUTOMATIC
        if (runtime == RUNTIME_COMPANIONLESS) {
            Log.d(TAG, "Ignoring prompt because companionless runtime is selected.")
            return ReceiveResult.Ack
        }
        val promptContext = data.textValue(BillyPebbleProtocol.PROMPT_CONTEXT)
        val watchMediaSpec = promptContext.toWatchMediaSpec()
        val model = com.tombo.billyassistant.companion.settings.SettingsStore(this).effectiveModel(promptContext.geminiModel())
        val threadId = data.textValue(BillyPebbleProtocol.THREAD_ID)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val requestId = data.intValue(BillyPebbleProtocol.ANDROID_REQUEST_ID)

        // Claim the prompt right away so the phone JS runtime stands down.
        // Every prompt is ours: this runtime has every tool, including the
        // watch tools through the relay, so there is no keyword routing.
        val claimSender = DefaultPebbleSender(this)
        try {
            claimSender.sendAndroidCompanionReady(watch, requestId)
        } finally {
            claimSender.close()
        }

        Log.d(TAG, "Answering Billy prompt: $prompt runtime=$runtime model=$model")
        // Acknowledge now and answer in the background. Holding the ack for the
        // whole answer made the watch think the send failed and resend the prompt.
        val key = watch.toString() + ":" + requestId
        val now = System.currentTimeMillis()
        seenRequests.entries.removeIf { now - it.value > 600_000L }
        if (requestId != null && seenRequests.putIfAbsent(key, now) != null) return ReceiveResult.Ack
        val generation = UUID.randomUUID().toString()
        currentRequests[watch.toString()] = generation
        agentScope.launch {
            answerPrompt(prompt, watch, watchMediaSpec, model, threadId, requestId, generation, promptContext.thinkingLevel())
        }
        return ReceiveResult.Ack
    }

    private suspend fun answerPrompt(
        prompt: String,
        watch: WatchIdentifier,
        watchMediaSpec: WatchMediaSpec,
        model: String?,
        threadId: String,
        requestId: Int?,
        generation: String,
        thinkingLevel: String?,
    ) {
        val deadline = android.os.SystemClock.elapsedRealtime() + REMOTE_TIMEOUT_MS
        val checkOwner = {
            if (currentRequests[watch.toString()] != generation) {
                throw CancellationException("Request superseded")
            }
        }
        val checkCurrent = {
            checkOwner()
            if (android.os.SystemClock.elapsedRealtime() > deadline) {
                throw CancellationException("Request expired")
            }
        }
        // An expired request must still be able to deliver its timeout warning.
        val sender = ResponseSender(DefaultPebbleSender(this), requestId, checkOwner)
        // Keep the CPU awake while this turn runs (released in finally; the timeout is a safety net).
        val wakeLock = acquireTurnWakeLock()
        val turnId = DiagnosticsLog.beginTurn(this)
        var outcome = "ok"
        var failure: String? = null
        try {
            sender.sendThreadId(threadId, watch)
            sender.sendFunction("Thinking...", watch)
            val relay = WatchToolRelay(this, watch, requestId)
            val result = withTimeoutOrNull(REMOTE_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    CompanionAgent(
                        context = this@BillyPebbleListenerService,
                        geminiClient = GeminiClient(model, checkCurrent, thinkingLevel),
                        watchMediaSpec = watchMediaSpec,
                        threadId = threadId,
                        checkActive = checkCurrent,
                        watchToolRelay = { name, args ->
                            checkCurrent()
                            // Plugin actions can take long: a car may need waking first (Tesla Remote)
                            when (name) {
                                PluginsCompanionTool.ACT -> relay.call(name, args, PLUGIN_ACTION_TIMEOUT_MS)
                                PluginsCompanionTool.READ -> relay.call(name, args, PLUGIN_READ_TIMEOUT_MS)
                                else -> relay.call(name, args)
                            }
                        },
                    ).answer(prompt)
                }
            }
            if (result == null) {
                outcome = "timeout"
                failure = GAVE_UP_MESSAGE
                sender.sendWarning(warningText(GAVE_UP_MESSAGE), watch)
                sender.sendDone(watch)
                return
            }
            when (result) {
                is CompanionAgentResult.Passed -> {
                    result.watchWeatherCurrent?.let { weather -> sender.sendWeatherCurrent(weather, watch) }
                    if (result.clarificationCard != null) {
                        result.watchImage?.let { image -> sender.sendWatchImage(image, watch) }
                        sender.sendClarificationCard(result.clarificationCard, watch, watchMediaSpec.pickerOptionChars)
                        sender.sendDone(watch)
                        return
                    }
                    if (result.text.isNotBlank()) {
                        sender.sendChunks(result.text, watch)
                    }
                    // Text first so the answer shows immediately; the picture follows below it.
                    result.watchImage?.let { image -> sender.sendWatchImage(image, watch) }
                    sender.sendDone(watch)
                }
                is CompanionAgentResult.Failed -> {
                    outcome = "failed"
                    failure = result.reason
                    sender.sendWarning(warningText(result.reason), watch)
                    sender.sendDone(watch)
                }
            }
        } catch (e: CancellationException) {
            // Only the request that still owns the watch may report a timeout.
            if (currentRequests[watch.toString()] == generation) {
                outcome = "timeout"
                failure = GAVE_UP_MESSAGE
                runCatching {
                    sender.sendWarning(warningText(GAVE_UP_MESSAGE), watch)
                    sender.sendDone(watch)
                }
            } else {
                outcome = "superseded"
            }
            Log.d(TAG, "Stopped obsolete or expired request")
        } catch (e: Exception) {
            Log.e(TAG, "Answering prompt failed", e)
            outcome = "crashed"
            val crashMessage = "Billy Companion hit an error: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(80)}"
            failure = crashMessage
            runCatching {
                sender.sendWarning(warningText(crashMessage), watch)
                sender.sendDone(watch)
            }
        } finally {
            sender.close()
            runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
            // Record the turn and, if it failed or was slow, offer a one-tap bug report.
            runCatching {
                DiagnosticsLog.endTurn(turnId, outcome, failure)?.let { report -> ProblemReporter.maybeReport(this, report) }
            }
            // Learn which Pebble plugins are installed, for the next turns' tools.
            if (outcome == "ok" && PluginCatalog.isStale(this)) {
                agentScope.launch(Dispatchers.IO) {
                    val refreshRelay = WatchToolRelay(this@BillyPebbleListenerService, watch, null)
                    PluginCatalog.refresh(this@BillyPebbleListenerService) { name, args -> refreshRelay.call(name, args) }
                }
            }
        }
    }

    /** What the watch shows for a failed turn; ends with the report hint when a notification will be posted. */
    private fun warningText(reason: String): String = ProblemReporter.withHint(this, reason, WARNING_MAX_CHARS)

    private fun acquireTurnWakeLock(): android.os.PowerManager.WakeLock? = runCatching {
        val power = getSystemService(POWER_SERVICE) as android.os.PowerManager
        power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Billy:turn").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }.getOrNull()

    override fun onAppOpened(watchappUUID: UUID, watch: WatchIdentifier) {
        if (watchappUUID == FaceLink.APP_UUID) FaceLink.onOpened(this, watch)
        if (watchappUUID == BillyPebbleProtocol.APP_UUID) {
            PebbleWatchStore(this).saveLastWatch(watch)
            Log.d(TAG, "Billy opened on $watch")
        }
    }

    override fun onAppClosed(watchappUUID: UUID, watch: WatchIdentifier) {
        if (watchappUUID == FaceLink.APP_UUID) FaceLinkLog.closed(this)
        if (watchappUUID == BillyPebbleProtocol.APP_UUID) {
            currentRequests.remove(watch.toString())
            Log.d(TAG, "Billy closed on $watch")
        }
    }

    companion object {
        private const val TAG = "BillyPebbleListener"
        private const val RUNTIME_AUTOMATIC = "automatic"
        private const val RUNTIME_COMPANIONLESS = "companionless"
        private const val REMOTE_TIMEOUT_MS = 100_000L
        private const val PLUGIN_ACTION_TIMEOUT_MS = 75_000L
        private const val PLUGIN_READ_TIMEOUT_MS = 28_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 110_000L
        private const val WARNING_MAX_CHARS = 180
        private const val GAVE_UP_MESSAGE = "Billy gave up after 100 seconds without an answer."

        // Outlives individual binder calls so an answer in progress is not
        // cancelled when the Pebble app's request returns.
        private val seenRequests = ConcurrentHashMap<String, Long>()
        private val currentRequests = ConcurrentHashMap<String, String>()
        private val agentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

private fun PebbleDictionary.textValue(key: UInt): String? {
    return (this[key] as? PebbleDictionaryItem.Text)?.value
}

private fun PebbleDictionary.intValue(key: UInt): Int? {
    return when (val item = this[key]) {
        is PebbleDictionaryItem.Int32 -> item.value
        is PebbleDictionaryItem.UInt8 -> item.value.toInt()
        is PebbleDictionaryItem.UInt16 -> item.value.toInt()
        is PebbleDictionaryItem.UInt32 -> item.value.toInt()
        else -> null
    }
}

private suspend fun ResponseSender.sendClarificationCard(
    card: ClarificationCard,
    watch: WatchIdentifier,
    optionMaxChars: Int,
) {
    val baseOptions = card.options
        .filterNot { it.equals(CLARIFICATION_DICTATE_OPTION, ignoreCase = true) }
        .take(3)
    val options = if (baseOptions.isEmpty()) {
        listOf(CLARIFICATION_DICTATE_OPTION)
    } else {
        baseOptions + CLARIFICATION_DICTATE_OPTION
    }.map { option ->
        if (option.equals(CLARIFICATION_DICTATE_OPTION, ignoreCase = true)) {
            CLARIFICATION_DICTATE_OPTION
        } else {
            option.shortPickerLabel(optionMaxChars) + option.substringAfter("|", "").let {
                if (it.startsWith("choice=")) "|$it" else ""
            }
        }
    }
    val payload = mutableMapOf<UInt, PebbleDictionaryItem>(
        BillyPebbleProtocol.CLARIFY_WIDGET to PebbleDictionaryItem.Int32(1),
        BillyPebbleProtocol.CLARIFY_QUESTION to PebbleDictionaryItem.Text(card.question.take(com.tombo.billyassistant.companion.agent.tools.PendingActions.MAX_QUESTION_CHARS)),
        BillyPebbleProtocol.CLARIFY_CONTEXT to PebbleDictionaryItem.Text(card.context.take(560)),
        BillyPebbleProtocol.CLARIFY_OPTION_COUNT to PebbleDictionaryItem.Int32(options.size),
    )
    options.forEachIndexed { index, option ->
        payload[BillyPebbleProtocol.CLARIFY_OPTION_0 + index.toUInt()] = PebbleDictionaryItem.Text(option.take(64))
    }
    sendDataToPebble(BillyPebbleProtocol.APP_UUID, payload, listOf(watch))
}

private suspend fun ResponseSender.sendWeatherCurrent(weather: WatchWeatherCurrent, watch: WatchIdentifier) {
    sendDataToPebble(
        BillyPebbleProtocol.APP_UUID,
        mapOf(
            BillyPebbleProtocol.WEATHER_WIDGET to PebbleDictionaryItem.Int32(2),
            BillyPebbleProtocol.WEATHER_WIDGET_CURRENT_TEMP to PebbleDictionaryItem.Int32(weather.temperature),
            BillyPebbleProtocol.WEATHER_WIDGET_FEELS_LIKE to PebbleDictionaryItem.Int32(weather.feelsLike),
            BillyPebbleProtocol.WEATHER_WIDGET_LOCATION to PebbleDictionaryItem.Text(weather.location.uppercase().take(28)),
            BillyPebbleProtocol.WEATHER_WIDGET_DAY_SUMMARY to PebbleDictionaryItem.Text(weather.description.take(80)),
            BillyPebbleProtocol.WEATHER_WIDGET_TEMP_UNIT to PebbleDictionaryItem.Text(weather.tempUnit),
            BillyPebbleProtocol.WEATHER_WIDGET_WIND_SPEED to PebbleDictionaryItem.Int32(weather.windSpeed),
            BillyPebbleProtocol.WEATHER_WIDGET_WIND_SPEED_UNIT to PebbleDictionaryItem.Text(weather.windSpeedUnit),
            BillyPebbleProtocol.WEATHER_WIDGET_DAY_ICON to PebbleDictionaryItem.Int32(weather.condition),
        ),
        listOf(watch),
    )
}

private suspend fun DefaultPebbleSender.sendPrompt(prompt: String, watch: WatchIdentifier) {
    sendDataToPebble(
        BillyPebbleProtocol.APP_UUID,
        mapOf(BillyPebbleProtocol.WATCH_PROMPT to PebbleDictionaryItem.Text(prompt.take(240))),
        listOf(watch),
    )
}

private suspend fun DefaultPebbleSender.sendAndroidCompanionReady(watch: WatchIdentifier, requestId: Int?) {
    val payload = mutableMapOf<UInt, PebbleDictionaryItem>(
        // Our version code, so the watch app can tell people with an old companion to update.
        BillyPebbleProtocol.ANDROID_COMPANION_READY to PebbleDictionaryItem.UInt32(BillyPebbleProtocol.companionVersionCode.toUInt()),
    )
    if (requestId != null && requestId != 0) {
        payload[BillyPebbleProtocol.ANDROID_REQUEST_ID] = PebbleDictionaryItem.UInt32(requestId.toUInt())
    }
    sendDataToPebble(BillyPebbleProtocol.APP_UUID, payload, listOf(watch))
}

private suspend fun ResponseSender.sendFunction(text: String, watch: WatchIdentifier) {
    sendDataToPebble(
        BillyPebbleProtocol.APP_UUID,
        mapOf(BillyPebbleProtocol.FUNCTION to PebbleDictionaryItem.Text(text)),
        listOf(watch),
    )
}

private suspend fun ResponseSender.sendThreadId(threadId: String, watch: WatchIdentifier) {
    sendDataToPebble(
        BillyPebbleProtocol.APP_UUID,
        mapOf(BillyPebbleProtocol.THREAD_ID to PebbleDictionaryItem.Text(threadId)),
        listOf(watch),
    )
}

private suspend fun ResponseSender.sendWarning(text: String, watch: WatchIdentifier) {
    sendDataToPebble(
        BillyPebbleProtocol.APP_UUID,
        mapOf(BillyPebbleProtocol.WARNING to PebbleDictionaryItem.Text(text.forWatch().take(180))),
        listOf(watch),
    )
}

private suspend fun ResponseSender.sendDone(watch: WatchIdentifier) {
    sendDataToPebble(
        BillyPebbleProtocol.APP_UUID,
        mapOf(BillyPebbleProtocol.CHAT_DONE to PebbleDictionaryItem.UInt8(1)),
        listOf(watch),
    )
}

private suspend fun ResponseSender.sendChunks(text: String, watch: WatchIdentifier) {
    val normalized = text.forWatch().replace('\u202f', ' ')
    var index = 0
    while (index < normalized.length) {
        val end = minOf(index + BillyPebbleProtocol.CHAT_CHUNK_LENGTH, normalized.length)
        sendDataToPebble(
            BillyPebbleProtocol.APP_UUID,
            mapOf(BillyPebbleProtocol.CHAT to PebbleDictionaryItem.Text(normalized.substring(index, end))),
            listOf(watch),
        )
        index = end
    }
}

private suspend fun ResponseSender.sendWatchImage(image: WatchImage, watch: WatchIdentifier) {
    val imageId = BillyPebbleProtocol.nextImageId()
    sendDataToPebble(
        BillyPebbleProtocol.APP_UUID,
        mapOf(
            BillyPebbleProtocol.IMAGE_ID to PebbleDictionaryItem.Int32(imageId),
            BillyPebbleProtocol.IMAGE_START_BYTE_SIZE to PebbleDictionaryItem.Int32(image.data.size),
            BillyPebbleProtocol.IMAGE_WIDTH to PebbleDictionaryItem.Int32(image.width),
            BillyPebbleProtocol.IMAGE_HEIGHT to PebbleDictionaryItem.Int32(image.height),
        ),
        listOf(watch),
    )
    sendDataToPebble(
        BillyPebbleProtocol.APP_UUID,
        mapOf(
            BillyPebbleProtocol.MAP_WIDGET to PebbleDictionaryItem.Int32(1),
            BillyPebbleProtocol.MAP_WIDGET_IMAGE_ID to PebbleDictionaryItem.Int32(imageId),
            BillyPebbleProtocol.MAP_WIDGET_USER_LOCATION to PebbleDictionaryItem.Int32(0),
        ),
        listOf(watch),
    )
    kotlinx.coroutines.delay(BillyPebbleProtocol.IMAGE_CHUNK_START_DELAY_MS)
    var offset = 0
    while (offset < image.data.size) {
        val end = minOf(offset + BillyPebbleProtocol.IMAGE_CHUNK_LENGTH, image.data.size)
        sendDataToPebble(
            BillyPebbleProtocol.APP_UUID,
            mapOf(
                BillyPebbleProtocol.IMAGE_ID to PebbleDictionaryItem.Int32(imageId),
                BillyPebbleProtocol.IMAGE_CHUNK_OFFSET to PebbleDictionaryItem.Int32(offset),
                BillyPebbleProtocol.IMAGE_CHUNK_DATA to PebbleDictionaryItem.Bytes(image.data.copyOfRange(offset, end)),
            ),
            listOf(watch),
        )
        offset = end
    }
    sendDataToPebble(
        BillyPebbleProtocol.APP_UUID,
        mapOf(
            BillyPebbleProtocol.IMAGE_ID to PebbleDictionaryItem.Int32(imageId),
            BillyPebbleProtocol.IMAGE_COMPLETE to PebbleDictionaryItem.UInt8(1),
        ),
        listOf(watch),
    )
}

private fun String.forWatch(): String {
    return replace("\r\n", "\n")
        .replace('\r', '\n')
        .replace('\u2022', '-')
        .replace(Regex("^\\s*[*+]\\s+", RegexOption.MULTILINE), "- ")
        .replace(Regex("^\\s*-\\s+", RegexOption.MULTILINE), "- ")
        .replace(Regex("^\\s{0,3}#{1,6}\\s*", RegexOption.MULTILINE), "")
        .replace(Regex("\\*\\*([^*\\n][\\s\\S]*?)\\*\\*"), "$1")
        .replace(Regex("__([^_\\n][\\s\\S]*?)__"), "$1")
        .replace(Regex("(^|[^*])\\*([^*\\n]+)\\*"), "$1$2")
        .replace(Regex("(^|[^_])_([^_\\n]+)_"), "$1$2")
        .replace(Regex("`([^`\\n]+)`"), "$1")
        .replace(Regex("[ \\t]+\\n"), "\n")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()
}

/** Thinking level chosen on the watch ("think=low" in the prompt context). */
private fun String?.thinkingLevel(): String? {
    if (isNullOrBlank()) return null
    return Regex("""think=([a-z]+)""").find(this)?.groupValues?.getOrNull(1)
}

private fun String?.geminiModel(): String? {
    if (isNullOrBlank()) {
        return null
    }
    return Regex("""model=([A-Za-z0-9._-]+)""").find(this)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
}

private fun String?.toWatchMediaSpec(): WatchMediaSpec {
    if (isNullOrBlank()) {
        return WatchMediaSpec.Default
    }
    val mediaMatch = Regex("""media=(\d+)x(\d+)""").find(this) ?: return WatchMediaSpec.Default
    val pbiMatch = Regex("""pbi=(\d+)""").find(this)
    val maxBytesMatch = Regex("""maxb=(\d+)""").find(this)
    val pickerOptionMatch = Regex("""opt=(\d+)""").find(this)
    val maxWidth = mediaMatch.groupValues[1].toIntOrNull()?.coerceIn(80, 200) ?: WatchMediaSpec.Default.maxWidth
    val maxHeight = mediaMatch.groupValues[2].toIntOrNull()?.coerceIn(60, 220) ?: WatchMediaSpec.Default.maxHeight
    val pbiDepth = when (pbiMatch?.groupValues?.getOrNull(1)?.toIntOrNull()) {
        4 -> 4
        2 -> 2
        else -> WatchMediaSpec.Default.pbiDepth
    }
    val maxBytes = maxBytesMatch?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(4_000, 60_000)
        ?: WatchMediaSpec.Default.maxBytes
    val pickerOptionChars = pickerOptionMatch?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(12, 34)
        ?: WatchMediaSpec.Default.pickerOptionChars
    return WatchMediaSpec(
        maxWidth = maxWidth,
        maxHeight = maxHeight,
        pbiDepth = pbiDepth,
        maxBytes = maxBytes,
        pickerOptionChars = pickerOptionChars,
    )
}

object BillyPebbleProtocol {
    val APP_UUID: UUID = UUID.fromString("f74b42bb-3473-444f-9722-dd34136d9b02")
    // One watch message holds 1024 bytes; leave room for keys and request ids.
    const val CHAT_CHUNK_LENGTH = 200
    const val IMAGE_CHUNK_LENGTH = 900
    const val IMAGE_CHUNK_START_DELAY_MS = 75L
    private val imageIds = AtomicInteger(10_000)

    val CHAT: UInt = 10030u
    val FUNCTION: UInt = 10031u
    val PROMPT: UInt = 10032u
    val PROMPT_CONTEXT: UInt = 10033u
    val CHAT_DONE: UInt = 10037u
    val THREAD_ID: UInt = 10038u
    val WARNING: UInt = 10054u
    val WEATHER_WIDGET: UInt = 10055u
    val WEATHER_WIDGET_DAY_ICON: UInt = 10058u
    val WEATHER_WIDGET_LOCATION: UInt = 10059u
    val WEATHER_WIDGET_DAY_SUMMARY: UInt = 10060u
    val WEATHER_WIDGET_TEMP_UNIT: UInt = 10061u
    val WEATHER_WIDGET_CURRENT_TEMP: UInt = 10063u
    val WEATHER_WIDGET_FEELS_LIKE: UInt = 10064u
    val WEATHER_WIDGET_WIND_SPEED: UInt = 10065u
    val WEATHER_WIDGET_WIND_SPEED_UNIT: UInt = 10066u
    val IMAGE_WIDTH: UInt = 10095u
    val IMAGE_HEIGHT: UInt = 10096u
    val IMAGE_START_BYTE_SIZE: UInt = 10097u
    val IMAGE_CHUNK_OFFSET: UInt = 10098u
    val IMAGE_CHUNK_DATA: UInt = 10099u
    val IMAGE_COMPLETE: UInt = 10100u
    val IMAGE_ID: UInt = 10101u
    val MAP_WIDGET: UInt = 10102u
    val MAP_WIDGET_IMAGE_ID: UInt = 10103u
    val MAP_WIDGET_USER_LOCATION: UInt = 10104u
    val CLARIFY_WIDGET: UInt = 10105u
    val CLARIFY_QUESTION: UInt = 10106u
    val CLARIFY_CONTEXT: UInt = 10107u
    val CLARIFY_OPTION_COUNT: UInt = 10108u
    val CLARIFY_OPTION_0: UInt = 10109u
    val ASSISTANT_RUNTIME: UInt = 10115u
    val WATCH_PROMPT: UInt = 10122u
    val WATCH_READY: UInt = 10123u
    val ANDROID_COMPANION_READY: UInt = 10124u

    /** Set once at service start from the installed package. */
    @Volatile var companionVersionCode: Long = 1
    val ANDROID_REQUEST_ID: UInt = 10125u
    val JS_TOOL_REQUEST: UInt = 10126u
    val JS_TOOL_RESULT: UInt = 10127u
    val RESPONSE_REQUEST_ID: UInt = 10129u
    val TRANSPORT_SEQUENCE: UInt = 10130u

    fun nextImageId(): Int = imageIds.getAndIncrement()
}

/** Retries ordered response packets using a stable sequence for watch-side deduplication. */
private class ResponseSender(
    private val sender: DefaultPebbleSender,
    private val requestId: Int?,
    private val checkCurrent: () -> Unit,
) {
    suspend fun sendDataToPebble(uuid: UUID, data: Map<UInt, PebbleDictionaryItem>, watches: List<WatchIdentifier>) {
        val tagged = data.toMutableMap()
        requestId?.let { tagged[BillyPebbleProtocol.RESPONSE_REQUEST_ID] = PebbleDictionaryItem.UInt32(it.toUInt()) }
        tagged[BillyPebbleProtocol.TRANSPORT_SEQUENCE] = PebbleDictionaryItem.Int32(sequences.getAndDecrement())
        repeat(4) { attempt ->
            checkCurrent()
            val results = sender.sendDataToPebble(uuid, tagged, watches)
            if (results != null && results.isNotEmpty() && results.values.all { it is TransmissionResult.Success }) return
            if (attempt < 3) delay(100L * (attempt + 1))
        }
        throw IllegalStateException("Watch transmission failed after retries")
    }
    fun close() = sender.close()
    companion object {
        private val sequences = AtomicInteger(-((System.currentTimeMillis() % 1_000_000_000).toInt() + 1))
    }
}
