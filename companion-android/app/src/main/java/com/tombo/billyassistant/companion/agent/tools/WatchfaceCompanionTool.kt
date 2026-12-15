package com.tombo.billyassistant.companion.agent.tools

import com.tombo.billyassistant.companion.adaptiveinfo.AdaptiveInfoLink
import org.json.JSONObject
import java.time.Instant

/** Billy's tools for the AdaptiveInfo watchface: offered only when its connector link is set. */
class WatchfaceCompanionTool(private val link: AdaptiveInfoLink) : CompanionTool {
    override val declarations: List<JSONObject>
        get() = if (!link.configured()) emptyList() else listOf(
            declaration(
                "watchface_screen",
                "What the AdaptiveInfo watchface shows right now: its cards and, if allowed, roughly where the user is and what they are doing.",
            ),
            declaration(
                "watchface_change",
                "Ask the AdaptiveInfo watchface to change itself, as if the user said it in the watchface settings: which kinds of cards to show more or less, card sizes and pins, look, battery, places. Applied within minutes, when the watchface is back on the watch. Pass the user's words.",
                required = listOf("request"),
                properties = mapOf("request" to stringSchema("What the user wants changed, in their words.")),
            ),
            declaration(
                "watchface_replies",
                "The watchface assistant's answers to earlier change requests from the last day.",
            ),
            declaration(
                "watchface_add_card",
                "Put something on the AdaptiveInfo watchface as a card until a given time (an errand, a pickup, something to bring). Only things the user asked for.",
                required = listOf("title"),
                properties = mapOf(
                    "title" to stringSchema("Short title, max 60 characters."),
                    "detail" to stringSchema("What to show, max 200 characters."),
                    "until" to stringSchema("ISO 8601 time after which it no longer matters. Default: 12 hours from now."),
                    "importance" to JSONObject().put("type", "integer").put("description", "1 nice to know ... 5 must not miss. Default 3."),
                ),
            ),
            declaration(
                "watchface_remember",
                "Remember a lasting fact about the user for the AdaptiveInfo watchface (it changes what the face shows), only when the user asks.",
                required = listOf("text"),
                properties = mapOf("text" to stringSchema("The fact, max 300 characters.")),
            ),
        )

    override fun execute(name: String, args: JSONObject): CompanionToolExecution? {
        val result = when (name) {
            "watchface_screen" -> link.call("get_screen")
            "watchface_change" -> link.call("ask_watchface", JSONObject().put("request", args.optString("request").take(500))).also {
                if (!it.has("error")) it.put("summary", "Passed on. The watchface makes the change the next time it syncs, within minutes while it is on the watch.")
            }
            "watchface_replies" -> link.call("get_watchface_replies")
            "watchface_add_card" -> link.call(
                "upsert_items",
                JSONObject().put(
                    "items",
                    org.json.JSONArray().put(
                        JSONObject()
                            .put("about", "billy:" + slug(args.optString("title")))
                            .put("title", args.optString("title").take(60))
                            .put("detail", args.optString("detail").take(200))
                            .put("until", args.optString("until").ifBlank { Instant.now().plusSeconds(12L * 3600L).toString() })
                            .put("importance", args.optInt("importance", 3).coerceIn(1, 5))
                            .put("source", "Billy"),
                    ),
                ),
            )
            "watchface_remember" -> link.call("remember", JSONObject().put("text", args.optString("text").take(300)))
            else -> return null
        }
        if (!result.has("status")) result.put("status", if (result.has("error")) "error" else "ok")
        if (result.has("error") && !result.has("summary")) result.put("summary", result.optString("error"))
        return CompanionToolExecution(result)
    }

    private fun declaration(
        name: String,
        description: String,
        required: List<String> = emptyList(),
        properties: Map<String, JSONObject> = emptyMap(),
    ): JSONObject = JSONObject()
        .put("name", name)
        .put("description", description)
        .put("parameters", objectSchema(required = required, properties = properties))

    private fun slug(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifBlank { "note" }
}
