package com.tombo.billyassistant.companion

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.tombo.billyassistant.companion.agent.GeminiClient
import com.tombo.billyassistant.companion.agent.GeminiKeyTestResult
import com.tombo.billyassistant.companion.auth.GoogleApiAuthorization
import com.tombo.billyassistant.companion.auth.GoogleApiAuthorizationResult
import com.tombo.billyassistant.companion.auth.GoogleApiScopes
import com.tombo.billyassistant.companion.auth.GoogleAuthStore
import com.tombo.billyassistant.companion.auth.OwnGoogleProject
import com.tombo.billyassistant.companion.diagnostics.DiagnosticsLog
import com.tombo.billyassistant.companion.diagnostics.ProblemReporter
import com.tombo.billyassistant.companion.gemini.GeminiAccountBridge
import com.tombo.billyassistant.companion.gemini.GeminiSignInActivity
import com.tombo.billyassistant.companion.phone.BillyNotificationListener
import com.tombo.billyassistant.companion.pebble.BillyPebbleProtocol
import com.tombo.billyassistant.companion.pebble.PebbleWatchStore
import com.tombo.billyassistant.companion.pebble.PendingWatchPromptStore
import com.tombo.billyassistant.companion.profile.BillyProfilePackParseResult
import com.tombo.billyassistant.companion.profile.BillyProfilePackParser
import com.tombo.billyassistant.companion.profile.BillyUserProfileStore
import com.tombo.billyassistant.companion.settings.SettingsStore
import com.tombo.billyassistant.companion.sync.BillyWatchSettings
import com.tombo.billyassistant.companion.sync.WatchSettings
import org.json.JSONObject
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.MessageDigest

/**
 * Billy Companion: home base for the watch apps. Tabs along the bottom: Setup (Watch Hub or your own
 * keys, phone access, Google, your Gemini account, for every app at once), then Billy, Pebble Maps and
 * the AdaptiveInfo watchface, each with its own settings, kept in step with its settings page on the
 * watch side (sync/WatchSettings, sync/BillyWatchSettings). Every app also works without Billy.
 */
