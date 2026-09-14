package com.example.plexsync

import android.content.Context
import androidx.core.content.edit

/** Viewer preferences, in the same "plex" SharedPreferences as the sign-in token. */
class AppPrefs(context: Context) {
    private val sp = context.getSharedPreferences("plex", Context.MODE_PRIVATE)

    /** Roll on to the next episode when one ends (host or solo only). */
    var autoPlayNext: Boolean
        get() = sp.getBoolean(KEY_AUTO_NEXT, true)
        set(value) = sp.edit { putBoolean(KEY_AUTO_NEXT, value) }

    var autoSkipIntro: Boolean
        get() = sp.getBoolean(KEY_SKIP_INTRO, false)
        set(value) = sp.edit { putBoolean(KEY_SKIP_INTRO, value) }

    var autoSkipCredits: Boolean
        get() = sp.getBoolean(KEY_SKIP_CREDITS, false)
        set(value) = sp.edit { putBoolean(KEY_SKIP_CREDITS, value) }

    /** clientIdentifier of the server to open at start. */
    var lastServerId: String?
        get() = sp.getString(KEY_LAST_SERVER, null)
        set(value) = sp.edit { putString(KEY_LAST_SERVER, value) }

    fun signOut() = sp.edit { remove("plexToken") }

    private companion object {
        const val KEY_AUTO_NEXT = "autoPlayNext"
        const val KEY_SKIP_INTRO = "autoSkipIntro"
        const val KEY_SKIP_CREDITS = "autoSkipCredits"
        const val KEY_LAST_SERVER = "lastServerId"
    }
}
