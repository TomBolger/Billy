package com.tombo.billyassistant.companion.pebble

import android.content.Context
import org.json.JSONObject

/**
 * Where messages between the AdaptiveInfo watchface and Billy got to, step by step: the face opening on
 * the watch, its messages reaching Billy, the ones meant for Billy, Billy's answers going out, and the
 * watch handing those answers on. Shown in Billy's AdaptiveInfo tab so a broken link names its own step.
 * Counts, times and result names only: never what a message said.
 */
object FaceLinkLog {
    data class State(
        val openedAt: Long = 0L,      // the Pebble app said the face opened on the watch
        val closedAt: Long = 0L,
        val anyAt: Long = 0L,         // any message from the face
        val anyCount: Int = 0,
        val forBillyAt: Long = 0L,    // one meant for Billy (the face's CMD_CX_UP)
        val forBillyCount: Int = 0,
        val sentAt: Long = 0L,        // Billy last sent something to the face
        val sentResult: String = "",  // "Success", or what the Pebble app said went wrong
        val sentOkAt: Long = 0L,
        val passedOnAt: Long = 0L,    // the watch passed Billy's message to the face's phone side
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("openedAt", openedAt).put("closedAt", closedAt).put("anyAt", anyAt).put("anyCount", anyCount)
            .put("forBillyAt", forBillyAt).put("forBillyCount", forBillyCount).put("sentAt", sentAt)
            .put("sentResult", sentResult).put("sentOkAt", sentOkAt).put("passedOnAt", passedOnAt)

        companion object {
            fun fromJson(o: JSONObject?): State = if (o == null) State() else State(
                o.optLong("openedAt"), o.optLong("closedAt"), o.optLong("anyAt"), o.optInt("anyCount"),
                o.optLong("forBillyAt"), o.optInt("forBillyCount"), o.optLong("sentAt"),
                o.optString("sentResult"), o.optLong("sentOkAt"), o.optLong("passedOnAt"),
            )
        }
    }

    enum class Broken { NONE, NOT_OPENED, NO_MESSAGES, NONE_FOR_BILLY, NOT_SENT_YET, SEND_FAILED, NOT_PASSED_ON }

    /** The first step that hasn't happened. A message proves every step before it. */
    fun broken(s: State): Broken = when {
        s.anyAt == 0L && s.openedAt == 0L && s.sentResult != OK -> if (s.sentAt == 0L) Broken.NOT_OPENED else Broken.SEND_FAILED
        s.anyAt == 0L -> Broken.NO_MESSAGES
        s.forBillyAt == 0L -> Broken.NONE_FOR_BILLY
        s.sentAt == 0L -> Broken.NOT_SENT_YET
        s.sentResult != OK -> Broken.SEND_FAILED
        s.passedOnAt < s.sentOkAt - PASS_ON_MS -> Broken.NOT_PASSED_ON
        else -> Broken.NONE
    }

    fun explain(s: State): String = when (broken(s)) {
        Broken.NONE -> "Connected both ways."
        Broken.NOT_OPENED -> "The Pebble app hasn't told Billy that the watchface opened. Switch to another watchface and back, then look here again."
        Broken.NO_MESSAGES -> "The Pebble app knows Billy goes with the watchface, but hasn't passed on any of its messages."
        Broken.NONE_FOR_BILLY -> "Billy hears the watchface, but nothing addressed to Billy. The two are probably different versions: update both."
        Broken.NOT_SENT_YET -> "Billy hears the watchface but hasn't answered yet. Tap Test now."
        Broken.SEND_FAILED -> "Billy couldn't send to the watchface: " + reason(s.sentResult)
        Broken.NOT_PASSED_ON -> "The watch took Billy's answer, but Billy hasn't seen it handed on to the watchface's phone side."
    }

    fun reason(result: String): String = when (result) {
        "FailedNoPermissions" -> "the Pebble app says Billy isn't allowed to talk to it. (Pebble app, AdaptiveInfo, permissions.)"
        "FailedDifferentAppOpen" -> "AdaptiveInfo isn't what's open on the watch."
        "FailedWatchNotConnected" -> "the watch isn't connected."
        "FailedWatchNacked" -> "the watch refused it."
        "FailedTimeout" -> "the watch didn't answer in time."
        "NoAnswer" -> "the Pebble app didn't answer."
        "NoWatch" -> "Billy doesn't know which watch to use yet. Open Billy on the watch once."
        else -> result.ifBlank { "no reason given" } + "."
    }

    /** One line per step, with when it last happened. */
    fun steps(s: State, ago: (Long) -> String): List<Pair<Boolean, String>> = listOf(
        (s.openedAt > 0) to "Watchface opened: ${ago(s.openedAt)}",
        (s.anyAt > 0) to "Billy hears it: ${ago(s.anyAt)}" + if (s.anyCount > 0) " (${s.anyCount} messages)" else "",
        (s.forBillyAt > 0) to "It talks to Billy: ${ago(s.forBillyAt)}" + if (s.forBillyCount > 0) " (${s.forBillyCount})" else "",
        (s.sentResult == OK) to "Billy answers: ${ago(s.sentAt)}" + if (s.sentAt > 0) " (${s.sentResult})" else "",
        (s.passedOnAt > 0) to "Watch hands it on: ${ago(s.passedOnAt)}",
    )

    const val OK = "Success"
    private const val PASS_ON_MS = 15_000L

    // ---- on the phone -----------------------------------------------------------------

    @Volatile var onChanged: (() -> Unit)? = null
    private var cached: State? = null

    @Synchronized
    fun state(context: Context): State = cached ?: State.fromJson(
        runCatching { JSONObject(prefs(context).getString("state", null) ?: "") }.getOrNull(),
    ).also { cached = it }

    @Synchronized
    private fun update(context: Context, change: (State) -> State) {
        val next = change(state(context))
        cached = next
        prefs(context).edit().putString("state", next.toJson().toString()).apply()
        onChanged?.invoke()
    }

    fun opened(context: Context) = update(context) { it.copy(openedAt = now()) }
    fun closed(context: Context) = update(context) { it.copy(closedAt = now()) }
    fun heard(context: Context, forBilly: Boolean, passedOn: Boolean) = update(context) {
        it.copy(
            anyAt = now(), anyCount = it.anyCount + 1,
            forBillyAt = if (forBilly) now() else it.forBillyAt,
            forBillyCount = it.forBillyCount + if (forBilly) 1 else 0,
            passedOnAt = if (passedOn) now() else it.passedOnAt,
        )
    }
    fun sent(context: Context, result: String) = update(context) {
        it.copy(sentAt = now(), sentResult = result, sentOkAt = if (result == OK) now() else it.sentOkAt)
    }

    private fun now() = System.currentTimeMillis()
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("billy_face_link_log", Context.MODE_PRIVATE)
}
