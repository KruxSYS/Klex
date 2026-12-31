package com.kruxsys.klex

import android.annotation.SuppressLint
import com.kruxsys.klex.downloads.DownloadStore
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.util.Log
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import com.kruxsys.klex.emby.EmbyAuth
import com.kruxsys.klex.emby.EmbyUrl
import com.kruxsys.klex.emby.EmbyVersion
import com.kruxsys.klex.jellyfin.JellyfinAuth
import com.kruxsys.klex.jellyfin.MbDialect
import com.kruxsys.klex.sources.Source
import com.kruxsys.klex.jellyfin.JellyfinClient
import com.kruxsys.klex.jellyfin.JellyfinQuickConnect
import com.kruxsys.klex.jellyfin.JellyfinServerInfo
import com.kruxsys.klex.jellyfin.JellyfinSignIn
import com.kruxsys.klex.jellyfin.JellyfinUrl
import com.kruxsys.klex.jellyfin.JellyfinVersion
import com.kruxsys.klex.link.LinkHttp
import com.kruxsys.klex.link.MbSignIn
import com.kruxsys.klex.link.MbSignInLinker
import com.kruxsys.klex.link.PhoneLinkServer
import com.kruxsys.klex.ui.common.ErrorText
import com.kruxsys.klex.ui.common.RowLayoutManager
import kotlinx.coroutines.delay
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.ui.common.qrBitmap
import com.kruxsys.klex.ui.common.ProfileAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.media3.common.util.UnstableApi
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import kotlin.concurrent.thread


class AuthActivity : AppCompatActivity() {

    companion object {
        /**
         * Open straight on one sign-in to add a source (Settings › Sources › Add): [SIGN_IN_PLEX],
         * [SIGN_IN_JELLYFIN] or [SIGN_IN_EMBY]. BACK returns to the library; success restarts it.
         */
        const val EXTRA_SIGN_IN = "com.kruxsys.klex.SIGN_IN"
        const val SIGN_IN_PLEX = "plex"
        const val SIGN_IN_JELLYFIN = "jellyfin"
        const val SIGN_IN_EMBY = "emby"
        private const val TAG_JF = "JellyfinAuth"
        private const val TAG_PLEX = "PLEX_AUTH"
        private const val CHECKING = "Checking sign-in…"
    }

    private lateinit var status: TextView
    private lateinit var fallback: TextView
    private lateinit var qrView: ImageView
    private lateinit var signInButton: TextView

    private val productName = "Klex"

    /** Stops the sign-in poll thread once this screen is gone (it used to run on, then open the library). */
    @Volatile private var destroyed = false

    /**
     * ✅ One counter for every way of signing in: each step on screen takes the next number ([newStep]) and
     * whatever was still loading for an older one is dropped when it answers. BACK while a code loaded used
     * to let it appear over the choice of servers, and an older server check could finish after a newer one.
     */
    @Volatile private var attempt = 0

    /** What BACK does on the step shown; null leaves the screen. */
    private var goBack: (() -> Unit)? = null

    /**
     * ✅ Product, Platform and Device stay "AndroidTV" on every device: they pick Plex's server-side
     * device profile, and the transcode workarounds elsewhere in the app (the 4K add-limitation
     * overrides, the HEVC/AC3 client-profile-extra hints) are tuned against exactly that profile.
     * Only the display name is made honest, so a phone doesn't appear as "AndroidTV" in Plex's
     * authorized-devices list.
     */
    private val deviceName: String
        get() = if (DeviceProfile.isTv(this)) "AndroidTV" else (Build.MODEL ?: "Android")

    private val clientId: String by lazy {
        val sp = getSharedPreferences("plex", MODE_PRIVATE)
        sp.getString("clientId", null) ?: UUID.randomUUID().toString().also {
            sp.edit { putString("clientId", it) }
        }
    }

    private data class Pin(val id: Long, val code: String)

    /** What plex.tv said about the saved token. */
    private enum class TokenCheck { VALID, REJECTED, UNKNOWN }

