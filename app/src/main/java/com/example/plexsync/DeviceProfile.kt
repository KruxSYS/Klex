package com.example.plexsync

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.view.View

/**
 * Which kind of device the app is running on.
 *
 * ✅ The single source of truth. The TV build and the phone build are one APK, so everything that
 * genuinely differs at runtime — the D-pad wiring, the nav menu's open/close rules, the player's key
 * routing — asks here instead of checking `uiMode` in a dozen places.
 *
 * Anything that can be expressed as a resource should be, not asked here: the TV numbers and layouts
 * live under the `-television` qualifier (`values-television/`, `layout-television/`) and the phone
 * ones are the defaults. This is only for behaviour resources can't carry.
 */
object DeviceProfile {

    private var cachedIsTv: Boolean? = null

    /**
     * Android TV: a D-pad, no touchscreen, overscan-safe layouts.
     *
     * `UI_MODE_TYPE_TELEVISION` is what Android TV reports and what picks the `-television` resource
     * qualifier, so the two always agree. The leanback feature is a second opinion for the odd box
     * that ships a leanback launcher without setting the ui mode.
     */
    fun isTv(context: Context): Boolean = cachedIsTv ?: run {
        val uiType = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        val tv = uiType == Configuration.UI_MODE_TYPE_TELEVISION ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        cachedIsTv = tv
        tv
    }

    /** Phones and tablets: touch first, no D-pad to rely on. */
    fun isTouch(context: Context): Boolean = !isTv(context)

    /**
     * A tablet-sized touch device. Not cached: a foldable changes this without the process restarting.
     */
    fun isTablet(context: Context): Boolean =
        isTouch(context) && context.resources.configuration.smallestScreenWidthDp >= TABLET_SW_DP

    /** A handset: touch, and narrower than a tablet. */
    fun isPhone(context: Context): Boolean =
        isTouch(context) && context.resources.configuration.smallestScreenWidthDp < TABLET_SW_DP

    private const val TABLET_SW_DP = 600
}

/** [DeviceProfile.isTv] for the view's own context, for the many places that only have a view. */
val View.isTvDevice: Boolean
    get() = DeviceProfile.isTv(context)
