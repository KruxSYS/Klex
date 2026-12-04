package com.kruxsys.klex.update

import org.json.JSONException
import org.json.JSONObject

/**
 * One release as the update feed (`latest.json`, written by `service/web/publish-apk.sh`) describes it.
 * [url] is already resolved against the feed's address and is null when missing or not allowed;
 * [sha256] is lower-case hex, null when missing or malformed.
 */
data class UpdateInfo(
    val version: String,
    val versionCode: Long?,
    val url: String?,
    val sizeBytes: Long?,
    val sha256: String?,
    val minSdk: Int,
    val notes: String?
)

enum class UpdateAvailability {
    /** Newer, installable on this Android version, with a download address and a checksum. */
    AVAILABLE,
    /** Same or older build than the one installed. */
    UP_TO_DATE,
    /** Newer, but needs a newer Android than this device has. */
    NEEDS_NEWER_ANDROID,
    /** Newer, but the feed lacks the address or checksum needed to install it safely. */
    INCOMPLETE
}

/** The feed is not JSON (or not a JSON object). */
class UpdateFeedException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Reads the update feed. Pure (org.json only), so it is unit-tested. */
object UpdateFeed {

    /** Release notes longer than this are cut (the publish script already caps them). */
    const val NOTES_MAX = 500

    private val SHA256 = Regex("^[0-9a-fA-F]{64}$")

    /**
     * Parses [text] fetched from [feedUrl]. Unknown fields are ignored; missing optional ones are null.
     * [allowCleartext] lets the APK address be plain http (test builds with an overridden feed only).
     */
    fun parse(text: String, feedUrl: String, allowCleartext: Boolean): UpdateInfo {
        val o = try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw UpdateFeedException("The update feed is not valid JSON", e)
        }
        val code = longOrNull(o.opt("versionCode"))?.takeIf { it > 0 }
        val version = o.optString("version", "").trim().ifEmpty { code?.toString() ?: "?" }
        val url = o.optString("url", "").trim().takeIf { it.isNotEmpty() }
            ?.let { UpdateUrls.resolve(feedUrl, it, allowCleartext) }
        val sha = o.optString("sha256", "").trim().takeIf { SHA256.matches(it) }?.lowercase()
        val size = longOrNull(o.opt("sizeBytes"))?.takeIf { it > 0 }
        val minSdk = longOrNull(o.opt("minSdk"))?.toInt() ?: 1
        val notes = o.optString("notes", "").trim().takeIf { it.isNotEmpty() }?.let(::capNotes)
        return UpdateInfo(version, code, url, size, sha, minSdk, notes)
    }

    /** Whether [info] is an update this device ([installedCode], API [sdkInt]) can take. */
    fun availability(info: UpdateInfo, installedCode: Long, sdkInt: Int): UpdateAvailability {
        val code = info.versionCode ?: return UpdateAvailability.INCOMPLETE
        if (code <= installedCode) return UpdateAvailability.UP_TO_DATE
        if (info.url == null || info.sha256 == null) return UpdateAvailability.INCOMPLETE
        if (info.minSdk > sdkInt) return UpdateAvailability.NEEDS_NEWER_ANDROID
        return UpdateAvailability.AVAILABLE
    }

    /** Cuts to [NOTES_MAX] characters without splitting a surrogate pair. */
    fun capNotes(notes: String): String {
        if (notes.length <= NOTES_MAX) return notes
        var end = NOTES_MAX
        if (Character.isHighSurrogate(notes[end - 1])) end--
        return notes.substring(0, end).trimEnd()
    }

    private fun longOrNull(v: Any?): Long? = when (v) {
        is Int -> v.toLong()
        is Long -> v
        is Number -> v.toDouble().takeIf { it == Math.floor(it) && !it.isInfinite() }?.toLong()
        is String -> v.trim().toLongOrNull()
        else -> null
    }
}
