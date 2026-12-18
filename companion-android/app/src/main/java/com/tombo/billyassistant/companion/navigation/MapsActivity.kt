package com.tombo.billyassistant.companion.navigation

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import com.tombo.billyassistant.companion.gemini.GeminiAccountBridge
import org.json.JSONArray
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Where a trip started in Google Maps is going, from the user's own Google My Activity (Maps), read on
 * this phone with the Google sign-in Billy already has for Gemini. The page is opened in a hidden
 * browser that may only visit myactivity.google.com and accounts.google.com; its text stays in memory,
 * only today's recent Maps entries are kept, and the browser and its stored page data are wiped after
 * each look. Nothing from it leaves the phone except the chosen place, which goes to the watch.
 */
object MapsActivity {
    private const val PAGE = "https://myactivity.google.com/product/maps?hl=en"
    private const val ORIGIN = "https://myactivity.google.com"

    data class Item(val verb: String, val place: String, val atEpochMs: Long)

    /** status: ok, not_signed_in, needs_google (a sign-in or "verify it's you" page), timeout, error. */
    data class Result(val status: String, val items: List<Item>)

    /** Today's Maps entries, newest first. Blocks up to [timeoutMs]; call off the main thread. */
    fun recent(context: Context, timeoutMs: Long = 20_000L): Result {
        if (!GeminiAccountBridge.isSignedIn(context)) return Result("not_signed_in", emptyList())
        val app = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        val done = CountDownLatch(1)
        var result = Result("timeout", emptyList())
        var view: WebView? = null
        val deadline = System.currentTimeMillis() + timeoutMs

        fun finish(r: Result) {
            if (done.count == 0L) return
            result = r
            done.countDown()
        }

        lateinit var poll: Runnable
        poll = Runnable {
            val v = view ?: return@Runnable
            v.evaluateJavascript("(function(){return document.body ? document.body.innerText.slice(0, 20000) : ''})()") { json ->
                val text = runCatching { JSONArray("[$json]").getString(0) }.getOrDefault("")
                val items = parse(text, ZonedDateTime.now())
                when {
                    items.isNotEmpty() -> finish(Result("ok", items))
                    Regex("""No activity|Web & App Activity is off""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> finish(Result("ok", emptyList()))
                    System.currentTimeMillis() > deadline -> finish(Result(if (text.isBlank()) "timeout" else "ok", emptyList()))
                    else -> main.postDelayed(poll, 1_000L)
                }
            }
        }

        main.post {
            runCatching {
                @SuppressLint("SetJavaScriptEnabled")
                val v = WebView(app)
                v.settings.javaScriptEnabled = true
                v.settings.domStorageEnabled = true
                v.settings.userAgentString = GeminiAccountBridge.chromeUserAgent(app)
                CookieManager.getInstance().setAcceptCookie(true)
                v.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url.toString()
                        return !(url.startsWith(ORIGIN) || url.startsWith("https://accounts.google.com"))
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        if (url.startsWith("https://accounts.google.com")) finish(Result("needs_google", emptyList()))
                        else if (url.startsWith(ORIGIN)) { main.removeCallbacks(poll); main.postDelayed(poll, 1_500L) }
                    }
                }
                view = v
                v.loadUrl(PAGE)
            }.onFailure { finish(Result("error", emptyList())) }
        }
        done.await(timeoutMs + 3_000L, TimeUnit.MILLISECONDS)
        main.post {
            main.removeCallbacks(poll)
            view?.let { v ->
                runCatching {
                    v.stopLoading()
                    v.loadUrl("about:blank")
                    v.clearHistory()
                    v.clearCache(true)
                    v.destroy()
                }
            }
            view = null
            runCatching { WebStorage.getInstance().deleteOrigin(ORIGIN) }
        }
        return result
    }

    private val ENTRY = Regex("""^(Directions to|Navigated to|Searched for|Viewed|Visited)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val CLOCK = Regex("""\b(\d{1,2}):(\d{2})\s*([AaPp])\.?\s*[Mm]\.?""")
    private val OTHER_DAY = Regex(
        """^(Yesterday|(Mon|Tues|Wednes|Thurs|Fri|Satur|Sun)day|(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\s+\d{1,2}(,\s*\d{4})?)$""",
        RegexOption.IGNORE_CASE,
    )

    /** Today's entries from the page's text ("Directions to X" with a time like "5:41 PM" just below), newest first. */
    internal fun parse(text: String, now: ZonedDateTime): List<Item> {
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val out = ArrayList<Item>()
        var today = true
        for (i in lines.indices) {
            val line = lines[i]
            if (line.equals("Today", true)) { today = true; continue }
            if (OTHER_DAY.matches(line)) { today = false; continue }
            if (!today) continue
            val m = ENTRY.find(line) ?: continue
            val time = (i + 1..minOf(i + 3, lines.size - 1)).firstNotNullOfOrNull { j -> CLOCK.find(lines[j]) } ?: continue
            var hour = time.groupValues[1].toInt() % 12
            if (time.groupValues[3].equals("p", true)) hour += 12
            val minute = time.groupValues[2].toInt()
            if (minute > 59) continue
            val at = now.with(LocalTime.of(hour, minute)).toInstant().toEpochMilli()
            if (at > now.toInstant().toEpochMilli() + 120_000L) continue   // a time later than now isn't today's
            val verb = m.groupValues[1].lowercase()
            var place = m.groupValues[2].trim()
            if (verb == "directions to") place = place.replace(Regex("""\s+from\s+.+$""", RegexOption.IGNORE_CASE), "")
            out.add(Item(verb, place.take(150), at))
        }
        return out.sortedByDescending { it.atEpochMs }
    }

    /** What to try, best first: trips you asked directions for, then places you looked at, then searches. */
    fun guesses(items: List<Item>, sinceMs: Long): List<Item> = items
        .filter { it.atEpochMs >= sinceMs }
        .sortedWith(compareBy<Item> {
            when (it.verb) { "directions to", "navigated to" -> 0; "viewed", "visited" -> 1; else -> 2 }
        }.thenByDescending { it.atEpochMs })
}
