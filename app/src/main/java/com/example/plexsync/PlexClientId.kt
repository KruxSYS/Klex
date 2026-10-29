package com.example.plexsync

import android.content.Context
import java.util.UUID

object PlexClientId {
    private const val PREFS = "plex"
    private const val KEY = "clientIdentifier"

    fun get(context: Context): String {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = p.getString(KEY, null)
        if (!existing.isNullOrBlank()) return existing

        val created = UUID.randomUUID().toString()
        p.edit().putString(KEY, created).apply()
        return created
    }
}
