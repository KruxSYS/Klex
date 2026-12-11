package com.kruxsys.klex.merge

import com.kruxsys.klex.PlexItem
import java.text.Normalizer
import java.util.Locale

/**
 * What makes two copies of a title "the same" across servers (2.7.0 merged libraries). Pure.
 *
 * - Provider ids first: IMDb, TMDB, TVDB (Plex `<Guid>`, Jellyfin/Emby `ProviderIds`), namespaced by kind
 *   so a movie never matches a show or an episode with the same number.
 * - Else the normalised title + year (movies, shows), or the show's normalised title + season + episode
 *   (episodes) — but never when both copies carry an id of the same provider and the ids differ.
 */
object MergeKeys {

    /** "movie", "show", "episode", or null for kinds that are never merged (seasons, extras …). */
    fun kindOf(item: PlexItem): String? = when (item.type) {
        "movie" -> "movie"
        "show" -> "show"
        "episode" -> "episode"
        else -> null
    }

    /** Lower case, accents and punctuation gone, `&` → "and", spaces collapsed: "Amélie!" → "amelie". */
    fun normaliseTitle(title: String?): String {
        val t = Normalizer.normalize(title.orEmpty(), Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)
            .replace("&", " and ")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
        return t.replace(Regex("\\s+"), " ")
    }

    /** The item's provider-id keys ("movie|imdb:tt0133093", "show|tvdb:81189", …). */
    fun idKeys(item: PlexItem): Set<String> {
        val kind = kindOf(item) ?: return emptySet()
        return item.guids.mapNotNull { (provider, id) ->
            val v = id.trim().lowercase(Locale.ROOT)
            if (v.isEmpty() || v == "0") null else "$kind|$provider:$v"
        }.toSet()
    }

    /** The fallback key, or null when there isn't enough to go on (a movie/show without a year, an episode without numbers). */
    fun titleKey(item: PlexItem): String? = when (kindOf(item)) {
        "movie", "show" -> {
            val t = normaliseTitle(item.title)
            val y = item.year
            if (t.isEmpty() || y == null) null else "${item.type}|t:$t:$y"
        }
        "episode" -> {
            val show = normaliseTitle(item.grandparentTitle)
            val s = item.parentIndex
            val e = item.index
            if (show.isEmpty() || s == null || e == null) null else "episode|s:$show:$s:$e"
        }
        else -> null
    }

    /** Both carry an id of the same provider and the ids differ: different titles, whatever the names say. */
    fun conflict(a: PlexItem, b: PlexItem): Boolean = a.guids.any { (provider, id) ->
        val other = b.guids[provider]
        other != null && !other.equals(id, ignoreCase = true)
    }

    /** Whether [a] and [b] are copies of one title (same kind, a shared id, or the same title key without a conflict). */
    fun same(a: PlexItem, b: PlexItem): Boolean {
        if (kindOf(a) == null || kindOf(a) != kindOf(b)) return false
        if (conflict(a, b)) return false
        if (idKeys(a).any { it in idKeys(b) }) return true
        val ta = titleKey(a)
        return ta != null && ta == titleKey(b)
    }
}
