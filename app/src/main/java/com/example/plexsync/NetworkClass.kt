package com.example.plexsync

import android.content.Context
import android.net.ConnectivityManager
import androidx.core.content.getSystemService

/**
 * Is the connection one you pay for by the gigabyte?
 *
 * ✅ A TV sits on the same wired or Wi-Fi network all its life, so nothing here ever applied to it.
 * A phone leaves the house, and the app's instinct off Wi-Fi is wrong in both directions: Original
 * quality tries to direct play a 4K remux over cellular, and the server is reached through a Plex
 * relay rather than the LAN address, which is far slower than anything on the sofa.
 */
object NetworkClass {

    /**
     * The active network charges by data volume (cellular, or a metered hotspot). Falls back to
     * "not metered" when it can't tell, so a missing permission never silently caps quality.
     */
    fun isMetered(context: Context): Boolean {
        if (DeviceProfile.isTv(context)) return false
        return try {
            context.getSystemService<ConnectivityManager>()?.isActiveNetworkMetered == true
        } catch (_: Throwable) {
            false
        }
    }
}