class MainActivity : ComponentActivity() {
    private lateinit var settingsStore: SettingsStore
    private lateinit var authStore: GoogleAuthStore
    private lateinit var profileStore: BillyUserProfileStore
    private lateinit var googleAuth: GoogleApiAuthorization
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var tabBar: LinearLayout
    private var tab = Tab.SETUP
    private var keyStatus = ""
    private var googleStatus = ""
    private var memoryStatus = ""
    private var testStatus = ""
    private var myGeminiStatus = ""

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Background location can only be asked for after foreground location.
        if (hasLocation() && !hasBackgroundLocation() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        render()
    }
    private val backgroundLocationLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { render() }
    private val consentLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        handleGoogleResult(googleAuth.completeAccessRequest(result.data), allowConsentUi = false)
    }
    private val profilePackLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importProfilePack(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsStore = SettingsStore(this)
        authStore = GoogleAuthStore(this)
        profileStore = BillyUserProfileStore(this)
        googleAuth = GoogleApiAuthorization(this)
        settingsStore.save(settingsStore.load().copy(pebbleBridgeEnabled = true))
        window.statusBarColor = COLOR_BG
        tab = runCatching { Tab.valueOf(getSharedPreferences(UI_PREFS, MODE_PRIVATE).getString("tab", null) ?: "") }.getOrDefault(Tab.SETUP)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(32))
        }
        scroll = ScrollView(this).apply {
            setBackgroundColor(COLOR_BG)
            addView(content)
        }
        tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(COLOR_CARD)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            fitsSystemWindows = true
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(View(this@MainActivity).apply { setBackgroundColor(COLOR_STROKE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            addView(tabBar, matchWrap())
        })
        // A watch app's settings arrived: show them if its tab is open.
        WatchSettings.onChanged = { runOnUiThread { if (!isDestroyed && (tab == Tab.MAPS || tab == Tab.FACE)) render() } }
        render()
    }

    override fun onResume() {
        super.onResume()
        if (::content.isInitialized) render()
        UpdateCheck.checkInBackground(this) { runOnUiThread { if (!isDestroyed && ::content.isInitialized) render() } }
    }

    // ---- layout -------------------------------------------------------------

    /** The bottom tabs: Setup for every app, then each watch app's own settings. */
    private enum class Tab(val label: String, val icon: Int) {
        SETUP("Setup", R.drawable.ic_tab_setup),
        BILLY("Billy", R.drawable.ic_tab_billy),
        MAPS("Maps", R.drawable.ic_tab_maps),
        FACE("AdaptiveInfo", R.drawable.ic_tab_face),
    }

    private fun buildTabBar() {
        tabBar.removeAllViews()
        Tab.values().forEach { t ->
            val selected = t == tab
            val color = if (selected) COLOR_ACCENT else COLOR_MUTED
            tabBar.addView(TextView(this).apply {
                text = t.label
                textSize = 14f
                gravity = Gravity.CENTER
                setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(color)
                // Each app's own watch menu icon over its name, as is: 25 px art, scaled up with sharp pixels.
                val icon = getDrawable(t.icon)?.mutate()?.apply {
                    (this as? android.graphics.drawable.BitmapDrawable)?.isFilterBitmap = false
                    setBounds(0, 0, dp(28), dp(28))
                }
                setCompoundDrawables(null, icon, null, null)
                compoundDrawablePadding = dp(3)
                setPadding(dp(4), dp(9), dp(4), dp(10))
                background = GradientDrawable().apply { setColor(if (selected) COLOR_FIELD else COLOR_CARD) }
                setOnClickListener {
                    if (tab != t) {
                        tab = t
                        getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit().putString("tab", t.name).apply()
                        scroll.scrollTo(0, 0)
                        render()
                    }
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun render() {
        content.removeAllViews()
        buildTabBar()
        when (tab) {
            Tab.SETUP -> renderSetup()
            Tab.BILLY -> renderBilly()
            Tab.MAPS -> renderMaps()
            Tab.FACE -> renderFace()
        }
    }

    // ---- Setup: everything every app needs, once ------------------------------------------------

    private fun renderSetup() {
        val missing = missingSteps()
        content.addView(text("Billy Companion", 28f, COLOR_TEXT, bold = true))
        content.addView(text(versionLabel(), 13f, COLOR_MUTED))
        UpdateCheck.available(this)?.let { release ->
            card("Update available: ${release.version}") {
                addView(text(
                    "A new Billy Companion is out with fixes. Download it, open the file to install it over this one, and your setup is kept.",
                    14f, COLOR_MUTED,
                ))
                addView(row(
                    button("Download ${release.version}") { open(release.apkUrl.ifBlank { release.pageUrl }) },
                    button("What's new", primary = false) { open(release.pageUrl) },
                ))
            }
        }
        content.addView(
            text(
                if (missing.isEmpty()) "✓ Ready. Ask Billy anything from your watch." else "${missing.size} step${if (missing.size == 1) "" else "s"} left: ${missing.joinToString(", ")}",
                16f,
                if (missing.isEmpty()) COLOR_GOOD else COLOR_WARN,
                bold = true,
            ).padTop(12),
        )
        content.addView(text(
            "Billy Companion is home base for your watch apps: Billy, Pebble Maps and the AdaptiveInfo watchface. " +
                "Set things up once here; each app's own settings are in the tabs below. Every app also works on its own, " +
                "with its own settings page in the Pebble app.",
            14f, COLOR_MUTED,
        ).padTop(6))
        if (missing.isNotEmpty()) content.addView(row(button("Get the Billy watch app", primary = false) { open(RELEASES_URL) }))

        card("Watch Hub") {
            val hub = com.tombo.billyassistant.companion.hub.Hub.state(this@MainActivity)
            if (!hub.signedIn) {
                addView(text("The easy way to power your watch", 15f, COLOR_ACCENT, bold = true))
                addView(text(
                    "Sign in once and Billy, Pebble Maps and the AdaptiveInfo watchface just work: no API keys, no Google Cloud projects, " +
                        "nothing to copy and paste. You prepay credits and pay only for what you use, at Google's published prices, and " +
                        "credits never expire.\n\nYour email, calendar and other personal data never go to Watch Hub: answers from your " +
                        "own Gemini account go straight from this phone to your watch.",
                    14f, COLOR_MUTED,
                ).padTop(4))
                addView(row(button("Sign in with Google") { hubSignIn() }))
                addView(text("Prefer your own keys? Everything works without Watch Hub too: see Your own keys below.", 13f, COLOR_MUTED).padTop(4))
            } else {
                addView(text("Signed in as ${hub.email.ifBlank { "your Google account" }}.", 15f, COLOR_TEXT))
                addView(text(
                    if (hub.balance.isBlank()) "Balance: tap Refresh." else "Balance: ${hub.balance}",
                    15f, COLOR_GOOD, bold = true,
                ).padTop(4))
                addView(text("Use Watch Hub with:", 14f, COLOR_MUTED).padTop(8))
                val ownKeys = settingsStore.load().let { s -> listOfNotNull("Gemini".takeIf { s.geminiApiKey.isNotBlank() }, "Google Maps".takeIf { s.googleMapsApiKey.isNotBlank() }) }
                addView(checkBox(
                    "Billy" + if (ownKeys.isNotEmpty()) " (even with my own ${ownKeys.joinToString(" and ")} key)" else "",
                    hub.preferHub || ownKeys.isEmpty(),
                    enabled = ownKeys.isNotEmpty(),
                ) { on -> com.tombo.billyassistant.companion.hub.Hub.setPreferHub(this@MainActivity, on) })
                addView(checkBox("Pebble Maps", hub.useMaps) { on ->
                    com.tombo.billyassistant.companion.hub.Hub.setUse(this@MainActivity, com.tombo.billyassistant.companion.hub.Hub.App.MAPS, on)
                    com.tombo.billyassistant.companion.pebble.PebbleMapsLink.sendHub(this@MainActivity, force = true)
                    hubSourceForApp(WatchSettings.App.MAPS, on)
                })
                addView(checkBox("The AdaptiveInfo watchface", hub.useFace) { on ->
                    com.tombo.billyassistant.companion.hub.Hub.setUse(this@MainActivity, com.tombo.billyassistant.companion.hub.Hub.App.FACE, on)
                    hubSourceForApp(WatchSettings.App.FACE, on)
                })
                addView(text("Pebble Maps and the watchface pick up the change the next time they open.", 13f, COLOR_MUTED))
                addView(row(
                    button("Manage account") { hubAccount() },
                    button("Refresh", primary = false) { hubRefresh() },
                    button("Sign out", primary = false) { hubSignOut() },
                ))
            }
            addView(status(hubStatus))
        }

        card("Your own keys") {
            val settings = settingsStore.load()
            val hubOn = com.tombo.billyassistant.companion.hub.Hub.gateway(this@MainActivity) != null
            addView(text(
                if (hubOn) "Optional with Watch Hub. A key saved here is used for Billy instead of the hub, unless you chose the hub above."
                else "Billy thinks with Google's Gemini, using your own free key. Pebble Maps and the watchface take their own keys in their settings pages in the Pebble app; keys never leave the app that uses them.",
                14f, COLOR_MUTED,
            ))
            addView(text("Gemini API key (for Billy)", 15f, COLOR_TEXT, bold = true).padTop(10))
            if (settings.geminiApiKey.isBlank() && !hubOn) {
                addView(text(
                    "1. Tap Get a free key and sign in with Google.\n" +
                        "2. Tap Create API key (accept the terms if asked).\n" +
                        "3. Tap the copy icon next to the key.\n" +
                        "4. Come back and tap Paste & test.\n" +
                        "The free tier is plenty for everyday use.",
                    14f, COLOR_MUTED,
                ))
            }
            val input = EditText(this@MainActivity).apply {
                setText(settings.geminiApiKey)
                hint = "Paste your key"
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setTextColor(COLOR_TEXT)
                setHintTextColor(COLOR_MUTED)
                background = rounded(COLOR_FIELD, COLOR_STROKE)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            addView(input, matchWrap().apply { topMargin = dp(8) })
            if (settings.geminiApiKey.isBlank()) {
                addView(row(
                    button("Get a free key", primary = false) { open("https://aistudio.google.com/app/apikey") },
                    button("Paste & test") {
                        val pasted = clipboardText()
                        if (pasted.isBlank()) toastStatus("Copy your key first.") else { input.setText(pasted); saveAndTestKey(pasted) }
                    },
                ))
                addView(row(button("Save & test what I typed", primary = false) { saveAndTestKey(input.text.toString()) }))
            } else {
                addView(row(
                    button("Save & test") { saveAndTestKey(input.text.toString()) },
                    button("Get a new key", primary = false) { open("https://aistudio.google.com/app/apikey") },
                ))
            }
            addView(status(keyStatus.ifBlank { if (settings.geminiApiKey.isBlank()) "" else "Saved." }))

            addView(text("Google Maps key (optional)", 15f, COLOR_TEXT, bold = true).padTop(12))
            addView(text("Adds route lines to Billy's maps and finds the exact place you mean. Places, hours and travel questions work without it.", 13f, COLOR_MUTED))
            val mapsInput = EditText(this@MainActivity).apply {
                setText(settings.googleMapsApiKey)
                hint = "Maps API key"
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setTextColor(COLOR_TEXT)
                setHintTextColor(COLOR_MUTED)
                background = rounded(COLOR_FIELD, COLOR_STROKE)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            addView(mapsInput, matchWrap().apply { topMargin = dp(6) })
            addView(row(button("Save", primary = false) {
                settingsStore.save(settingsStore.load().copy(googleMapsApiKey = mapsInput.text.toString().trim()))
                toastStatus("Maps key saved.")
            }))
        }

        card("Phone access") {
            addView(text("Turn on what you want Billy to do on this phone.", 14f, COLOR_MUTED))
            if (runtimePermissionsMissing().isNotEmpty()) {
                addView(row(button("Allow all") { permissionLauncher.launch(runtimePermissionsMissing().toTypedArray()) }))
            }
            accessRow("Location", "Weather, \"near me\", maps.", hasLocation() && hasBackgroundLocation()) {
                if (!hasLocation()) {
                    permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                } else {
                    openAppSettings("Choose \"Allow all the time\" so Billy can use location while the screen is off.")
                }
            }
            accessRow("Photos", "Find and show your photos.", hasPhotos()) { permissionLauncher.launch(photoPermissions()) }
            accessRow("Contacts", "Text and call people by name.", granted(Manifest.permission.READ_CONTACTS)) {
                permissionLauncher.launch(arrayOf(Manifest.permission.READ_CONTACTS))
            }
            accessRow("Text messages", "Send SMS (you confirm on the watch).", granted(Manifest.permission.SEND_SMS)) {
                permissionLauncher.launch(arrayOf(Manifest.permission.SEND_SMS))
            }
            accessRow("Phone calls", "Call contacts (you confirm on the watch).", granted(Manifest.permission.CALL_PHONE)) {
                permissionLauncher.launch(arrayOf(Manifest.permission.CALL_PHONE))
            }
            accessRow("Notifications & music", "Read and reply to messages, control what's playing, and follow Google Maps' directions for Pebble Maps.", BillyNotificationListener.isEnabled(this@MainActivity)) {
                explainThen("Find Billy in the list and turn it on.") {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
            }
            accessRow("Open apps from the watch", "Navigation, music, and opening apps while the phone is locked.", Settings.canDrawOverlays(this@MainActivity)) {
                explainThen("Turn on \"Allow display over other apps\" for Billy. Android needs this to open apps from the background.") {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
            }
            accessRow("Stay connected when the screen is off", "Lets Billy answer quickly while your phone is asleep.", isBatteryExempt()) {
                requestBatteryExemption()
            }
            accessRow("Problem alerts", "Tells you when an answer fails or is slow, with a one-tap bug report.", ProblemReporter.canPost(this@MainActivity)) {
                if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
                    permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                } else {
                    runCatching {
                        startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                        )
                    }
                }
            }
        }

        card("Google account (optional)") {
            val own = OwnGoogleProject.isConnected(this@MainActivity)
            val granted = authStore.grantedScopes()
            val connected = own || granted.containsAll(GoogleApiScopes.allUseful)
            if (!connected) {
                addView(text(
                    "Lets Billy use your Calendar, Tasks, Gmail, Drive & Docs, and Contacts. " +
                        "You make a free Google project of your own, once; the app walks you through it with a button for each step.",
                    14f, COLOR_MUTED,
                ))
            } else if (own) {
                addView(text("Connected as ${OwnGoogleProject.email(this@MainActivity).ifBlank { "your Google account" }}.", 14f, COLOR_MUTED))
            }
            if (connected || granted.isNotEmpty()) {
                GOOGLE_SERVICES.forEach { (label, scopes) -> addView(checkRow(label, granted.containsAll(scopes))) }
            }
            addView(row(button(if (connected) "Google settings" else "Set up Google", primary = !connected) {
                startActivity(Intent(this@MainActivity, GoogleSetupActivity::class.java))
            }))
            addView(status(googleStatus))
        }

        card("Your Gemini account (optional)") {
            addView(text(
                "Lets Billy ask your own Gemini for things only it can reach: your Google Photos library, Gemini's saved info and past chats, Gems, Keep, and YouTube. It can't control Google Home devices: Google doesn't allow that from the Gemini website. " +
                    "The AdaptiveInfo watchface can use it too (see its tab), and Pebble Maps uses it to find where trips you start in Google Maps go.\n\n" +
                    "Experimental: it uses the Gemini website the way a browser does, which Google doesn't officially support. If it ever stops working, Billy tells you so and asks you to sign in again here; it won't quietly answer from somewhere else. Your sign-in stays on this phone.",
                14f,
                COLOR_MUTED,
            ))
            val state = GeminiAccountBridge.state(this@MainActivity)
            val signedIn = GeminiAccountBridge.isSignedIn(this@MainActivity)
            val headline = when {
                state == GeminiAccountBridge.State.WORKING -> "✓ On" + GeminiAccountBridge.lastSuccessAt(this@MainActivity).takeIf { it > 0 }
                    ?.let { " · last answer ${android.text.format.DateUtils.getRelativeTimeSpanString(it)}" }.orEmpty()
                state == GeminiAccountBridge.State.NEEDS_ATTENTION -> "✗ Gemini account link needs attention. " + GeminiAccountBridge.lastError(this@MainActivity)
                signedIn -> "Off"
                else -> "Not set up"
            }
            addView(status(headline).also { it.visibility = View.VISIBLE })
            when {
                state == GeminiAccountBridge.State.WORKING -> {
                    addView(row(
                        button("Test") { testMyGemini() },
                        button("Turn off", primary = false) { GeminiAccountBridge.setEnabled(this@MainActivity, false); render() },
                        button("Sign out", primary = false) { signOutMyGemini() },
                    ))
                }
                state == GeminiAccountBridge.State.NEEDS_ATTENTION -> {
                    addView(row(
                        button("Sign in again") { startActivity(Intent(this@MainActivity, GeminiSignInActivity::class.java)) },
                        button("Turn off", primary = false) { GeminiAccountBridge.setEnabled(this@MainActivity, false); render() },
                    ))
                    addView(row(button("Use Chrome's sign-in (root)", primary = false) { importChromeSignIn() }))
                }
                signedIn -> {
                    addView(row(
                        button("Turn on") { GeminiAccountBridge.setEnabled(this@MainActivity, true); render() },
                        button("Sign out", primary = false) { signOutMyGemini() },
                    ))
                }
                else -> {
                    addView(row(button("Sign in to Gemini") { startActivity(Intent(this@MainActivity, GeminiSignInActivity::class.java)) }))
                    addView(row(button("Use Chrome's sign-in (root)", primary = false) { importChromeSignIn() }))
                }
            }
            GeminiAccountBridge.lastModel.takeIf { it.isNotBlank() && signedIn }?.let {
                addView(text("Last answer used: $it", 13f, COLOR_MUTED).padTop(6))
            }
            if (signedIn && GeminiAccountBridge.hasLastReply(this@MainActivity)) {
                addView(row(button("Save last reply (for fixing)", primary = false) {
                    val name = GeminiAccountBridge.exportLastReply(this@MainActivity)
                    myGeminiStatus = if (name != null) "✓ Saved to Downloads as $name" else "✗ Couldn't save it."
                    render()
                }))
            }
            addView(status(myGeminiStatus))
        }

        card("Get the watch apps") {
            addView(text("Install them from the Pebble app's store, or from their pages:", 14f, COLOR_MUTED))
            addView(row(
                button("Billy", primary = false) { open(RELEASES_URL) },
                button("Pebble Maps", primary = false) { open(PEBBLE_MAPS_URL) },
                button("AdaptiveInfo", primary = false) { open(ADAPTIVEINFO_URL) },
            ))
        }
    }

    /** With the hub picked for a watch app in Setup, also set the app's own "where Google services come from". */
    private fun hubSourceForApp(app: WatchSettings.App, on: Boolean) {
        val st = WatchSettings.state(this, app)
        val item = schemaItem(st.schema, "apiSource") ?: return
        val options = item.optJSONArray("options") ?: return
        val values = (0 until options.length()).mapNotNull { options.optJSONArray(it)?.opt(0)?.toString() }
        val want = if (on) "hub" else "own"
        if (want in values && st.values.optString("apiSource") != want) WatchSettings.change(this, app, "apiSource", want)
    }

    // ---- Billy -------------------------------------------------------------------------------------

    private fun renderBilly() {
        content.addView(text("Billy", 28f, COLOR_TEXT, bold = true))
        content.addView(text("Your assistant on the watch. These are the same settings as Billy's page in the Pebble app.", 14f, COLOR_MUTED).padTop(4))

        val schema = BillyWatchSettings.schema()
        val values = BillyWatchSettings.values(this)
        renderSchema(schema, values) { key, value -> BillyWatchSettings.change(this, key, value); render() }
        val pending = BillyWatchSettings.pending(this).length()
        if (pending > 0) content.addView(text("Waiting for Billy to open on your watch to save ${if (pending == 1) "this change" else "$pending changes"}.", 13f, COLOR_WARN).padTop(8))

        card("Directions") {
            addView(text("When you ask Billy for directions, show them on:", 14f, COLOR_MUTED))
            val current = settingsStore.load().navigationHandling
            val group = android.widget.RadioGroup(this@MainActivity)
            com.tombo.billyassistant.companion.settings.NavigationHandling.values().forEachIndexed { index, option ->
                group.addView(android.widget.RadioButton(this@MainActivity).apply {
                    id = 7100 + index
                    text = option.label
                    textSize = 15f
                    setTextColor(COLOR_TEXT)
                    isChecked = option == current
                })
            }
            group.setOnCheckedChangeListener { _, checkedId ->
                val picked = com.tombo.billyassistant.companion.settings.NavigationHandling.values().getOrNull(checkedId - 7100) ?: return@setOnCheckedChangeListener
                settingsStore.save(settingsStore.load().copy(navigationHandling = picked))
                toastStatus("Directions: ${picked.label}.")
            }
            addView(group, matchWrap())
            addView(text(
                "Watch only opens Pebble Maps on your watch. Both starts Google Maps and Pebble Maps together and keeps them in step " +
                    "(Mirror mode). Ask each time shows a choice on the watch.",
                13f, COLOR_MUTED,
            ))
        }

        card("Memory") {
            addView(text(memoryStatus.ifBlank { profileStore.load().statusSummary() }, 14f, COLOR_MUTED))
            addView(row(
                button("Add memory") { addMemory() },
                button("Import Profile Pack", primary = false) { profilePackLauncher.launch(arrayOf("text/markdown", "text/plain", "*/*")) },
            ))
            addView(row(
                button("What's a Profile Pack?", primary = false) { profilePackHelp() },
                button("Clear", primary = false) { confirmClear() },
            ))
        }

        card("Billy and your watchface") {
            addView(text("Paste the connector link from the AdaptiveInfo watchface's settings (Connector, Make a connector link). Then ask Billy what's on your watchface, have it put something there, or change it (\"show the weather bigger\"). Treat the link like a password.", 14f, COLOR_MUTED))
            val linkInput = EditText(this@MainActivity).apply {
                setText(settingsStore.load().adaptiveInfoUrl)
                hint = "AdaptiveInfo connector link"
                minLines = 2
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setTextColor(COLOR_TEXT)
                setHintTextColor(COLOR_MUTED)
                background = rounded(COLOR_FIELD, COLOR_STROKE)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            addView(linkInput, matchWrap())
            addView(row(button("Save", primary = false) {
                val link = linkInput.text.toString().filterNot { it.isWhitespace() }
                val saved = settingsStore.load().copy(adaptiveInfoUrl = link)
                settingsStore.save(saved)
                val ok = link.isEmpty() || com.tombo.billyassistant.companion.adaptiveinfo.AdaptiveInfoLink { link }.configured()
                toastStatus(if (ok) "Saved." else "Saved, but that doesn't look like an AdaptiveInfo connector link. Copy it again from the watchface settings.")
            }))
        }

        card("Test from the phone") {
            addView(text("Type a prompt and Billy opens on the watch with it.", 14f, COLOR_MUTED))
            val promptInput = EditText(this@MainActivity).apply {
                hint = "What's the weather tomorrow?"
                setTextColor(COLOR_TEXT)
                setHintTextColor(COLOR_MUTED)
                background = rounded(COLOR_FIELD, COLOR_STROKE)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            addView(promptInput, matchWrap())
            addView(row(button("Send to watch") { sendToWatch(promptInput.text.toString()) }))
            addView(status(testStatus))
        }

        card("Troubleshooting") {
            addView(text("Package: $packageName\nSigning SHA-1: ${signingSha1()}", 13f, COLOR_MUTED).also { it.setTextIsSelectable(true) })
            addView(row(button("Save Billy's last answer (for fixing)", primary = false) {
                val name = DebugFiles.exportToDownloads(this@MainActivity, "billy-last-answer", listOf(
                    "Billy's last answer" to DebugFiles.lastTurn(this@MainActivity),
                    "Gemini account: last reply" to GeminiAccountBridge.lastReplyFile(this@MainActivity),
                    "Gemini account: picture attempts" to GeminiAccountBridge.imageLogFile(this@MainActivity),
                    "Billy turn reports (last 30; timings and device state, no prompts or answers)" to DiagnosticsLog.file(this@MainActivity),
                    "Pebble plugins Billy can see" to com.tombo.billyassistant.companion.agent.tools.PluginCatalog.debugFile(this@MainActivity),
                    "Google Maps navigation, as Billy last read it (Mirror mode)" to com.tombo.billyassistant.companion.navigation.GoogleMapsNav.lastSeenFile(this@MainActivity),
                    "Google Maps destination, as Billy last read it (Mirror mode)" to com.tombo.billyassistant.companion.navigation.MapsDestinationWatcher.debugFile(this@MainActivity),
                ))
                toastStatus(if (name != null) "Saved to Downloads as $name" else "Nothing to save yet.")
            }))
            addView(row(button("Forget Google sign-in", primary = false) {
                if (OwnGoogleProject.isConnected(this@MainActivity)) OwnGoogleProject.disconnect(this@MainActivity) else authStore.clear()
                googleStatus = "Forgotten."
                render()
            }))
        }
    }

    // ---- Pebble Maps ---------------------------------------------------------------------------------

    private fun renderMaps() {
        content.addView(text("Pebble Maps", 28f, COLOR_TEXT, bold = true))
        val st = WatchSettings.state(this, WatchSettings.App.MAPS)
        val pm = com.tombo.billyassistant.companion.navigation.MirrorBridge
        val hub = com.tombo.billyassistant.companion.hub.Hub.state(this)
        card("On your watch") {
            val seen = pm.pebbleMapsSeen(this@MainActivity) || st.heardAt > 0
            addView(text(
                if (!seen) "Billy hasn't heard from Pebble Maps yet. Install it from the Pebble app's store (version 1.27 or newer) and open it once on your watch."
                else "Google services: " + if (hub.signedIn && hub.useMaps) "Watch Hub (set in Setup)." else "your own Google Maps key, entered in Pebble Maps' settings in the Pebble app.",
                14f, COLOR_MUTED,
            ))
            if (!seen) addView(row(button("Get Pebble Maps", primary = false) { open(PEBBLE_MAPS_URL) }))
        }
        renderSynced(WatchSettings.App.MAPS, st, "Pebble Maps")

        card("Trips you start on the phone") {
            val bits = pm.pebbleMapsMirror(this@MainActivity)
            val from = listOfNotNull(
                "from the phone".takeIf { bits and pm.FROM_PHONE != 0 },
                "from the watch".takeIf { bits and pm.FROM_WATCH != 0 },
                "from Billy".takeIf { bits and pm.FROM_BILLY != 0 },
            )
            addView(text(
                if (!pm.pebbleMapsSeen(this@MainActivity)) "Pebble Maps mirrors Google Maps once it has talked to Billy."
                else "Pebble Maps mirrors trips " + if (from.isEmpty()) "never (change it above, under Mirror with Google Maps)." else from.joinToString(", ") + ".",
                14f, COLOR_MUTED,
            ))
            if (bits and pm.FROM_PHONE != 0) {
                if (!BillyNotificationListener.isEnabled(this@MainActivity)) {
                    addView(text("To mirror trips you start in Google Maps, turn on \"Notifications & music\" in Setup, Phone access (Billy reads Google Maps' directions from its notification).", 13f, COLOR_WARN).padTop(4))
                }
                val seeing = com.tombo.billyassistant.companion.navigation.MapsDestinationWatcher.isEnabled(this@MainActivity)
                val gemini = GeminiAccountBridge.isSignedIn(this@MainActivity)
                addView(text(
                    when {
                        seeing -> "Billy reads where they go from Google Maps' directions screen, so Pebble Maps shows the same route, with its line, right away."
                        gemini -> "The watch shows Google Maps' turns at once, then Billy finds where the trip goes in your Google My Activity (Maps) on this phone and the watch switches to the same route, with its line, usually within a minute. Needs Web & App Activity on in your Google account."
                        else -> "The watch shows Google Maps' turns, without a route line. Sign in to your Gemini account in Setup and Billy can find where they go in your Google My Activity (Maps), on this phone."
                    },
                    13f, COLOR_MUTED,
                ).padTop(4))
                if (!seeing) {
                    addView(text(
                        "Optional, for the line right away and when Web & App Activity is off: Accessibility, Billy: Google Maps destination for your watch. It reads only Google Maps.",
                        12f, COLOR_MUTED,
                    ).padTop(2))
                    addView(row(button("Open Accessibility settings", primary = false) {
                        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    }))
                }
            }
        }
    }

    // ---- AdaptiveInfo ----------------------------------------------------------------------------------

    private fun renderFace() {
        content.addView(text("AdaptiveInfo", 28f, COLOR_TEXT, bold = true))
        val st = WatchSettings.state(this, WatchSettings.App.FACE)
        val hub = com.tombo.billyassistant.companion.hub.Hub.state(this)
        card("On your watch") {
            addView(text(
                if (st.heardAt == 0L) "Billy hasn't heard from the AdaptiveInfo watchface yet. With it on your watch, the connection check below shows how far the two get."
                else "Google services: " + if (hub.signedIn && hub.useFace) "Watch Hub (set in Setup)." else "your own keys, entered in the watchface's settings in the Pebble app.",
                14f, COLOR_MUTED,
            ))
            if (st.heardAt == 0L) addView(row(button("Get AdaptiveInfo", primary = false) { open(ADAPTIVEINFO_URL) }))
        }

        card("Your Gemini account") {
            val signedIn = GeminiAccountBridge.isSignedIn(this@MainActivity)
            val shared = com.tombo.billyassistant.companion.pebble.FaceLink.isAllowed(this@MainActivity)
            addView(text(
                when {
                    !signedIn -> "Sign in to your Gemini account in Setup and the watchface can ask it about your email, calendar and plans for its cards, privately: answers go straight to your watch through Bluetooth."
                    shared -> "✓ The watchface can ask your Gemini for its cards (your email, calendar and plans). The answers go straight to your watch through Bluetooth, never to any other server, and those chats are deleted from your Gemini history."
                    else -> "The watchface can't use your Gemini. Turn this on to let it ask about your email, calendar and plans for its cards, privately: answers go straight to your watch through Bluetooth."
                },
                14f, COLOR_MUTED,
            ))
            if (signedIn) addView(row(button(if (shared) "Stop sharing with the watchface" else "Share with the watchface", primary = !shared) {
                com.tombo.billyassistant.companion.pebble.FaceLink.setAllowed(this@MainActivity, !shared)
                render()
            }))
        }
        faceLinkCard()
        renderSynced(WatchSettings.App.FACE, st, "the watchface")
    }

    /** How far messages between the watchface and Billy get, step by step, and a test of it. */
    private fun faceLinkCard() {
        val link = com.tombo.billyassistant.companion.pebble.FaceLinkLog.state(this)
        val ok = com.tombo.billyassistant.companion.pebble.FaceLinkLog.broken(link) == com.tombo.billyassistant.companion.pebble.FaceLinkLog.Broken.NONE
        card("Connection check") {
            addView(text(com.tombo.billyassistant.companion.pebble.FaceLinkLog.explain(link), 14f, if (ok) COLOR_MUTED else COLOR_WARN))
            com.tombo.billyassistant.companion.pebble.FaceLinkLog.steps(link) { at ->
                if (at == 0L) "never" else android.text.format.DateUtils.getRelativeTimeSpanString(at, System.currentTimeMillis(), 0L).toString()
            }.forEach { (done, line) -> addView(text((if (done) "✓ " else "✗ ") + line, 13f, COLOR_MUTED)) }
            addView(text("Billy " + com.tombo.billyassistant.companion.UpdateCheck.installedVersionName(this@MainActivity), 12f, COLOR_MUTED))
            addView(row(button("Test now", primary = false) {
                toastStatus("Testing. Keep AdaptiveInfo open on the watch.")
                Thread {
                    val result = kotlinx.coroutines.runBlocking { com.tombo.billyassistant.companion.pebble.FaceLink.test(this@MainActivity) }
                    runOnUiThread {
                        if (!isDestroyed) {
                            toastStatus(if (result == com.tombo.billyassistant.companion.pebble.FaceLinkLog.OK) "The watch took it." else "Didn't get through.")
                            if (tab == Tab.FACE) render()
                        }
                    }
                }.start()
            }))
        }
    }

    /** A watch app's own settings, as it described them, kept in step with its settings page. */
    private fun renderSynced(app: WatchSettings.App, st: WatchSettings.State, name: String) {
        val schema = st.schema
        if (schema == null) {
            card("Settings") {
                addView(text(
                    "The settings of ${app.title} show up here once it has talked to Billy: open it on your watch and give it a moment. " +
                        "(It needs a recent version. You can always change everything in its settings page in the Pebble app.)",
                    14f, COLOR_MUTED,
                ))
                addView(row(button("Ask again", primary = false) {
                    WatchSettings.refresh(this@MainActivity, app)
                    toastStatus("Asked. Keep ${app.title} open on the watch.")
                }))
            }
            return
        }
        renderSchema(schema, st.values) { key, value -> WatchSettings.change(this, app, key, value); render() }
        val pending = st.pending.length()
        val note = when {
            pending > 0 -> "Waiting for ${app.title} to open on your watch to save ${if (pending == 1) "this change" else "$pending changes"}."
            st.refused.isNotEmpty() -> "${app.title} didn't take: ${st.refused.joinToString(", ")}."
            else -> "Changes here go straight to $name, and changes in its own settings page show up here."
        }
        content.addView(text(note, 13f, if (pending > 0 || st.refused.isNotEmpty()) COLOR_WARN else COLOR_MUTED).padTop(8))
        content.addView(row(button("Load again", primary = false) {
            WatchSettings.refresh(this, app)
            toastStatus("Asked ${app.title} (it needs to be open on the watch).")
        }))
    }

    private fun schemaItem(schema: JSONObject?, key: String): JSONObject? {
        val sections = schema?.optJSONArray("sections") ?: return null
        for (i in 0 until sections.length()) {
            val items = sections.optJSONObject(i)?.optJSONArray("items") ?: continue
            for (j in 0 until items.length()) items.optJSONObject(j)?.takeIf { it.optString("key") == key }?.let { return it }
        }
        return null
    }

    /** Draws settings described in the watch apps' schema format (see sync/WatchSettings). */
    private fun renderSchema(schema: JSONObject, values: JSONObject, onChange: (String, Any) -> Unit) {
        val sections = schema.optJSONArray("sections") ?: return
        for (i in 0 until sections.length()) {
            val section = sections.optJSONObject(i) ?: continue
            val items = section.optJSONArray("items") ?: continue
            card(section.optString("title").ifBlank { "Settings" }) {
                section.optString("help").takeIf { it.isNotBlank() }?.let { addView(text(it, 13f, COLOR_MUTED)) }
                for (j in 0 until items.length()) {
                    val item = items.optJSONObject(j) ?: continue
                    if (!shown(item, values)) continue
                    settingView(item, values, onChange)?.let { addView(it) }
                }
            }
        }
    }

    private fun shown(item: JSONObject, values: JSONObject): Boolean {
        val cond = item.optJSONObject("if") ?: return true
        val v = values.opt(cond.optString("key")) ?: return false
        cond.optJSONArray("in")?.let { list -> return (0 until list.length()).any { list.opt(it)?.toString() == v.toString() } }
        return cond.opt("eq")?.toString() == v.toString()
    }

    private fun settingView(item: JSONObject, values: JSONObject, onChange: (String, Any) -> Unit): View? {
        val key = item.optString("key")
        val label = item.optString("label")
        val help = item.optString("help").takeIf { it.isNotBlank() }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
        when (item.optString("type")) {
            "note" -> return text(item.optString("text"), 13f, COLOR_MUTED).padTop(4)
            "toggle" -> {
                box.addView(checkBox(label, values.optBoolean(key)) { on -> onChange(key, on) })
                help?.let { box.addView(text(it, 12f, COLOR_MUTED)) }
            }
            "choice" -> {
                val options = item.optJSONArray("options") ?: return null
                val pairs = (0 until options.length()).mapNotNull { options.optJSONArray(it) }.map { it.opt(0) to it.optString(1) }
                val current = values.opt(key)
                val currentLabel = pairs.firstOrNull { it.first?.toString() == current?.toString() }?.second ?: current?.toString().orEmpty()
                box.addView(text(label, 15f, COLOR_TEXT))
                help?.let { box.addView(text(it, 12f, COLOR_MUTED)) }
                box.addView(button("$currentLabel  ▾", primary = false) {
                    val picked = pairs.indexOfFirst { it.first?.toString() == current?.toString() }
                    AlertDialog.Builder(this)
                        .setTitle(label)
                        .setSingleChoiceItems(pairs.map { it.second }.toTypedArray(), picked) { dialog, which ->
                            dialog.dismiss()
                            pairs.getOrNull(which)?.first?.let { if (it.toString() != current?.toString()) onChange(key, it) }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }.also { it.layoutParams = matchWrap().apply { topMargin = dp(4) } })
            }
            "number" -> {
                val min = item.optDouble("min", 0.0)
                val max = item.optDouble("max", 100.0)
                val step = item.optDouble("step", 1.0).takeIf { it > 0 } ?: 1.0
                val unit = item.optString("unit")
                val steps = ((max - min) / step).toInt().coerceAtLeast(1)
                val now = values.optDouble(key, min).coerceIn(min, max)
                fun show(v: Double) = (if (step % 1.0 == 0.0) v.toLong().toString() else "%.1f".format(v)) + if (unit.isNotBlank()) " $unit" else ""
                val title = text("$label: ${show(now)}", 15f, COLOR_TEXT)
                box.addView(title)
                help?.let { box.addView(text(it, 12f, COLOR_MUTED)) }
                box.addView(android.widget.SeekBar(this).apply {
                    this.max = steps
                    progress = ((now - min) / step).toInt()
                    setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: android.widget.SeekBar, p: Int, fromUser: Boolean) { title.text = "$label: ${show(min + p * step)}" }
                        override fun onStartTrackingTouch(bar: android.widget.SeekBar) {}
                        override fun onStopTrackingTouch(bar: android.widget.SeekBar) {
                            val v = min + bar.progress * step
                            onChange(key, if (step % 1.0 == 0.0 && min % 1.0 == 0.0) v.toLong() else v)
                        }
                    })
                }, matchWrap())
            }
            "text" -> {
                box.addView(text(label, 15f, COLOR_TEXT))
                help?.let { box.addView(text(it, 12f, COLOR_MUTED)) }
                val input = EditText(this).apply {
                    setText(values.optString(key))
                    isSingleLine = true
                    setTextColor(COLOR_TEXT)
                    setHintTextColor(COLOR_MUTED)
                    background = rounded(COLOR_FIELD, COLOR_STROKE)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    item.optInt("max", 0).takeIf { it > 0 }?.let { filters = arrayOf(android.text.InputFilter.LengthFilter(it)) }
                }
                box.addView(input, matchWrap().apply { topMargin = dp(4) })
                box.addView(row(button("Save", primary = false) { onChange(key, input.text.toString().trim()) }))
            }
            else -> return null
        }
        return box
    }

    private fun checkBox(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) = CheckBox(this).apply {
        text = label
        textSize = 15f
        setTextColor(if (enabled) COLOR_TEXT else COLOR_MUTED)
        isChecked = checked
        isEnabled = enabled
        setOnCheckedChangeListener { _, on -> onChange(on) }
    }

    private fun missingSteps(): List<String> = buildList {
        if (settingsStore.load().geminiApiKey.isBlank() && com.tombo.billyassistant.companion.hub.Hub.gateway(this@MainActivity) == null) add("Gemini key")
        if (!hasLocation()) add("Location")
    }

    // ---- actions --------------------------------------------------------------

    private fun saveAndTestKey(raw: String) {
        val key = raw.filterNot { it.isWhitespace() }
        settingsStore.save(settingsStore.load().copy(geminiApiKey = key))
        keyStatus = "Testing..."
        render()
        Thread {
            val result = GeminiClient().testKey(key)
            runOnUiThread {
                keyStatus = when (result) {
                    is GeminiKeyTestResult.Passed -> "✓ ${result.message}"
                    is GeminiKeyTestResult.Failed -> "✗ ${result.reason}"
                }
                render()
            }
        }.start()
    }

    private fun connectGoogle() {
        googleStatus = "Opening Google sign-in..."
        render()
        googleAuth.requestAccess(GoogleApiScopes.allUseful) { result ->
            runOnUiThread { handleGoogleResult(result, allowConsentUi = true) }
        }
    }

    private fun handleGoogleResult(result: GoogleApiAuthorizationResult, allowConsentUi: Boolean) {
        when (result) {
            is GoogleApiAuthorizationResult.Authorized -> {
                authStore.saveGrant(result.grantedScopes.filter { it.isNotBlank() }, result.accessToken)
                googleStatus = "✓ Connected."
            }
            is GoogleApiAuthorizationResult.NeedsUserConsent -> {
                if (allowConsentUi) {
                    runCatching {
                        consentLauncher.launch(IntentSenderRequest.Builder(result.pendingIntent.intentSender).build())
                    }.onFailure { googleStatus = "✗ Couldn't open Google consent: ${it.message}" }
                } else {
                    googleStatus = "✗ Google still wants consent. If this repeats, the Google Cloud OAuth client may not match this app's SHA-1 (see Advanced)."
                }
            }
            is GoogleApiAuthorizationResult.Failed -> googleStatus = "✗ ${result.reason}"
        }
        render()
    }

    private fun testMyGemini() {
        myGeminiStatus = "Asking your Gemini..."
        render()
        Thread {
            val reply = GeminiAccountBridge.ask(this, "In one short sentence, what's something you know about me? If nothing, just say hello.")
            runOnUiThread {
                myGeminiStatus = when (reply) {
                    is GeminiAccountBridge.Reply.Answer -> "✓ ${reply.text.take(200)}"
                    is GeminiAccountBridge.Reply.Failed -> "✗ ${if (reply.reason == "signed_out") "Signed out. Tap Sign in again." else reply.reason}"
                }
                render()
            }
        }.start()
    }

    private fun importChromeSignIn() {
        explainThen("Billy will ask for root access to copy your Google sign-in from Chrome into its own private storage on this phone. Sign in to gemini.google.com in Chrome first.") {
            myGeminiStatus = "Copying from Chrome..."
            render()
            Thread {
                val error = GeminiAccountBridge.importFromChrome(this)
                val ok = error == null && GeminiAccountBridge.verifySignIn(this)
                if (ok) GeminiAccountBridge.markSignedIn(this)
                runOnUiThread {
                    myGeminiStatus = when {
                        ok -> "✓ Signed in using Chrome."
                        error != null -> "✗ $error"
                        else -> "✗ Copied, but Gemini still isn't signed in. Try Sign in to Gemini instead."
                    }
                    render()
                }
            }.start()
        }
    }

    private fun signOutMyGemini() {
        GeminiAccountBridge.signOut(this)
        myGeminiStatus = "Signed out."
        render()
    }

    private fun sendToWatch(prompt: String) {
        val text = prompt.trim()
        if (text.isEmpty()) return
        testStatus = "Sending..."
        render()
        lifecycleScope.launch {
            val store = PendingWatchPromptStore(this@MainActivity)
            store.save(text)
            val watches = PebbleWatchStore(this@MainActivity).lastWatch()?.let { listOf(it) }
            val sender = DefaultPebbleSender(this@MainActivity)
            try {
                sender.startAppOnTheWatch(BillyPebbleProtocol.APP_UUID, watches)
                delay(900)
                if (store.peek() == text) {
                    sender.sendDataToPebble(
                        BillyPebbleProtocol.APP_UUID,
                        mapOf(BillyPebbleProtocol.WATCH_PROMPT to PebbleDictionaryItem.Text(text.take(240))),
                        watches,
                    )
                    store.clearIf(text)
                }
                testStatus = "✓ Sent. Check your watch."
            } catch (e: Exception) {
                testStatus = "✗ ${e.message ?: e.javaClass.simpleName}"
            } finally {
                sender.close()
            }
            render()
        }
    }

    private fun addMemory() {
        val input = EditText(this@MainActivity).apply {
            hint = "My dog is named Scout."
            minLines = 2
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("Something Billy should remember")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val memory = profileStore.addMemory(input.text.toString(), source = "companion")
                memoryStatus = if (memory == null) "Nothing saved." else "Remembered: ${memory.fact}"
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun importProfilePack(uri: Uri) {
        Thread {
            val parsed = runCatching {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val bytes = stream.readBytes()
                    require(bytes.size <= 4 * 1024 * 1024) { "File is too large." }
                    BillyProfilePackParser.parseMarkdown(bytes.toString(Charsets.UTF_8))
                } ?: error("Couldn't open the file.")
            }
            runOnUiThread {
                parsed.fold(onSuccess = ::confirmProfilePack, onFailure = {
                    memoryStatus = "Import failed: ${it.message}"
                    render()
                })
            }
        }.start()
    }

    private fun confirmProfilePack(parsed: BillyProfilePackParseResult) {
        if (parsed.facts.isEmpty()) {
            memoryStatus = parsed.summary()
            render()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Import Profile Pack?")
            .setMessage(parsed.summary() + "\n\n" + parsed.facts.take(5).joinToString("\n") { "- ${it.fact}" })
            .setPositiveButton("Import") { _, _ ->
                val stored = profileStore.importProfilePack(parsed.facts)
                memoryStatus = "Imported ${stored.imported} facts."
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun profilePackHelp() {
        AlertDialog.Builder(this)
            .setTitle("Profile Pack")
            .setMessage(
                "Give the Billy Profile Pack template (docs folder in the Billy repo) to the Gemini app and ask it to fill it in from what it knows about you. " +
                    "Review it, delete anything you don't want stored, save it as a text file, and import it here. It stays on this phone.",
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("Clear Billy's memory?")
            .setMessage("Removes everything Billy remembers about you on this phone.")
            .setPositiveButton("Clear") { _, _ ->
                profileStore.clear()
                memoryStatus = ""
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun explainThen(message: String, action: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton("Open settings") { _, _ -> runCatching(action) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openAppSettings(message: String) {
        explainThen(message) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun clipboardText(): String {
        val clip = (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip
        return clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.filterNot { it.isWhitespace() }.orEmpty()
    }

    private fun open(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    private fun toastStatus(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    // ---- permission checks ----------------------------------------------------

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun hasLocation() = granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun hasBackgroundLocation() = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    private fun photoPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 33) {
        arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
    } else {
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun hasPhotos() = photoPermissions().all(::granted)

    private fun isBatteryExempt(): Boolean = runCatching {
        (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
    }.getOrDefault(false)

    /** Asks Android to let Billy skip battery optimization; falls back to the general settings list. */
    private fun requestBatteryExemption() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun runtimePermissionsMissing(): List<String> =
        (listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.CALL_PHONE,
        ) + photoPermissions() + (if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList())).filterNot(::granted)

    // ---- Watch Hub ---------------------------------------------------------------

    private var hubStatus = ""

    private fun hubSignIn() {
        hubStatus = "Signing in…"
        render()
        lifecycleScope.launch {
            val hub = com.tombo.billyassistant.companion.hub.Hub
            val clientId = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { hub.webClientId() }
            if (clientId == null) {
                hubStatus = "✗ Watch Hub isn't open yet (no sign-in set up). Try again later."
                render()
                return@launch
            }
            val idToken = try {
                val option = com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption.Builder(clientId).build()
                val request = androidx.credentials.GetCredentialRequest.Builder().addCredentialOption(option).build()
                val credential = androidx.credentials.CredentialManager.create(this@MainActivity).getCredential(this@MainActivity, request).credential
                if (credential is androidx.credentials.CustomCredential &&
                    credential.type == com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                ) {
                    com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.createFrom(credential.data).idToken
                } else null
            } catch (e: androidx.credentials.exceptions.GetCredentialCancellationException) {
                hubStatus = ""
                render()
                return@launch
            } catch (e: Exception) {
                hubStatus = "✗ Google sign-in didn't finish (${e.message ?: e.javaClass.simpleName})."
                render()
                return@launch
            }
            if (idToken == null) {
                hubStatus = "✗ Google didn't give Billy a sign-in."
                render()
                return@launch
            }
            val outcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { hub.signIn(this@MainActivity, idToken) }
            hubStatus = when (outcome) {
                is com.tombo.billyassistant.companion.hub.Hub.Outcome.Ok -> "✓ ${outcome.message} Add credits with Manage account."
                is com.tombo.billyassistant.companion.hub.Hub.Outcome.Failed -> "✗ ${outcome.message}"
            }
            if (outcome is com.tombo.billyassistant.companion.hub.Hub.Outcome.Ok) {
                com.tombo.billyassistant.companion.pebble.PebbleMapsLink.sendHub(this@MainActivity, force = true)
            }
            render()
        }
    }

    private fun hubRefresh() {
        Thread {
            val outcome = com.tombo.billyassistant.companion.hub.Hub.refreshBalance(this)
            runOnUiThread {
                hubStatus = if (outcome is com.tombo.billyassistant.companion.hub.Hub.Outcome.Failed) "✗ ${outcome.message}" else ""
                render()
            }
        }.start()
    }

    private fun hubAccount() {
        Thread {
            val outcome = com.tombo.billyassistant.companion.hub.Hub.accountLink(this)
            runOnUiThread {
                when (outcome) {
                    is com.tombo.billyassistant.companion.hub.Hub.Outcome.Ok -> open(outcome.message)
                    is com.tombo.billyassistant.companion.hub.Hub.Outcome.Failed -> { hubStatus = "✗ ${outcome.message}"; render() }
                }
            }
        }.start()
    }

    private fun hubSignOut() {
        Thread {
            com.tombo.billyassistant.companion.hub.Hub.signOut(this)
            com.tombo.billyassistant.companion.pebble.PebbleMapsLink.sendHub(this, force = true)
            runOnUiThread {
                hubStatus = "Signed out. The watch apps stop using the hub the next time they open."
                render()
            }
        }.start()
    }

    // ---- view helpers -----------------------------------------------------------

    private fun card(title: String, build: LinearLayout.() -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(COLOR_CARD, COLOR_STROKE)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(text(title, 18f, COLOR_TEXT, bold = true).also { it.setPadding(0, 0, 0, dp(6)) })
            build()
        }
        content.addView(box, matchWrap().apply { topMargin = dp(16) })
    }

    private fun LinearLayout.accessRow(title: String, detail: String, ok: Boolean, onAllow: () -> Unit) {
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(title, 15f, COLOR_TEXT, bold = true))
                addView(text(detail, 13f, COLOR_MUTED))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (ok) {
                addView(text("✓", 20f, COLOR_GOOD, bold = true))
            } else {
                addView(button("Allow") { onAllow() })
            }
        })
    }

    private fun checkRow(label: String, ok: Boolean): View = text(
        "${if (ok) "✓" else "○"}  $label",
        15f,
        if (ok) COLOR_GOOD else COLOR_MUTED,
    ).padTop(4)

    private fun status(message: String): View = text(
        message,
        14f,
        when {
            message.startsWith("✓") -> COLOR_GOOD
            message.startsWith("✗") -> COLOR_WARN
            else -> COLOR_MUTED
        },
    ).padTop(6).also { it.visibility = if (message.isBlank()) View.GONE else View.VISIBLE }

    private fun row(vararg buttons: Button): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(10), 0, 0)
        buttons.forEach { addView(it) }
    }

    private fun button(label: String, primary: Boolean = true, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTextColor(if (primary) COLOR_ACCENT_TEXT else COLOR_TEXT)
        background = rounded(if (primary) COLOR_ACCENT else COLOR_FIELD, if (primary) COLOR_ACCENT else COLOR_STROKE)
        setPadding(dp(14), 0, dp(14), 0)
        minWidth = 0
        minimumWidth = 0
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { marginEnd = dp(8) }
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setLineSpacing(0f, 1.1f)
    }

    private fun TextView.padTop(value: Int): TextView = apply { setPadding(0, dp(value), 0, 0) }

    private fun rounded(color: Int, stroke: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun versionLabel(): String = runCatching {
        "Version " + packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrDefault("")

    @Suppress("DEPRECATION")
    private fun signingSha1(): String = runCatching {
        val signers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners.orEmpty()
        } else {
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures.orEmpty()
        }
        MessageDigest.getInstance("SHA-1").digest(signers.first().toByteArray()).joinToString(":") { "%02X".format(it) }
    }.getOrDefault("unknown")

    companion object {
        private val COLOR_BG = Color.rgb(15, 20, 30)
        private val COLOR_CARD = Color.rgb(24, 31, 45)
        private val COLOR_FIELD = Color.rgb(35, 44, 60)
        private val COLOR_STROKE = Color.rgb(60, 72, 92)
        private val COLOR_TEXT = Color.rgb(245, 247, 250)
        private val COLOR_MUTED = Color.rgb(170, 180, 195)
        private val COLOR_GOOD = Color.rgb(74, 222, 128)
        private val COLOR_WARN = Color.rgb(251, 191, 36)
        private val COLOR_ACCENT = Color.rgb(170, 255, 255)
        private val COLOR_ACCENT_TEXT = Color.rgb(15, 23, 42)
        private const val RELEASES_URL = "https://github.com/TomBolger/Billy/releases/latest"
        private const val PEBBLE_MAPS_URL = "https://github.com/TomBolger/PebbleMaps"
        private const val ADAPTIVEINFO_URL = "https://github.com/TomBolger/AdaptiveInfo"
        private const val UI_PREFS = "billy_ui"
        private val GOOGLE_SERVICES = listOf(
            "Calendar" to GoogleApiScopes.calendar,
            "Tasks" to GoogleApiScopes.tasks,
            "Gmail" to GoogleApiScopes.gmail,
            "Drive & Docs" to (GoogleApiScopes.drive + GoogleApiScopes.docs + GoogleApiScopes.sheets),
            "Contacts" to GoogleApiScopes.people,
        )
    }
}
