package com.example.plexsync

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.ui.common.ProfileAdapter
import kotlinx.coroutines.Dispatchers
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

import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter

class AuthActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var fallback: TextView
    private lateinit var qrView: ImageView
    private lateinit var signInButton: TextView

    private val productName = "AndroidTV"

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

        // If already signed in, skip
        val sp = getSharedPreferences("plex", MODE_PRIVATE)
        val token = sp.getString("plexToken", null)

        if (!token.isNullOrBlank()) {
            status.text = "Checking sign-in…"
            thread {
                val check = validatePlexToken(token)
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    if (check == TokenCheck.REJECTED) {
                        sp.edit { remove("plexToken") }
                        startSignIn()
                    } else {
                        // VALID, or plex.tv unreachable: keep the token; the library shows its own
                        // connection errors and works again once the network is back.
                        chooseUserThenGo()
                    }
                }
            }
        } else {
            startSignIn()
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
                val bmp = if (useBrowser) null else makeQrBitmap(url, 800)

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
    private fun goPlexLibrary() {
        startActivity(Intent(this, PlexLibraryActivity::class.java))
        finish()
    }

    override fun onDestroy() {
        destroyed = true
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

    private fun makeQrBitmap(text: String, size: Int): Bitmap {
        val matrix = MultiFormatWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bmp = createBitmap(size, size)

        for (y in 0 until size) {
            for (x in 0 until size) {
                bmp[x, y] = if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        return bmp
    }
}
