package com.tombo.billyassistant.companion.adaptiveinfo

import com.tombo.billyassistant.companion.google.ResolvedPlace
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

/**
 * The AdaptiveInfo watchface, optional. Its connector link (made in the watchface's settings) is an
 * MCP server on the face's relay: Billy reads what the face shows, adds cards and notes, passes on
 * requests for the face's own assistant, and tells it where a Google Maps navigation goes. Only one
 * watch app's phone side runs at a time on Pebble, so everything goes through the relay; the face picks
 * it up on its next sync. Without a link nothing is sent.
 */
class AdaptiveInfoLink(private val urlProvider: () -> String) {
    fun configured(): Boolean = LINK.matches(urlProvider().trim())

    /** Calls one of the connector's tools; returns its result object, or {"error": ...}. */
    fun call(tool: String, arguments: JSONObject = JSONObject()): JSONObject {
        val url = urlProvider().trim()
        if (!LINK.matches(url)) {
            return JSONObject().put("error", "Add the AdaptiveInfo connector link in Billy Companion first.")
        }
        val request = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", tool).put("arguments", arguments))
        return post(url, request.toString()) { text, code ->
            if (code == 404) JSONObject().put("error", "The AdaptiveInfo link no longer works: make a new one in the watchface settings.")
            else readResult(text, code)
        }
    }

    /**
     * Sends a whole report ("adaptiveinfo.sync/1": items plus which sources were reached) to the relay's
     * ingest address, the connector link with /ingest/ for /mcp/. Returns the relay's answer
     * ({saved, retired, same, errors}) or {"error": ...}.
     */
    fun ingest(report: JSONObject): JSONObject {
        val url = urlProvider().trim()
        if (!LINK.matches(url)) {
            return JSONObject().put("error", "Add the AdaptiveInfo connector link in Billy Companion first.")
        }
        return post(url.replace("/mcp/", "/ingest/"), report.toString()) { text, code ->
            val body = runCatching { JSONObject(text) }.getOrNull()
            when {
                code == 404 -> JSONObject().put("error", "The AdaptiveInfo link no longer works: make a new one in the watchface settings.")
                body == null -> JSONObject().put("error", "AdaptiveInfo relay error $code")
                code !in 200..299 && !body.has("error") -> body.put("error", "AdaptiveInfo relay error $code")
                else -> body
            }
        }
    }

    private fun post(url: String, payload: String, read: (String, Int) -> JSONObject): JSONObject {
        return try {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Collector", "Billy")
            }
            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { it.write(payload) }
            val code = connection.responseCode
            val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            read(text, code)
        } catch (e: Exception) {
            JSONObject().put("error", "No connection to the AdaptiveInfo relay: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Where Billy just started Google Maps navigation: the face drives there (an item about "nav:billy"). */
    fun shareNavigation(place: ResolvedPlace, now: Long = System.currentTimeMillis()): JSONObject {
        val item = JSONObject()
            .put("about", "nav:billy")
            .put("title", "Navigating to ${place.name}".take(60))
            .put("detail", place.address.take(200))
            .put("from", Instant.ofEpochMilli(now).toString())
            .put("until", Instant.ofEpochMilli(now + NAV_FOR_MS).toString())
            .put("importance", 3)
            .put("source", "Google Maps")
            .put(
                "place",
                JSONObject().put("name", place.name.take(60)).put("lat", place.latitude).put("lon", place.longitude),
            )
        return call("upsert_items", JSONObject().put("items", JSONArray().put(item)))
    }

    companion object {
        private val LINK = Regex("^https://[^\\s/]+/mcp/[a-f0-9]{24}\\.[a-f0-9]{36}/?$")
        private const val TIMEOUT_MS = 15_000
        private const val NAV_FOR_MS = 6L * 60L * 60L * 1000L

        internal fun readResult(text: String, code: Int): JSONObject {
            val body = runCatching { JSONObject(text) }.getOrNull()
                ?: return JSONObject().put("error", "AdaptiveInfo relay error $code")
            body.optJSONObject("error")?.let { error ->
                val message = error.optString("message")
                return JSONObject().put(
                    "error",
                    if (message.startsWith("Unknown tool")) "The AdaptiveInfo relay is older than this Billy and can't take that yet." else message,
                )
            }
            val result = body.optJSONObject("result") ?: return JSONObject().put("error", "Empty answer from the AdaptiveInfo relay")
            val data = result.optJSONObject("structuredContent")
                ?: runCatching { JSONObject(result.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()) }.getOrNull()
                ?: JSONObject()
            if (result.optBoolean("isError") && !data.has("error")) {
                data.put("error", data.optJSONArray("errors")?.optString(0) ?: "The watchface refused that.")
            }
            return data
        }
    }
}
