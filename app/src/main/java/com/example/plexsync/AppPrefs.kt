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

    /** Subtitles start off (webui DEFAULT_PREFS.subsOn) until the viewer turns them on. */
    var subtitlesOn: Boolean
        get() = sp.getBoolean(KEY_SUBS_ON, false)
        set(value) = sp.edit { putBoolean(KEY_SUBS_ON, value) }

    /** Language of the subtitles last picked (PlexStream.languageKey), reused for the next item. */
    var subtitleLanguage: String?
        get() = sp.getString(KEY_SUBS_LANG, null)
        set(value) = sp.edit { putString(KEY_SUBS_LANG, value) }

    /** Language of the audio track last picked, reused when the next item has it. */
    var audioLanguage: String?
        get() = sp.getString(KEY_AUDIO_LANG, null)
        set(value) = sp.edit { putString(KEY_AUDIO_LANG, value) }

    /** Transcode quality (playback.Qualities id, same ids as webui prefs.qualityId); "auto" lets Plex decide. */
    var qualityId: String
        get() = sp.getString(KEY_QUALITY, null) ?: "auto"
        set(value) = sp.edit { putString(KEY_QUALITY, value) }

    /**
     * Send Dolby/DTS audio untouched over HDMI (for a receiver). Off by default: passthrough audio
     * can't be volume-controlled on the device, so it is decoded or converted by Plex instead.
     */
    var audioPassthrough: Boolean
        get() = sp.getBoolean(KEY_PASSTHROUGH, false)
        set(value) = sp.edit { putBoolean(KEY_PASSTHROUGH, value) }

    /** Seconds LEFT (controls hidden), ⏪ and the remote's rewind key skip back. */
    var skipBackSec: Int
        get() = sp.getInt(KEY_SKIP_BACK, 10)
        set(value) = sp.edit { putInt(KEY_SKIP_BACK, value) }

    /** Seconds RIGHT (controls hidden), ⏩ and the remote's fast-forward key skip forward. */
    var skipForwardSec: Int
        get() = sp.getInt(KEY_SKIP_FORWARD, 30)
        set(value) = sp.edit { putInt(KEY_SKIP_FORWARD, value) }

    /** Player volume boost in dB (0 = off), applied on the device. */
    var volumeBoostDb: Int
        get() = sp.getInt(KEY_VOLUME_BOOST, 0)
        set(value) = sp.edit { putInt(KEY_VOLUME_BOOST, value) }

    /** Vocal boost level: 0 off, 1 low, 2 medium, 3 high. */
    var vocalBoost: Int
        get() = sp.getInt(KEY_VOCAL_BOOST, 0)
        set(value) = sp.edit { putInt(KEY_VOCAL_BOOST, value) }

    /** Fold 5.1/7.1 down to stereo on the device (and turn passthrough off while it's on). */
    var stereoDownmix: Boolean
        get() = sp.getBoolean(KEY_STEREO, false)
        set(value) = sp.edit { putBoolean(KEY_STEREO, value) }

    /** Audio sync remembered for one title (ms, positive = sound later); 0 when never set. */
    fun audioDelayMs(ratingKey: String): Int = sp.getInt(KEY_AUDIO_DELAY_PREFIX + ratingKey, 0)

    fun setAudioDelayMs(ratingKey: String, ms: Int) = sp.edit {
        if (ms == 0) remove(KEY_AUDIO_DELAY_PREFIX + ratingKey) else putInt(KEY_AUDIO_DELAY_PREFIX + ratingKey, ms)
    }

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
        const val KEY_SUBS_ON = "subtitlesOn"
        const val KEY_SUBS_LANG = "subtitleLanguage"
        const val KEY_AUDIO_LANG = "audioLanguage"
        const val KEY_QUALITY = "qualityId"
        const val KEY_PASSTHROUGH = "audioPassthrough"
        const val KEY_SKIP_BACK = "skipBackSec"
        const val KEY_SKIP_FORWARD = "skipForwardSec"
        const val KEY_VOLUME_BOOST = "volumeBoostDb"
        const val KEY_VOCAL_BOOST = "vocalBoost"
        const val KEY_STEREO = "stereoDownmix"
        const val KEY_AUDIO_DELAY_PREFIX = "audioDelay_"
    }
}
