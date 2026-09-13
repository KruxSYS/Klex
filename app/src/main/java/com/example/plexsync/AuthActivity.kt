package com.example.plexsync

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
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

    private val productName = "AndroidTV"

    private val clientId: String by lazy {
        val sp = getSharedPreferences("plex", MODE_PRIVATE)
        sp.getString("clientId", null) ?: UUID.randomUUID().toString().also {
            sp.edit().putString("clientId", it).apply()
        }
    }

    private data class Pin(val id: Long, val code: String)

    private fun validatePlexToken(token: String): Boolean {
        return try {
            val url = URL("https://plex.tv/api/v2/user")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Plex-Token", token)
                setRequestProperty("X-Plex-Client-Identifier", clientId)
            }
            val code = conn.responseCode
            code in 200..299
        } catch (_: Exception) {
            false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_auth)

        status = findViewById(R.id.status)
        fallback = findViewById(R.id.fallback)
        qrView = findViewById(R.id.qr)

        // If already signed in, skip
        val sp = getSharedPreferences("plex", MODE_PRIVATE)
        val token = sp.getString("plexToken", null)

        if (!token.isNullOrBlank()) {
            status.text = "Checking sign-in…"
            thread {
                val ok = validatePlexToken(token)
                runOnUiThread {
                    if (ok) {
                        //goTautulli()
                        goPlexLibrary()
                    } else {
                        sp.edit().remove("plexToken").apply()
                        startQrLogin()
                    }
                }
            }
        } else {
            startQrLogin()
        }
    }

    @SuppressLint("SetTextI18n")
    private fun startQrLogin() {
        status.text = "Requesting Plex sign-in code…"

        thread {
            try {
                val pin = createPin()

                // Build the URL that the PHONE will open after scanning.
                // This is Plex's Auth App URL (polling flow). :contentReference[oaicite:2]{index=2}
                val authUrl = buildPlexAuthUrl(pin.code)

                // Render QR
                val bmp = makeQrBitmap(authUrl, 800)

                runOnUiThread {
                    qrView.setImageBitmap(bmp)
                    status.text = "Scan the QR code with your phone to sign in"
                    // Optional fallback: show URL (or you can show a short hint)
                    fallback.text = "If scan fails, open Plex and sign in on your phone."
                }

                // Poll for token
                pollForToken(pin.id, pin.code)

            }catch (e: Exception) {
                android.util.Log.e("PLEX_AUTH", "Auth failed", e)
                runOnUiThread { status.text = "Auth failed: ${e}" }
            }
        }
    }

    private fun buildPlexAuthUrl(pinCode: String): String {
        val forwardUrl = "https://plex.tv/" // for polling, can be any https; not used by your TV app
        val ctxKey = "context%5Bdevice%5D%5Bproduct%5D" // context[device][product]

        return "https://app.plex.tv/auth#?" +
                "clientID=" + URLEncoder.encode(clientId, "UTF-8") +
                "&code=" + URLEncoder.encode(pinCode, "UTF-8") +
                "&$ctxKey=" + URLEncoder.encode(productName, "UTF-8")
    }

    private fun createPin(): Pin {
        val url = URL("https://plex.tv/api/v2/pins?strong=true")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            // No request body needed for this endpoint
            setRequestProperty("Accept", "application/json")

            // “X-Plex-*” headers commonly used with Plex auth flows :contentReference[oaicite:1]{index=1}
            setRequestProperty("X-Plex-Product", productName)
            setRequestProperty("X-Plex-Client-Identifier", clientId)
            setRequestProperty("X-Plex-Platform", "AndroidTV")
            setRequestProperty("X-Plex-Device", "AndroidTV")
            setRequestProperty("X-Plex-Device-Name", "AndroidTV")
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

    private fun goTautulli() {
        startActivity(Intent(this, ActivityTautulli::class.java))
        finish()
    }

    @OptIn(UnstableApi::class)
    private fun goPlexLibrary() {
        startActivity(Intent(this, PlexLibraryActivity::class.java))
        finish()
    }
    @SuppressLint("SetTextI18n")
    private fun pollForToken(pinId: Long, pinCode: String) {
        runOnUiThread { status.text = "Waiting for authorization…" }

        val sp = getSharedPreferences("plex", MODE_PRIVATE)
        val deadline = System.currentTimeMillis() + (2 * 60 * 1000) // 2 minutes

        while (System.currentTimeMillis() < deadline) {
            val token = checkPin(pinId, pinCode)
            if (!token.isNullOrBlank() && token != "null") {
                sp.edit().putString("plexToken", token).apply()
                runOnUiThread {
                    status.text = "Signed in ✔"
                    //goTautulli()
                    goPlexLibrary()
                }
                return
            }
            Thread.sleep(1000)
        }

        runOnUiThread { status.text = "Timed out. Restart sign-in." }
    }

    private fun checkPin(pinId: Long, pinCode: String): String? {
        val url = URL("https://plex.tv/api/v2/pins/$pinId?code=${URLEncoder.encode(pinCode, "UTF-8")}")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Plex-Client-Identifier", clientId)
        }

        val response = conn.inputStream.bufferedReader().use(BufferedReader::readText)
        val json = JSONObject(response)

        return if (json.isNull("authToken")) null else json.getString("authToken")
    }

    private fun makeQrBitmap(text: String, size: Int): Bitmap {
        val matrix = MultiFormatWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)

        for (y in 0 until size) {
            for (x in 0 until size) {
                bmp.setPixel(x, y, if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
            }
        }
        return bmp
    }

    private fun goMain() {
        // startActivity(Intent(this, MainActivity::class.java))
        // finish()
    }
}