    /**
     * ✅ Only an explicit 401/403 means the token is bad. A TV often starts the app before its
     * network is up; treating "couldn't ask" as "rejected" deleted the token and forced a new
     * QR sign-in after every such boot.
     */
    private fun validatePlexToken(token: String): TokenCheck {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://plex.tv/api/v2/user").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Plex-Token", token)
                setRequestProperty("X-Plex-Client-Identifier", clientId)
            }
            when (conn.responseCode) {
                in 200..299 -> TokenCheck.VALID
                401, 403 -> TokenCheck.REJECTED
                else -> TokenCheck.UNKNOWN
            }
        } catch (_: Exception) {
            TokenCheck.UNKNOWN
        } finally {
            conn?.disconnect()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_auth)
        fitAroundBarsAndKeyboard()

        status = findViewById(R.id.status)
        fallback = findViewById(R.id.fallback)
        qrView = findViewById(R.id.qr)
        signInButton = findViewById(R.id.signIn)
        signInButton.clickOnDpadCenter()

        bindJellyfinViews()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                goBack?.invoke() ?: finish()
            }
        })

        val prefs = AppPrefs(this)
        // Settings › Sources › Add: straight to that sign-in.
        when (intent.getStringExtra(EXTRA_SIGN_IN)) {
            SIGN_IN_JELLYFIN -> { showJellyfinSignIn(dialect = MbDialect.JELLYFIN); return }
            SIGN_IN_EMBY -> { showJellyfinSignIn(dialect = MbDialect.EMBY); return }
            SIGN_IN_PLEX -> { addPlex(); return }
        }
        if (!prefs.hasSignIn()) {
            showBackendChoice()
            return
        }
        checkSourcesThenGo()
    }

    /** The form keeps clear of the system bars and shrinks above the keyboard, which scrolls the field into view. */
    private fun fitAroundBarsAndKeyboard() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { v, insets ->
            val i = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(i.left, i.top, i.right, i.bottom)
            // Once the form has its new height: the field being typed in may be under the edge now.
            (currentFocus as? EditText)?.let { f -> f.post { f.requestRectangleOnScreen(Rect(0, 0, f.width, f.height)) } }
            insets
        }
    }

    /**
     * Clears the screen for another step (nothing on it but the wordmark, [title] and [text]) and returns its
     * number: whoever loads something for it checks [attempt] against that before showing the result.
     */
    private fun newStep(title: String, text: String = "", back: (() -> Unit)? = null): Int {
        stopPhoneLink()
        for (v in listOf(
            backendChoice, jellyfinForm, jfCredentials, codeView, qrView, signInButton, jfAlternative, jfAlternative2, userList
        )) v.visibility = View.GONE
        jfPassword.setText("")
        jfSignIn.isEnabled = true
        status.text = title
        say(text)
        besideQr(false)
        goBack = back
        return ++attempt
    }

    /** The line under the heading; a [problem] stands out. */
    private fun say(text: String, problem: Boolean = false) {
        fallback.text = text
        fallback.setTextColor(ContextCompat.getColor(this, if (problem) R.color.status_refused else R.color.text_secondary))
    }

    /** Back to the choice of servers when that is where this sign-in came from, else out of the screen. */
    private fun backToChoice(): (() -> Unit)? = if (choiceShown) ::showBackendChoice else null

    /** With a QR code the text stands beside it, else it is centred. */
    private fun besideQr(on: Boolean) {
        val column = findViewById<LinearLayout>(R.id.authColumn)
        val width = if (on) resources.getDimensionPixelSize(R.dimen.auth_text_width) else ViewGroup.LayoutParams.WRAP_CONTENT
        if (column.layoutParams.width != width) column.layoutParams = column.layoutParams.also { it.width = width }
        column.gravity = if (on) Gravity.START else Gravity.CENTER_HORIZONTAL
        for (t in listOf(status, fallback)) t.gravity = if (on) Gravity.START else Gravity.CENTER_HORIZONTAL
    }

    private fun showQr(bmp: Bitmap) {
        besideQr(true)
        qrView.setImageBitmap(bmp)
        qrView.visibility = View.VISIBLE
    }

    private fun showButton(v: TextView, label: String, onClick: () -> Unit) {
        v.text = label
        v.setOnClickListener { onClick() }
        v.visibility = View.VISIBLE
    }

    /**
     * Every saved sign-in checked at once (2.7.0: several sources). ✅ Only a 401/403 drops a source (the
     * others go in); unreachable keeps it, and the library shows its own error with Retry. A lone source
     * that was rejected goes to its sign-in, as before 2.7.0.
     */
    @SuppressLint("SetTextI18n")
    private fun checkSourcesThenGo() {
        val prefs = AppPrefs(this)
        val sources = prefs.sources.filter { prefs.tokenFor(it) != null }
        val mine = newStep(CHECKING)
        lifecycleScope.launch {
            val checks = withContext(Dispatchers.IO) {
                sources.map { src ->
                    async {
                        val token = prefs.tokenFor(src) ?: return@async src to TokenCheck.REJECTED
                        src to when (src.kind) {
                            Backend.PLEX -> validatePlexToken(token)
                            Backend.JELLYFIN -> JellyfinAuth.check(src.url.orEmpty(), jellyfinClient, token).asCheck()
                            Backend.EMBY -> EmbyAuth.check(src.url.orEmpty(), jellyfinClient, token, src.userId.orEmpty()).asCheck()
                        }
                    }
                }.awaitAll()
            }
            if (destroyed || mine != attempt) return@launch
            val rejected = checks.filter { it.second == TokenCheck.REJECTED }.map { it.first }
            rejected.forEach { prefs.removeSource(it.id) }
            val left = sources - rejected.toSet()
            if (left.isEmpty()) {
                val gone = rejected.singleOrNull()
                when (gone?.kind) {
                    Backend.PLEX -> startSignIn()
                    Backend.JELLYFIN, Backend.EMBY -> showJellyfinSignIn("Your ${gone.kindLabel} sign-in has ended. Sign in again.", gone.dialect!!)
                    null -> showBackendChoice()
                }
                return@launch
            }
            if (rejected.isNotEmpty()) {
                Log.i(TAG_JF, "dropped ${rejected.size} rejected sign-in(s): ${rejected.joinToString { it.kindLabel }}")
            }
            if (left.any { it.isPlex }) chooseUserThenGo() else goLibrary()
        }
    }

    private fun JellyfinAuth.TokenCheck.asCheck(): TokenCheck = when (this) {
        JellyfinAuth.TokenCheck.VALID -> TokenCheck.VALID
        JellyfinAuth.TokenCheck.REJECTED -> TokenCheck.REJECTED
        JellyfinAuth.TokenCheck.UNKNOWN -> TokenCheck.UNKNOWN
    }

    /**
     * Add Plex: a Plex token kept from before (2.6 kept it while Jellyfin was in use) is reused when plex.tv
     * still accepts it; otherwise the PIN sign-in.
     */
    @SuppressLint("SetTextI18n")
    private fun addPlex() {
        val prefs = AppPrefs(this)
        val token = prefs.activeToken
        if (token.isBlank()) {
            startSignIn()
            return
        }
        val mine = newStep(CHECKING)
        lifecycleScope.launch {
            val check = withContext(Dispatchers.IO) { validatePlexToken(token) }
            if (destroyed || mine != attempt) return@launch
            if (check == TokenCheck.VALID) {
                prefs.addPlexSource()
                chooseUserThenGo()
            } else {
                startSignIn()
            }
        }
    }

    /**
     * Ask Plex for a PIN, then offer whichever way of authorising it this device can actually do:
     * a QR for a second device to scan (TV), or a button that opens the same URL in this device's
     * browser (phone/tablet — ✅ a phone can't scan its own screen, which left it with no way in).
     * Either way the PIN is polled the same, so the browser round-trip needs no callback or scheme.
     */
    private fun startSignIn() {
        val mine = newStep("Sign in to Plex", "Getting a code…", backToChoice())

        thread {
            try {
                // ✅ Two PINs: the strong one (a ~25-character code) is what app.plex.tv/auth takes in
                // the QR / browser link, but plex.tv/link only accepts the short 4-character code of a
                // non-strong PIN, so that one is shown as text. Both are polled; either signs in.
                val pin = createPin(strong = true)
                val linkPin = try { createPin(strong = false) } catch (e: Exception) {
                    Log.w(TAG_PLEX, "No plex.tv/link code", e)
                    null
                }
                val url = buildPlexAuthUrl(pin.code)
                val useBrowser = DeviceProfile.isTouch(this)
                val bmp = if (useBrowser) null else qrBitmap(url, 800)

                runOnUiThread { if (!destroyed && mine == attempt) showPlexCode(url, bmp, linkPin?.code) }

                pollForToken(listOfNotNull(pin, linkPin), mine)
            } catch (e: Exception) {
                Log.e(TAG_PLEX, "Auth failed", e)
                runOnUiThread {
                    if (!destroyed && mine == attempt) {
                        showRetry("Can't reach plex.tv: ${ErrorText.describe(e)}. Check the network, then try again.")
                    }
                }
            }
        }
    }

    /** The code is ready: [qr] for a phone to scan (TV) or a button to the browser, and [linkCode] for plex.tv/link. */
    private fun showPlexCode(url: String, qr: Bitmap?, linkCode: String?) {
        if (qr != null) {
            showQr(qr)
            say(if (linkCode == null) "Scan the code with your phone." else "Scan the code with your phone.\nOr go to plex.tv/link on any device and enter:")
        } else {
            say("You sign in on plex.tv in your browser, then come back here." +
                    if (linkCode == null) "" else "\nOr go to plex.tv/link on another device and enter:")
            showButton(signInButton, "Sign in with Plex") { openAuthInBrowser(url) }
            signInButton.requestFocus()
        }
        if (linkCode != null) {
            codeView.text = linkCode
            codeView.visibility = View.VISIBLE
        }
    }

    /** Hand the PIN's auth URL to the browser; the poll running behind us picks the token up. */
    private fun openAuthInBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (_: ActivityNotFoundException) {
            say("There is no browser on this device. Go to plex.tv/link on another one and enter:", problem = true)
        }
    }

    /** Timed out or failed: offer another go rather than leaving a dead screen. */
    private fun showRetry(message: String) {
        newStep("Sign in to Plex", message, backToChoice())
        showButton(signInButton, "Try again") { startSignIn() }
        signInButton.requestFocus()
    }

    private fun buildPlexAuthUrl(pinCode: String): String {
        val ctxKey = "context%5Bdevice%5D%5Bproduct%5D" // context[device][product]

        return "https://app.plex.tv/auth#?" +
                "clientID=" + URLEncoder.encode(clientId, "UTF-8") +
                "&code=" + URLEncoder.encode(pinCode, "UTF-8") +
                "&$ctxKey=" + URLEncoder.encode(productName, "UTF-8")
    }

    private fun createPin(strong: Boolean): Pin {
        val url = URL("https://plex.tv/api/v2/pins?strong=$strong")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 8000
            // No request body needed for this endpoint
            setRequestProperty("Accept", "application/json")

            // X-Plex-* headers commonly used with Plex auth flows
            setRequestProperty("X-Plex-Product", productName)
            setRequestProperty("X-Plex-Client-Identifier", clientId)
            setRequestProperty("X-Plex-Platform", "AndroidTV")
            setRequestProperty("X-Plex-Device", "AndroidTV")
            setRequestProperty("X-Plex-Device-Name", deviceName)
            setRequestProperty("X-Plex-Version", "1.0")
        }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val response = stream.bufferedReader().use { it.readText() }

        if (code !in 200..299) {
            Log.w(TAG_PLEX, "PIN request: HTTP $code $response")
            throw java.io.IOException("it answered with error $code")
        }

        val json = JSONObject(response)
        return Pin(
            id = json.getLong("id"),
            code = json.getString("code")
        )
    }

    /**
     * "Who's watching?" at every start when the account has Plex Home users; a protected user needs
     * their PIN each time, as in Plex's own apps. Otherwise (or if plex.tv can't be reached) straight on.
     */
    private fun chooseUserThenGo() {
        val prefs = AppPrefs(this)
        val mine = newStep(CHECKING, back = backToChoice())
        lifecycleScope.launch {
            val users = withContext(Dispatchers.IO) { HomeUserSwitch.usersOrNull(this@AuthActivity, prefs) }
            if (destroyed || mine != attempt) return@launch
            if (users == null && DownloadStore.hasAny(this@AuthActivity)) {
                // ✅ Offline with downloads: straight in, on the Downloads screen, as whoever watched last
                // (the token, user and server are all kept). The library keeps trying plex.tv behind it.
                goPlexLibrary(offline = true)
                return@launch
            }
            if (users == null && prefs.sources.any { !it.isPlex }) {
                // plex.tv is out of reach but Jellyfin / Emby may not be: go in; the library shows Plex's error.
                goPlexLibrary()
                return@launch
            }
            if (users == null) {
                // Offline at start: say so and offer Retry here, before the library has nothing to show.
                newStep("Can't reach plex.tv", "Check the network, then try again.", backToChoice())
                showButton(signInButton, "Try again") { chooseUserThenGo() }
                signInButton.requestFocus()
                return@launch
            }
            if (users.size < 2) {
                goPlexLibrary()
                return@launch
            }
            newStep("Who's watching?", back = backToChoice())
            userList.layoutManager = RowLayoutManager(this@AuthActivity)
            userList.adapter = ProfileAdapter(users) { i ->
                val user = users[i]
                if (user.protected) HomeUserSwitch.askPin(this@AuthActivity, user) { pin -> switchThenGo(prefs, user, pin) }
                else switchThenGo(prefs, user, null)
            }
            userList.visibility = View.VISIBLE
            // Start on the user watching last time.
            val last = users.indexOfFirst { HomeUserSwitch.isCurrent(prefs, it) }.coerceAtLeast(0)
            userList.post { userList.findViewHolderForAdapterPosition(last)?.itemView?.requestFocus() ?: userList.requestFocus() }
        }
    }

    private fun switchThenGo(prefs: AppPrefs, user: HomeUser, pin: String?) {
        lifecycleScope.launch {
            say("Switching to ${user.title}…")
            val error = HomeUserSwitch.switch(this@AuthActivity, prefs, user, pin)
            if (error != null) {
                say(error, problem = true)
                return@launch
            }
            goPlexLibrary()
        }
    }

    @OptIn(UnstableApi::class)
    private fun goPlexLibrary(offline: Boolean = false) {
        lifecycleScope.launch {
            // ✅ Signed in through the browser: Android doesn't let an app open a screen from behind another one,
            // so the library opens when the viewer comes back (the sign-in used to close, and Klex with it).
            lifecycle.withStarted {
                // ✅ A new task: when a source was added from Settings, the old library (without it) must go.
                startActivity(
                    Intent(this@AuthActivity, PlexLibraryActivity::class.java)
                        .putExtra(PlexLibraryActivity.EXTRA_OFFLINE, offline)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                )
                finish()
            }
        }
    }

    // =====================================================================================
    // Choice of server, and Jellyfin sign-in
    // =====================================================================================

    private lateinit var backendChoice: View
    private lateinit var jellyfinForm: View
    private lateinit var jfAddress: View
    private lateinit var jfUrl: EditText
    private lateinit var jfConnect: TextView
    private lateinit var jfCredentials: View
    private lateinit var jfUser: EditText
    private lateinit var jfPassword: EditText
    private lateinit var jfSignIn: TextView
    /** The code to type somewhere else: plex.tv/link's or Quick Connect's. */
    private lateinit var codeView: TextView
    private lateinit var userList: RecyclerView
    private lateinit var jfAlternative: TextView
    private lateinit var jfAlternative2: TextView

    /** TV: the "Sign in with your phone" server while its screen is up (2.7.1); null otherwise. */
    private var phoneLink: PhoneLinkServer? = null
    private var phoneLinker: MbSignInLinker? = null

    /** The choice screen was shown, so BACK from a sign-in goes back to it. */
    private var choiceShown = false

    /** Which server the address/password form is for: Jellyfin or Emby (same form; Emby has no Quick Connect). */
    private var mbDialect = MbDialect.JELLYFIN

    /** The server checked by Connect (address and what it said about itself). */
    private var jfServer: Pair<String, JellyfinServerInfo>? = null

    private val jellyfinClient by lazy { JellyfinClient.forDevice(this) }

    private fun bindJellyfinViews() {
        backendChoice = findViewById(R.id.backendChoice)
        jellyfinForm = findViewById(R.id.jellyfinForm)
        jfAddress = findViewById(R.id.jfAddress)
        jfUrl = findViewById(R.id.jfUrl)
        jfConnect = findViewById(R.id.jfConnect)
        jfCredentials = findViewById(R.id.jfCredentials)
        jfUser = findViewById(R.id.jfUser)
        jfPassword = findViewById(R.id.jfPassword)
        jfSignIn = findViewById(R.id.jfSignIn)
        codeView = findViewById(R.id.authCode)
        userList = findViewById(R.id.userList)
        jfAlternative = findViewById(R.id.jfAlternative)
        jfAlternative2 = findViewById(R.id.jfAlternative2)

        findViewById<TextView>(R.id.choosePlex).apply {
            setOnClickListener { startSignIn() }
            clickOnDpadCenter()
        }
        findViewById<TextView>(R.id.chooseJellyfin).apply {
            setOnClickListener { showJellyfinSignIn(dialect = MbDialect.JELLYFIN) }
            clickOnDpadCenter()
        }
        findViewById<TextView>(R.id.chooseEmby).apply {
            setOnClickListener { showJellyfinSignIn(dialect = MbDialect.EMBY) }
            clickOnDpadCenter()
        }
        arrangeChoices()
        jfConnect.setOnClickListener { connectJellyfin() }
        jfConnect.clickOnDpadCenter()
        jfSignIn.setOnClickListener { signInWithPassword() }
        jfSignIn.clickOnDpadCenter()
        jfAlternative.clickOnDpadCenter()
        jfAlternative2.clickOnDpadCenter()
        jfUrl.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                hideKeyboard(v)
                connectJellyfin()
                true
            } else false
        }
        jfPassword.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                hideKeyboard(v)
                jfSignIn.requestFocus()
                true
            } else false
        }
        // ✅ Same secret-field rules as the link form: no personalised learning, and the TV keyboard
        // goes away once focus leaves the fields.
        jfPassword.imeOptions = jfPassword.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        for (field in listOf(jfUrl, jfUser, jfPassword)) {
            field.setOnFocusChangeListener { v, hasFocus -> if (!hasFocus) v.post { if (currentFocus !is EditText) hideKeyboard(v) } }
        }
    }

    /** Three choices don't fit side by side on a phone held upright: they are stacked there. */
    private fun arrangeChoices() {
        val row = backendChoice as? LinearLayout ?: return
        val stacked = resources.configuration.screenWidthDp < 600
        val gap = ((if (stacked) 12 else 20) * resources.displayMetrics.density).toInt()
        row.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        for (i in 1 until row.childCount) {
            row.getChildAt(i).updateLayoutParams<ViewGroup.MarginLayoutParams> {
                marginStart = if (stacked) 0 else gap
                topMargin = if (stacked) gap else 0
            }
        }
    }

    /** ✅ Turning the phone keeps the step: starting over lost the typed address and the code being waited for. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrangeChoices()
    }

    private fun hideKeyboard(v: View) {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
    }

    /** Nothing signed in: Plex, Jellyfin or Emby? */
    private fun showBackendChoice() {
        choiceShown = true
        newStep("Add a server", "Klex plays from Plex, Jellyfin and Emby. Add more later in Settings › Sources.")
        backendChoice.visibility = View.VISIBLE
        findViewById<View>(R.id.choosePlex).requestFocus()
    }

    /**
     * Jellyfin / Emby: on a TV the phone types ([startPhoneSignIn], 2.7.1), else (or with [typed], "Type it on
     * the TV") the address field, prefilled with the last one used for that kind. [message] says why we're here.
     */
    private fun showJellyfinSignIn(message: String? = null, dialect: MbDialect = mbDialect, typed: Boolean = false) {
        if (dialect != mbDialect) {
            jfUrl.setText("")
            jfUser.setText("")
            jfServer = null
        }
        mbDialect = dialect
        if (jfUrl.text.isNullOrBlank()) AppPrefs(this).lastServerUrl(backendOf(dialect))?.let {
            jfUrl.setText(it)
            jfUrl.setSelection(it.length) // the cursor at the end: DOWN leaves the field at once
        }
        val tv = !DeviceProfile.isTouch(this)
        if (tv && !typed && startPhoneSignIn(dialect, message)) return
        // From the address form BACK returns to the phone sign-in it was picked over (TV), else to the choice.
        newStep(
            "Sign in to ${dialect.product}", "Enter your ${dialect.product} server's address.",
            if (tv && typed) ({ showJellyfinSignIn(dialect = mbDialect) }) else backToChoice()
        )
        if (message != null) say(message, problem = true)
        else if (tv && !typed) say("Phone sign-in needs this TV on a local network: type the address here.")
        jellyfinForm.visibility = View.VISIBLE
        jfAddress.visibility = View.VISIBLE
        (if (jfUrl.text.isNullOrBlank()) jfUrl else jfConnect).requestFocus()
    }

    /**
     * TV: "Sign in with your phone" (2.7.1). A [PhoneLinkServer] on the LAN serves the [MbSignIn] form; the
     * phone's post runs the same checks as Connect + Sign in ([MbSignInLinker]) and, once it works, the TV
     * carries on as after a password sign-in ([finishJellyfin]). False (nothing shown) without a LAN IPv4
     * address or when the port can't be opened: the caller shows the address form.
     */
    private fun startPhoneSignIn(dialect: MbDialect, message: String?): Boolean {
        stopPhoneLink()
        val address = PhoneLinkServer.lanAddress(this) ?: return false
        val prefill = jfUrl.text?.toString()?.trim()
        val linker = MbSignInLinker(dialect, MbSignInLinker.Real(dialect, jellyfinClient)) { prefill }
        val server = PhoneLinkServer(linker, object : PhoneLinkServer.Listener {
            override fun onPhoneLinked(linkedAs: String) {
                val r = linker.result ?: return
                if (destroyed || phoneLinker !== linker) return
                stopPhoneLink()
                jfServer = r.url to r.info
                jfUrl.setText(r.url)
                newStep("Signed in as $linkedAs")
                finishJellyfin(r.url, r.info, r.signIn)
            }

            override fun onPhoneLinkStopped(reason: String) {
                if (destroyed || phoneLinker !== linker) return
                newStep("The phone link expired", reason, backToChoice())
                showButton(jfAlternative, "Get a new code") { showJellyfinSignIn(dialect = mbDialect) }
                showButton(jfAlternative2, "Type it on the TV") { showJellyfinSignIn(dialect = mbDialect, typed = true) }
                jfAlternative.requestFocus()
            }
        })
        try {
            server.start(address)
        } catch (e: java.io.IOException) {
            Log.w(TAG_JF, "Phone sign-in didn't start: ${e.javaClass.simpleName}")
            server.stop()
            return false
        }
        val url = server.url.orEmpty()
        val mine = newStep("Sign in with your phone", back = backToChoice()) // stops an older link, so before the next lines
        phoneLink = server
        phoneLinker = linker
        // The address on its own line: it is what gets typed when the camera isn't used.
        say(
            listOfNotNull(message, "Scan the code with a phone on this network, or open\n$url",
                "Then enter your ${dialect.product} server, user name and password there. The code works for 10 minutes.").joinToString("\n\n")
        )
        showButton(jfAlternative, "Type it on the TV") { showJellyfinSignIn(dialect = mbDialect, typed = true) }
        if (dialect == MbDialect.JELLYFIN) {
            // With a known address straight to the code; else the address first (Connect then starts Quick Connect on TV).
            showButton(jfAlternative2, "Use Quick Connect") {
                showJellyfinSignIn(dialect = MbDialect.JELLYFIN, typed = true)
                if (!jfUrl.text.isNullOrBlank()) connectJellyfin()
            }
        }
        besideQr(true)
        jfAlternative.requestFocus()
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) { runCatching { qrBitmap(url, 800) }.getOrNull() }
            if (bmp != null && mine == attempt && !destroyed) showQr(bmp)
        }
        return true
    }

    /** Stops the phone sign-in server, if any (idempotent; no callback). */
    private fun stopPhoneLink() {
        phoneLink?.stop()
        phoneLink = null
        phoneLinker = null
    }

    private fun backendOf(dialect: MbDialect) = if (dialect == MbDialect.EMBY) Backend.EMBY else Backend.JELLYFIN

    /** Connect: check the address with `/System/Info/Public`, then offer Quick Connect or a password. */
    private fun connectJellyfin() {
        val dialect = mbDialect
        val url = if (dialect == MbDialect.EMBY) EmbyUrl.normalise(jfUrl.text?.toString()) else JellyfinUrl.normalise(jfUrl.text?.toString())
        if (url == null) {
            say("That isn't a server address. Try host:8096 or https://media.example.com", problem = true)
            jfUrl.requestFocus()
            return
        }
        hideKeyboard(jfUrl)
        val mine = ++attempt
        jfCredentials.visibility = View.GONE
        jfAlternative.visibility = View.GONE
        say("Connecting to $url…")
        lifecycleScope.launch {
            val (info, product) = try {
                withContext(Dispatchers.IO) {
                    if (dialect == MbDialect.EMBY) EmbyAuth.publicInfo(url, jellyfinClient)
                    else JellyfinAuth.publicInfo(url, jellyfinClient) to null
                }
            } catch (e: Exception) {
                Log.w(TAG_JF, "No ${dialect.product} at ${LinkHttp.redactUrl(url)}: ${e.message}")
                if (mine != attempt) return@launch
                say("Can't reach ${if (dialect == MbDialect.EMBY) "an" else "a"} ${dialect.product} server at $url: ${ErrorText.describe(e)}.", problem = true)
                jfConnect.requestFocus()
                return@launch
            }
            if (mine != attempt) return@launch
            val problem = if (dialect == MbDialect.EMBY) EmbyVersion.problem(info.version, product)
            else if ((JellyfinVersion.parse(info.version)?.first() ?: 10) < 10) "This is an Emby server. Go back and choose Emby."
            else JellyfinVersion.problem(info.version)
            problem?.let {
                say(it, problem = true)
                jfConnect.requestFocus()
                return@launch
            }
            jfServer = url to info
            jfUrl.setText(url)
            // Jellyfin: Quick Connect first on TV (no typing); a phone or tablet starts with the password form.
            // Emby has no Quick Connect: always the password.
            if (dialect == MbDialect.EMBY || DeviceProfile.isTouch(this@AuthActivity)) showPasswordForm() else startQuickConnect()
        }
    }

    private fun serverLine(info: JellyfinServerInfo) = "${info.name} · ${mbDialect.product} ${info.version}"

    /** From a code or the password form BACK returns to the address. */
    private val backToAddress: () -> Unit = { showJellyfinSignIn(dialect = mbDialect, typed = true) }

    private fun showPasswordForm(message: String? = null) {
        val (_, info) = jfServer ?: return
        newStep("Sign in to ${info.name}", "${mbDialect.product} ${info.version}", backToAddress)
        if (message != null) say(message, problem = true)
        jellyfinForm.visibility = View.VISIBLE
        jfAddress.visibility = View.GONE
        jfCredentials.visibility = View.VISIBLE
        if (mbDialect != MbDialect.EMBY) showButton(jfAlternative, "Use Quick Connect") { startQuickConnect() }
        (if (jfUser.text.isNullOrBlank()) jfUser else jfPassword).requestFocus()
    }

    /** Quick Connect: show the code (and a QR to the server's Quick Connect page), poll up to 5 minutes. */
    private fun startQuickConnect() {
        val (url, info) = jfServer ?: return
        val asking = ++attempt
        say("Asking ${info.name} for a Quick Connect code…")
        lifecycleScope.launch {
            val qc = try {
                withContext(Dispatchers.IO) { JellyfinAuth.initiate(url, jellyfinClient) }
            } catch (e: Exception) {
                Log.w(TAG_JF, "Quick Connect failed: ${e.message}")
                if (asking != attempt || destroyed) return@launch
                showPasswordForm("Quick Connect didn't start: ${ErrorText.describe(e)}. Use your password.")
                return@launch
            }
            if (asking != attempt || destroyed) return@launch
            if (qc == null) {
                showPasswordForm("Quick Connect is off on ${info.name}. Use your password.")
                return@launch
            }
            // The code and QR need the room: the checked address is in the line below (BACK changes it).
            val touch = DeviceProfile.isTouch(this@AuthActivity)
            val mine = newStep("Enter this code in Jellyfin", back = backToAddress)
            say("${serverLine(info)}\n\nIn Jellyfin on your phone or computer: your profile › Quick Connect" + if (touch) "." else ", or scan the QR code.")
            codeView.text = qc.code
            codeView.visibility = View.VISIBLE
            showButton(jfAlternative, "Use password instead") { showPasswordForm() }
            jfAlternative.requestFocus()
            pollQuickConnect(url, info, qc, mine)
            if (!touch) {
                besideQr(true)
                val bmp = withContext(Dispatchers.Default) { runCatching { qrBitmap(JellyfinUrl.quickConnectPage(url), 800) }.getOrNull() }
                if (mine == attempt && bmp != null) showQr(bmp)
            }
        }
    }

    /** ✅ Same limits as the Plex PIN: 5 minutes, a failed check just retries, and it stops with the screen. */
    private fun pollQuickConnect(url: String, info: JellyfinServerInfo, qc: JellyfinQuickConnect, mine: Int) {
        lifecycleScope.launch {
            val deadline = System.currentTimeMillis() + 5 * 60 * 1000
            while (System.currentTimeMillis() < deadline) {
                delay(3000)
                if (mine != attempt || destroyed) return@launch
                val approved = withContext(Dispatchers.IO) { runCatching { JellyfinAuth.isApproved(url, jellyfinClient, qc.secret) }.getOrDefault(false) }
                if (mine != attempt || destroyed) return@launch
                if (approved) {
                    try {
                        val signIn = withContext(Dispatchers.IO) { JellyfinAuth.withQuickConnect(url, jellyfinClient, qc.secret) }
                        finishJellyfin(url, info, signIn)
                    } catch (e: Exception) {
                        Log.w(TAG_JF, "Quick Connect sign-in failed: ${e.message}")
                        if (mine == attempt) showPasswordForm("Quick Connect didn't sign in: ${ErrorText.describe(e)}.")
                    }
                    return@launch
                }
            }
            if (mine == attempt && !destroyed) {
                newStep("The code expired", "${serverLine(info)}", backToAddress)
                showButton(jfAlternative, "Get a new code") { startQuickConnect() }
                jfAlternative.requestFocus()
            }
        }
    }

    private fun signInWithPassword() {
        val (url, info) = jfServer ?: return
        val user = jfUser.text?.toString()?.trim().orEmpty()
        val password = jfPassword.text?.toString().orEmpty()
        if (user.isEmpty()) {
            say("Enter your ${mbDialect.product} user name.", problem = true)
            jfUser.requestFocus()
            return
        }
        hideKeyboard(jfPassword)
        val mine = ++attempt
        say("Signing in…")
        jfSignIn.isEnabled = false
        lifecycleScope.launch {
            try {
                val signIn = withContext(Dispatchers.IO) {
                    if (mbDialect == MbDialect.EMBY) EmbyAuth.byName(url, jellyfinClient, user, password)
                    else JellyfinAuth.byName(url, jellyfinClient, user, password)
                }
                if (mine != attempt || destroyed) return@launch
                finishJellyfin(url, info, signIn)
            } catch (e: Exception) {
                if (mine != attempt || destroyed) return@launch
                jfSignIn.isEnabled = true
                jfPassword.setText("")
                say(
                    if ((e as? PlexApi.HttpStatusException)?.code == 401) "Wrong user name or password."
                    else "Couldn't sign in: ${ErrorText.describe(e)}.", problem = true
                )
                jfPassword.requestFocus()
            }
        }
    }

    /**
     * Signed in: the token goes to the Keystore-encrypted store, the server becomes a source (2.7.0: added
     * beside the others; signing in to the same server again replaces its entry).
     */
    private fun finishJellyfin(url: String, info: JellyfinServerInfo, signIn: JellyfinSignIn) {
        attempt++
        val dialect = mbDialect
        val prefs = AppPrefs(this)
        val serverId = signIn.serverId?.takeIf { it.isNotBlank() } ?: info.id
        prefs.addMediaBrowserSource(Source.mediaBrowser(dialect, url, signIn.userId, signIn.userName, serverId, info.name), signIn.token)
        jfPassword.setText("")
        Log.i(TAG_JF, "Signed in to ${dialect.product} ${info.version} as a user (token stored encrypted)")
        // A Plex source still needs its "Who's watching?" at every start.
        if (prefs.sources.any { it.isPlex } && prefs.activeToken.isNotBlank()) chooseUserThenGo() else goLibrary()
    }

    @OptIn(UnstableApi::class)
    private fun goLibrary() = goPlexLibrary()

    override fun onDestroy() {
        destroyed = true
        attempt++
        stopPhoneLink()
        super.onDestroy()
    }

    private fun pollForToken(pins: List<Pin>, mine: Int) {
        val sp = getSharedPreferences("plex", MODE_PRIVATE)
        // ✅ Five minutes, not two: the browser hand-off has to cover typing an email, a password and
        // a 2FA code, and the old window expired mid sign-in.
        val deadline = System.currentTimeMillis() + (5 * 60 * 1000)

        while (System.currentTimeMillis() < deadline) {
            if (destroyed || mine != attempt) return
            val token = pins.firstNotNullOfOrNull { p -> checkPin(p.id, p.code)?.takeIf { it.isNotBlank() && it != "null" } }
            if (destroyed || mine != attempt) return
            if (!token.isNullOrBlank() && token != "null") {
                // A new sign-in: any Home user and kept-aside owner token belonged to the old one.
                AppPrefs(this).signOut()
                sp.edit { putString("plexToken", token) }
                AppPrefs(this).addPlexSource()
                runOnUiThread {
                    if (!destroyed && mine == attempt) chooseUserThenGo()
                }
                return
            }
            Thread.sleep(1000)
        }

        runOnUiThread { if (!destroyed && mine == attempt) showRetry("The code expired. Try again for a new one.") }
    }

    /**
     * The PIN's token once it's authorised, else null. ✅ A failed check (network blip, 429, 5xx)
     * also returns null so the poll just tries again; it used to throw and abort the sign-in.
     */
    private fun checkPin(pinId: Long, pinCode: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://plex.tv/api/v2/pins/$pinId?code=${URLEncoder.encode(pinCode, "UTF-8")}")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Plex-Client-Identifier", clientId)
            }
            if (conn.responseCode !in 200..299) return null
            val response = conn.inputStream.bufferedReader().use(BufferedReader::readText)
            val json = JSONObject(response)
            if (json.isNull("authToken")) null else json.getString("authToken")
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
