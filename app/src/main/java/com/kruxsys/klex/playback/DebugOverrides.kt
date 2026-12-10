package com.kruxsys.klex.playback

/**
 * TEST ONLY switches for checks on the pipeline's emulator, read from the `plex` prefs and honoured only when
 * the build is a debug build ([active] with `BuildConfig.DEBUG`, a compile-time false in release, so R8 drops the
 * reads and their keys from the release APK; `DebugOverridesTest` and the report's dex check guard that).
 * Set them with `run-as` in `shared_prefs/plex.xml`; never from the UI.
 */
object DebugOverrides {
    /** Treat the output as taking TrueHD (the emulator's AudioCapabilities have none), so the DASH branch runs. */
    const val KEY_FORCE_TRUEHD_PASS = "debugForceTrueHdPassthrough"

    /** Point the DASH stream's media item at a start URL that doesn't exist, to exercise the HLS retry. */
    const val KEY_BREAK_DASH = "debugBreakDashStart"

    fun active(isDebugBuild: Boolean, flag: Boolean): Boolean = isDebugBuild && flag
}
