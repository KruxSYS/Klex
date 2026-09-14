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

    /** Seconds the player controls stay up without a key press. */
    var controlsHideSec: Int
        get() = sp.getInt(KEY_CONTROLS_HIDE, 5)
        set(value) = sp.edit { putInt(KEY_CONTROLS_HIDE, value) }

    /** Let the TV's screensaver start while nothing is playing. Off (default) keeps the screen on in the app. */
    var allowScreensaver: Boolean
        get() = sp.getBoolean(KEY_SCREENSAVER, false)
        set(value) = sp.edit { putBoolean(KEY_SCREENSAVER, value) }

    /** Play the file itself when the device can (Original / Auto quality); off always uses Plex's transcoder. */
    var allowDirectPlay: Boolean
        get() = sp.getBoolean(KEY_DIRECT_PLAY, true)
        set(value) = sp.edit { putBoolean(KEY_DIRECT_PLAY, value) }

    /** How a partly watched card or episode starts (ResumeMode). */
    var resumeMode: String
        get() = sp.getString(KEY_RESUME_MODE, null) ?: ResumeMode.DEFAULT
        set(value) = sp.edit { putString(KEY_RESUME_MODE, value) }

    /** Subtitle size index into playback.SubtitleSizes (1 = medium). */
    var subtitleSize: Int
        get() = sp.getInt(KEY_SUBTITLE_SIZE, 1)
        set(value) = sp.edit { putInt(KEY_SUBTITLE_SIZE, value) }

    /** Name others see in a watch party; null uses the device model. */
    var roomName: String?
        get() = sp.getString(KEY_ROOM_NAME, null)
        set(value) = sp.edit { if (value.isNullOrBlank()) remove(KEY_ROOM_NAME) else putString(KEY_ROOM_NAME, value) }

    /** Show room chat as messages over the video. */
    var showRoomChat: Boolean
        get() = sp.getBoolean(KEY_ROOM_CHAT, true)
        set(value) = sp.edit { putBoolean(KEY_ROOM_CHAT, value) }

    /** Show direct play / transcode, resolution, codecs and dropped frames under the title while the controls are up. */
    var showStreamInfo: Boolean
        get() = sp.getBoolean(KEY_STREAM_INFO, false)
        set(value) = sp.edit { putBoolean(KEY_STREAM_INFO, value) }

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

    /** Every viewer setting back to its default, including per-title audio sync. Sign-in and server stay. */
    fun resetViewerSettings() = sp.edit {
        VIEWER_KEYS.forEach(::remove)
        sp.all.keys.filter { it.startsWith(KEY_AUDIO_DELAY_PREFIX) }.forEach(::remove)
    }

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
        const val KEY_CONTROLS_HIDE = "controlsHideSec"
        const val KEY_SCREENSAVER = "allowScreensaver"
        const val KEY_DIRECT_PLAY = "allowDirectPlay"
        const val KEY_RESUME_MODE = "resumeMode"
        const val KEY_SUBTITLE_SIZE = "subtitleSize"
        const val KEY_ROOM_NAME = "roomName"
        const val KEY_ROOM_CHAT = "showRoomChat"
        const val KEY_STREAM_INFO = "showStreamInfo"

        val VIEWER_KEYS = listOf(
            KEY_AUTO_NEXT, KEY_SKIP_INTRO, KEY_SKIP_CREDITS, KEY_SUBS_ON, KEY_SUBS_LANG, KEY_AUDIO_LANG, KEY_QUALITY,
            KEY_PASSTHROUGH, KEY_SKIP_BACK, KEY_SKIP_FORWARD, KEY_VOLUME_BOOST, KEY_VOCAL_BOOST, KEY_STEREO,
            KEY_CONTROLS_HIDE, KEY_SCREENSAVER, KEY_DIRECT_PLAY, KEY_RESUME_MODE, KEY_SUBTITLE_SIZE,
            KEY_ROOM_NAME, KEY_ROOM_CHAT, KEY_STREAM_INFO
        )
    }
}

/** Settings > Partly watched titles. */
object ResumeMode {
    /** Continue Watching resumes; a partly watched episode asks. */
    const val DEFAULT = "default"
    const val ASK = "ask"
    const val RESUME = "resume"
    const val START = "start"
}
