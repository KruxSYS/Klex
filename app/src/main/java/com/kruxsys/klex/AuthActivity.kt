package com.kruxsys.klex

import android.annotation.SuppressLint
import com.kruxsys.klex.downloads.DownloadStore
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.View
import android.util.Log
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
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
import kotlinx.coroutines.delay
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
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
    }

    private lateinit var status: TextView
    private lateinit var fallback: TextView
    private lateinit var qrView: ImageView
    private lateinit var signInButton: TextView

    private val productName = "Klex"

    /** The auth URL for the PIN currently being polled, so the button can reopen it. */
    private var authUrl: String? = null

    /** Stops the sign-in poll thread once this screen is gone (it used to run on, then open the library). */
    @Volatile private var destroyed = false

    /** The PIN being polled; a newer sign-in attempt makes an older poll stop. */
    @Volatile private var pollingPinId = 0L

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

        status = findViewById(R.id.status)
        fallback = findViewById(R.id.fallback)
        qrView = findViewById(R.id.qr)
        signInButton = findViewById(R.id.signIn)
        signInButton.clickOnDpadCenter()

        bindJellyfinViews()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // From a sign-in started on the choice screen, BACK returns to the choice; otherwise it leaves.
                when {
                    // From a Quick Connect code back to the address field.
                    jfCode.visibility == View.VISIBLE || jfCredentials.visibility == View.VISIBLE -> showJellyfinSignIn(dialect = mbDialect, typed = true)
                    // TV: from the typed address form back to the phone sign-in.
                    typedOnTv && jellyfinForm.visibility == View.VISIBLE -> showJellyfinSignIn(dialect = mbDialect)
                    choiceShown && backendChoice.visibility != View.VISIBLE -> showBackendChoice()
                    else -> finish()
                }
            }
        })

        val prefs = AppPrefs(this)
        // Settings › Sources › Add: straight to that sign-in.
        when (intent.getStringExtra(EXTRA_SIGN_IN)) {
            SIGN_IN_JELLYFIN -> { addMode = true; showJellyfinSignIn(dialect = MbDialect.JELLYFIN); return }
            SIGN_IN_EMBY -> { addMode = true; showJellyfinSignIn(dialect = MbDialect.EMBY); return }
            SIGN_IN_PLEX -> { addMode = true; addPlex(); return }
        }
        if (!prefs.hasSignIn()) {
            showBackendChoice()
            return
        }
        checkSourcesThenGo()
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
        status.text = "Checking sign-in…"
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
            if (destroyed) return@launch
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
        status.text = "Checking sign-in…"
        lifecycleScope.launch {
            val check = withContext(Dispatchers.IO) { validatePlexToken(token) }
            if (destroyed) return@launch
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
    @SuppressLint("SetTextI18n")
    private fun startSignIn() {
        setQrSize(resources.getDimensionPixelSize(R.dimen.auth_qr_size))
        hideJellyfinViews()
        backendChoice.visibility = View.GONE
        status.text = "Requesting Plex sign-in code…"
        signInButton.visibility = View.GONE
        qrView.visibility = View.GONE
        fallback.text = ""

        thread {
            try {
                // ✅ Two PINs: the strong one (a ~25-character code) is what app.plex.tv/auth takes in
                // the QR / browser link, but plex.tv/link only accepts the short 4-character code of a
                // non-strong PIN, so that one is shown as text. Both are polled; either signs in.
                val pin = createPin(strong = true)
                val linkPin = try { createPin(strong = false) } catch (e: Exception) {
                    android.util.Log.w("PLEX_AUTH", "No plex.tv/link code", e)
                    null
                }
                val url = buildPlexAuthUrl(pin.code)
                authUrl = url
                val useBrowser = DeviceProfile.isTouch(this)
                val bmp = if (useBrowser) null else qrBitmap(url, 800)

                runOnUiThread {
                    fallback.text = linkPin?.let { "Or go to plex.tv/link and enter  ${it.code}" }.orEmpty()
                    if (useBrowser) {
                        status.text = "Sign in to Plex to continue"
                        signInButton.text = "Sign in with Plex"
                        signInButton.setOnClickListener { openAuthInBrowser() }
                        signInButton.visibility = View.VISIBLE
                        signInButton.requestFocus()
                    } else {
                        qrView.setImageBitmap(bmp)
                        qrView.visibility = View.VISIBLE
                        status.text = "Scan the QR code with your phone to sign in"
                    }
                }

                pollForToken(listOfNotNull(pin, linkPin))
            } catch (e: Exception) {
                android.util.Log.e("PLEX_AUTH", "Auth failed", e)
                runOnUiThread { showRetry("Sign-in failed: ${e.message ?: e}") }
            }
        }
    }

    /** Hand the PIN's auth URL to the browser; the poll running behind us picks the token up. */
    @SuppressLint("SetTextI18n")
    private fun openAuthInBrowser() {
        val url = authUrl ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
            status.text = "Finish signing in, then come back here"
        } catch (_: ActivityNotFoundException) {
            status.text = "No browser to open. Use plex.tv/link with the code below."
        }
    }

    /** Timed out or failed: offer another go rather than leaving a dead screen. */
    @SuppressLint("SetTextI18n")
    private fun showRetry(message: String) {
        status.text = message
        qrView.visibility = View.GONE
        signInButton.text = "Try again"
        signInButton.setOnClickListener { startSignIn() }
        signInButton.visibility = View.VISIBLE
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
            throw RuntimeException("Plex PIN request failed HTTP $code: $response")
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
        status.text = "Checking sign-in…"
        lifecycleScope.launch {
            val users = withContext(Dispatchers.IO) { HomeUserSwitch.usersOrNull(this@AuthActivity, prefs) }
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
                status.text = "Can't reach plex.tv. Check the network, then try again."
                qrView.visibility = View.GONE
                fallback.text = ""
                signInButton.text = "Try again"
                signInButton.setOnClickListener { chooseUserThenGo() }
                signInButton.visibility = View.VISIBLE
                signInButton.requestFocus()
                return@launch
            }
            signInButton.visibility = View.GONE
            if (users.size < 2) {
                goPlexLibrary()
                return@launch
            }
            status.text = "Who's watching?"
            qrView.visibility = View.GONE
            signInButton.visibility = View.GONE
            fallback.text = ""
            val list = findViewById<RecyclerView>(R.id.userList)
            list.layoutManager = LinearLayoutManager(this@AuthActivity, LinearLayoutManager.HORIZONTAL, false)
            list.adapter = ProfileAdapter(users) { i ->
                val user = users[i]
                if (user.protected) HomeUserSwitch.askPin(this@AuthActivity, user) { pin -> switchThenGo(prefs, user, pin) }
                else switchThenGo(prefs, user, null)
            }
            list.visibility = View.VISIBLE
            // Start on the user watching last time.
            val last = users.indexOfFirst { HomeUserSwitch.isCurrent(prefs, it) }.coerceAtLeast(0)
            list.post { list.findViewHolderForAdapterPosition(last)?.itemView?.requestFocus() ?: list.requestFocus() }
        }
    }

    private fun switchThenGo(prefs: AppPrefs, user: HomeUser, pin: String?) {
        lifecycleScope.launch {
            fallback.text = "Switching to ${user.title}…"
            val error = HomeUserSwitch.switch(this@AuthActivity, prefs, user, pin)
            if (error != null) {
                fallback.text = error
                return@launch
            }
            goPlexLibrary()
        }
    }

    @OptIn(UnstableApi::class)
    private fun goPlexLibrary(offline: Boolean = false) {
        // ✅ A new task: when a source was added from Settings, the old library (without it) must go.
        startActivity(
            Intent(this, PlexLibraryActivity::class.java)
                .putExtra(PlexLibraryActivity.EXTRA_OFFLINE, offline)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        finish()
    }

    // =====================================================================================
    // Choice of server, and Jellyfin sign-in
    // =====================================================================================

    private lateinit var backendChoice: View
    private lateinit var jellyfinForm: View
    private lateinit var jfUrl: EditText
    private lateinit var jfConnect: TextView
    private lateinit var jfCredentials: View
    private lateinit var jfUser: EditText
    private lateinit var jfPassword: EditText
    private lateinit var jfSignIn: TextView
    private lateinit var jfCode: TextView
    private lateinit var jfAlternative: TextView
    private lateinit var jfAlternative2: TextView

    /** TV: the "Sign in with your phone" server while its screen is up (2.7.1); null otherwise. */
    private var phoneLink: PhoneLinkServer? = null
    private var phoneLinker: MbSignInLinker? = null

    /** TV: the address form was picked over the phone ("Type it on the TV"), so BACK returns to the phone. */
    private var typedOnTv = false

    /** The choice screen was shown, so BACK from a sign-in goes back to it. */
    private var choiceShown = false

    /** Opened from Settings to add a source: BACK from the form leaves (back to the library). */
    private var addMode = false

    /** Which server the address/password form is for: Jellyfin or Emby (same form; Emby has no Quick Connect). */
    private var mbDialect = MbDialect.JELLYFIN

    /** The server checked by Connect (address and what it said about itself). */
    private var jfServer: Pair<String, JellyfinServerInfo>? = null

    /** Bumped to stop a running Quick Connect poll (a newer attempt, password instead, leaving). */
    @Volatile private var jellyfinPoll = 0

    private val jellyfinClient by lazy { JellyfinClient.forDevice(this) }

    private fun bindJellyfinViews() {
        backendChoice = findViewById(R.id.backendChoice)
        jellyfinForm = findViewById(R.id.jellyfinForm)
        jfUrl = findViewById(R.id.jfUrl)
        jfConnect = findViewById(R.id.jfConnect)
        jfCredentials = findViewById(R.id.jfCredentials)
        jfUser = findViewById(R.id.jfUser)
        jfPassword = findViewById(R.id.jfPassword)
        jfSignIn = findViewById(R.id.jfSignIn)
        jfCode = findViewById(R.id.jfCode)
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
        // Three choices don't fit side by side on a phone held upright: stack them.
        (backendChoice as? android.widget.LinearLayout)?.let { row ->
            if (resources.configuration.screenWidthDp < 600) {
                row.orientation = android.widget.LinearLayout.VERTICAL
                val gap = (12 * resources.displayMetrics.density).toInt()
                for (i in 0 until row.childCount) {
                    val lp = row.getChildAt(i).layoutParams as android.view.ViewGroup.MarginLayoutParams
                    lp.marginStart = 0
                    if (i > 0) lp.topMargin = gap
                    row.getChildAt(i).layoutParams = lp
                }
            }
        }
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

    private fun setQrSize(px: Int) {
        val lp = qrView.layoutParams
        if (lp.width != px || lp.height != px) {
            lp.width = px
            lp.height = px
            qrView.layoutParams = lp
        }
    }

    private fun hideKeyboard(v: View) {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun hideJellyfinViews() {
        jellyfinPoll++
        stopPhoneLink()
        jfAlternative2.visibility = View.GONE
        jellyfinForm.visibility = View.GONE
        jfCredentials.visibility = View.GONE
        jfCode.visibility = View.GONE
        jfAlternative.visibility = View.GONE
        jfPassword.setText("")
    }

    /** Nothing signed in: Plex or Jellyfin? */
    @SuppressLint("SetTextI18n")
    private fun showBackendChoice() {
        choiceShown = true
        pollingPinId = 0L // stops a Plex PIN poll
        hideJellyfinViews()
        qrView.visibility = View.GONE
        signInButton.visibility = View.GONE
        findViewById<View>(R.id.userList).visibility = View.GONE
        status.text = "Add a server"
        fallback.text = "Klex plays from Plex, Jellyfin and Emby. Add more later in Settings › Sources."
        backendChoice.visibility = View.VISIBLE
        findViewById<View>(R.id.choosePlex).requestFocus()
    }

    /** The Jellyfin / Emby address field (prefilled with the last one used for that kind). */
    @SuppressLint("SetTextI18n")
    private fun showJellyfinSignIn(message: String? = null, dialect: MbDialect = mbDialect, typed: Boolean = false) {
        pollingPinId = 0L
        if (dialect != mbDialect) {
            jfUrl.setText("")
            jfUser.setText("")
            jfServer = null
        }
        mbDialect = dialect
        hideJellyfinViews()
        backendChoice.visibility = View.GONE
        qrView.visibility = View.GONE
        signInButton.visibility = View.GONE
        if (jfUrl.text.isNullOrBlank()) AppPrefs(this).lastServerUrl(backendOf(dialect))?.let { jfUrl.setText(it) }
        // TV: the phone types the address and password (2.7.1); a phone or tablet types here as before.
        val tv = !DeviceProfile.isTouch(this)
        typedOnTv = tv && typed
        if (tv && !typed && startPhoneSignIn(dialect, message)) return
        status.text = "Sign in to ${dialect.product}"
        fallback.text = message ?: if (tv && !typed) "Phone sign-in needs this TV on a local network: type the address here."
        else "Enter your ${dialect.product} server's address."
        jellyfinForm.visibility = View.VISIBLE
        jfConnect.visibility = View.VISIBLE
        (if (jfUrl.text.isNullOrBlank()) jfUrl else jfConnect).requestFocus()
    }

    /**
     * TV: "Sign in with your phone" (2.7.1). A [PhoneLinkServer] on the LAN serves the [MbSignIn] form; the
     * phone's post runs the same checks as Connect + Sign in ([MbSignInLinker]) and, once it works, the TV
     * carries on as after a password sign-in ([finishJellyfin]). False (nothing shown) without a LAN IPv4
     * address or when the port can't be opened: the caller shows the address form.
     */
    @SuppressLint("SetTextI18n")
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
                status.text = "Signed in as $linkedAs"
                finishJellyfin(r.url, r.info, r.signIn)
            }

            override fun onPhoneLinkStopped(reason: String) {
                if (destroyed || phoneLinker !== linker) return
                stopPhoneLink()
                qrView.visibility = View.GONE
                status.text = "The phone link expired"
                fallback.text = reason
                jfAlternative.text = "Get a new code"
                jfAlternative.setOnClickListener { showJellyfinSignIn(dialect = mbDialect) }
                jfAlternative2.text = "Type it on the TV"
                jfAlternative2.setOnClickListener { showJellyfinSignIn(dialect = mbDialect, typed = true) }
                jfAlternative2.visibility = View.VISIBLE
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
        phoneLink = server
        phoneLinker = linker
        val url = server.url.orEmpty()
        val generation = jellyfinPoll
        // A problem (a sign-in that ended) is the heading, as on the address form.
        status.text = message ?: "Sign in with your phone"
        fallback.text = "Scan the QR code with a phone on the same network as this TV, or open\n$url\n" +
                "and enter your ${dialect.product} server, user name and password there. The code works for 10 minutes."
        jfAlternative.text = "Type it on the TV"
        jfAlternative.setOnClickListener { showJellyfinSignIn(dialect = mbDialect, typed = true) }
        jfAlternative.visibility = View.VISIBLE
        if (dialect == MbDialect.JELLYFIN) {
            jfAlternative2.text = "Use Quick Connect"
            // With a known address straight to the code; else the address first (Connect then starts Quick Connect on TV).
            jfAlternative2.setOnClickListener {
                showJellyfinSignIn(dialect = MbDialect.JELLYFIN, typed = true)
                if (!jfUrl.text.isNullOrBlank()) connectJellyfin()
            }
            jfAlternative2.visibility = View.VISIBLE
        }
        jfAlternative.requestFocus()
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) { runCatching { qrBitmap(url, 800) }.getOrNull() }
            if (bmp != null && generation == jellyfinPoll && phoneLink === server && !destroyed) {
                setQrSize(resources.getDimensionPixelSize(R.dimen.auth_qr_size))
                qrView.setImageBitmap(bmp)
                qrView.visibility = View.VISIBLE
            }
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
    @SuppressLint("SetTextI18n")
    private fun connectJellyfin() {
        val dialect = mbDialect
        val url = if (dialect == MbDialect.EMBY) EmbyUrl.normalise(jfUrl.text?.toString()) else JellyfinUrl.normalise(jfUrl.text?.toString())
        if (url == null) {
            fallback.text = "That isn't a server address. Try host:8096 or https://media.example.com"
            jfUrl.requestFocus()
            return
        }
        jellyfinPoll++
        jfCredentials.visibility = View.GONE
        jfCode.visibility = View.GONE
        qrView.visibility = View.GONE
        jfAlternative.visibility = View.GONE
        fallback.text = "Connecting to $url…"
        lifecycleScope.launch {
            val (info, product) = try {
                withContext(Dispatchers.IO) {
                    if (dialect == MbDialect.EMBY) EmbyAuth.publicInfo(url, jellyfinClient)
                    else JellyfinAuth.publicInfo(url, jellyfinClient) to null
                }
            } catch (e: Exception) {
                Log.w(TAG_JF, "No ${dialect.product} at ${LinkHttp.redactUrl(url)}: ${e.message}")
                fallback.text = "Can't reach ${if (dialect == MbDialect.EMBY) "an" else "a"} ${dialect.product} server at $url (${ErrorText.describe(e)})."
                jfConnect.requestFocus()
                return@launch
            }
            val problem = if (dialect == MbDialect.EMBY) EmbyVersion.problem(info.version, product)
            else if ((JellyfinVersion.parse(info.version)?.first() ?: 10) < 10) "This is an Emby server. Go back and choose Emby."
            else JellyfinVersion.problem(info.version)
            problem?.let {
                fallback.text = it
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

    @SuppressLint("SetTextI18n")
    private fun showPasswordForm(message: String? = null) {
        val (_, info) = jfServer ?: return
        jellyfinPoll++
        jfCode.visibility = View.GONE
        qrView.visibility = View.GONE
        // A problem (Quick Connect off, a failed sign-in) is the heading: the line below is often off screen.
        status.text = message ?: "Sign in to ${info.name}"
        fallback.text = serverLine(info)
        jellyfinForm.visibility = View.VISIBLE
        jfCredentials.visibility = View.VISIBLE
        jfPassword.setText("") // ✅ never prefilled
        jfAlternative.text = "Use Quick Connect"
        jfAlternative.setOnClickListener { startQuickConnect() }
        jfAlternative.visibility = if (mbDialect == MbDialect.EMBY) View.GONE else View.VISIBLE
        (if (jfUser.text.isNullOrBlank()) jfUser else jfPassword).requestFocus()
    }

    /** Quick Connect: show the code (and a QR to the server's Quick Connect page), poll up to 5 minutes. */
    @SuppressLint("SetTextI18n")
    private fun startQuickConnect() {
        val (url, info) = jfServer ?: return
        val generation = ++jellyfinPoll
        jfCredentials.visibility = View.GONE
        fallback.text = "Asking ${info.name} for a Quick Connect code…"
        lifecycleScope.launch {
            val qc = try {
                withContext(Dispatchers.IO) { JellyfinAuth.initiate(url, jellyfinClient) }
            } catch (e: Exception) {
                Log.w(TAG_JF, "Quick Connect failed: ${e.message}")
                showPasswordForm("Quick Connect didn't start (${ErrorText.describe(e)}): use your password")
                return@launch
            }
            if (generation != jellyfinPoll || destroyed) return@launch
            if (qc == null) {
                showPasswordForm("Quick Connect is off on ${info.name}: use your password")
                return@launch
            }
            status.text = "Enter this code in Jellyfin"
            // The code and QR need the room: the checked address is in the line below (BACK changes it).
            jellyfinForm.visibility = View.GONE
            jfCode.text = qc.code
            jfCode.visibility = View.VISIBLE
            fallback.text = "${serverLine(info)}\nIn Jellyfin on your phone or computer: your profile › Quick Connect" +
                    if (DeviceProfile.isTouch(this@AuthActivity)) "" else ", or scan the QR code."
            if (!DeviceProfile.isTouch(this@AuthActivity)) {
                val bmp = withContext(Dispatchers.Default) { runCatching { qrBitmap(JellyfinUrl.quickConnectPage(url), 800) }.getOrNull() }
                if (generation == jellyfinPoll && bmp != null) {
                    // Smaller than Plex's: here the code is the main way in, the QR only opens the server's page.
                    setQrSize(resources.getDimensionPixelSize(R.dimen.auth_qr_size_jellyfin))
                    qrView.setImageBitmap(bmp)
                    qrView.visibility = View.VISIBLE
                }
            }
            jfAlternative.text = "Use password instead"
            jfAlternative.setOnClickListener { showPasswordForm() }
            jfAlternative.visibility = View.VISIBLE
            jfAlternative.requestFocus()
            pollQuickConnect(url, info, qc, generation)
        }
    }

    /** ✅ Same limits as the Plex PIN: 5 minutes, a failed check just retries, and it stops with the screen. */
    @SuppressLint("SetTextI18n")
    private fun pollQuickConnect(url: String, info: JellyfinServerInfo, qc: JellyfinQuickConnect, generation: Int) {
        lifecycleScope.launch {
            val deadline = System.currentTimeMillis() + 5 * 60 * 1000
            while (System.currentTimeMillis() < deadline) {
                delay(3000)
                if (generation != jellyfinPoll || destroyed) return@launch
                val approved = withContext(Dispatchers.IO) { runCatching { JellyfinAuth.isApproved(url, jellyfinClient, qc.secret) }.getOrDefault(false) }
                if (generation != jellyfinPoll || destroyed) return@launch
                if (approved) {
                    try {
                        val signIn = withContext(Dispatchers.IO) { JellyfinAuth.withQuickConnect(url, jellyfinClient, qc.secret) }
                        finishJellyfin(url, info, signIn)
                    } catch (e: Exception) {
                        Log.w(TAG_JF, "Quick Connect sign-in failed: ${e.message}")
                        showPasswordForm("Quick Connect sign-in failed (${ErrorText.describe(e)})")
                    }
                    return@launch
                }
            }
            if (generation == jellyfinPoll && !destroyed) {
                jfCode.visibility = View.GONE
                qrView.visibility = View.GONE
                status.text = "The code expired"
                jfAlternative.text = "Get a new code"
                jfAlternative.setOnClickListener { startQuickConnect() }
                jfAlternative.requestFocus()
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun signInWithPassword() {
        val (url, info) = jfServer ?: return
        val user = jfUser.text?.toString()?.trim().orEmpty()
        val password = jfPassword.text?.toString().orEmpty()
        if (user.isEmpty()) {
            fallback.text = "Enter your ${mbDialect.product} user name."
            jfUser.requestFocus()
            return
        }
        status.text = "Signing in…"
        jfSignIn.isEnabled = false
        lifecycleScope.launch {
            try {
                val signIn = withContext(Dispatchers.IO) {
                    if (mbDialect == MbDialect.EMBY) EmbyAuth.byName(url, jellyfinClient, user, password)
                    else JellyfinAuth.byName(url, jellyfinClient, user, password)
                }
                finishJellyfin(url, info, signIn)
            } catch (e: Exception) {
                jfSignIn.isEnabled = true
                jfPassword.setText("")
                status.text = if ((e as? PlexApi.HttpStatusException)?.code == 401) "Wrong user name or password"
                else "Sign-in failed (${ErrorText.describe(e)})"
                fallback.text = serverLine(info)
                jfPassword.requestFocus()
            }
        }
    }

    /**
     * Signed in: the token goes to the Keystore-encrypted store, the server becomes a source (2.7.0: added
     * beside the others; signing in to the same server again replaces its entry).
     */
    private fun finishJellyfin(url: String, info: JellyfinServerInfo, signIn: JellyfinSignIn) {
        jellyfinPoll++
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
        jellyfinPoll++
        stopPhoneLink()
        super.onDestroy()
    }

    @SuppressLint("SetTextI18n")
    private fun pollForToken(pins: List<Pin>) {
        val pinId = pins.first().id
        runOnUiThread { status.text = "Waiting for authorization…" }

        val sp = getSharedPreferences("plex", MODE_PRIVATE)
        // ✅ Five minutes, not two: the browser hand-off has to cover typing an email, a password and
        // a 2FA code, and the old window expired mid sign-in.
        val deadline = System.currentTimeMillis() + (5 * 60 * 1000)

        pollingPinId = pinId
        while (System.currentTimeMillis() < deadline) {
            if (destroyed || pollingPinId != pinId) return
            val token = pins.firstNotNullOfOrNull { p -> checkPin(p.id, p.code)?.takeIf { it.isNotBlank() && it != "null" } }
            if (destroyed || pollingPinId != pinId) return
            if (!token.isNullOrBlank() && token != "null") {
                // A new sign-in: any Home user and kept-aside owner token belonged to the old one.
                AppPrefs(this).signOut()
                sp.edit { putString("plexToken", token) }
                AppPrefs(this).addPlexSource()
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    status.text = "Signed in ✔"
                    chooseUserThenGo()
                }
                return
            }
            Thread.sleep(1000)
        }

        runOnUiThread { if (!destroyed) showRetry("Sign-in timed out.") }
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
