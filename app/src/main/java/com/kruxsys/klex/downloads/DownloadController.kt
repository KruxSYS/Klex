package com.kruxsys.klex.downloads

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexHttp
import com.kruxsys.klex.PlexPlaybackMeta
import com.kruxsys.klex.PlexPlaybackParser
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.PlexStream
import com.kruxsys.klex.PlexThumbs
import com.kruxsys.klex.playback.DirectPlay
import com.kruxsys.klex.playback.PlaybackController
import com.kruxsys.klex.plexHeaders
import com.kruxsys.klex.sources.plexApiFor
import com.kruxsys.klex.ui.BrowseHost
import com.kruxsys.klex.ui.PanelOption
import com.kruxsys.klex.ui.common.formatClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File

/**
 * The app's side of downloads: starting them (with the direct-play and storage checks), saving what the
 * offline player and the list need (Plex metadata, poster, text subtitles), and the per-download actions in
 * the side panel. Lives as long as the activity; the engine ([KlexDownloads]) outlives it.
 */
@OptIn(UnstableApi::class)
class DownloadController(
    private val activity: ComponentActivity,
    private val scope: CoroutineScope,
    private val host: BrowseHost,
    private val playDownload: (id: String, startMs: Long) -> Unit,
    /** Called when downloads were queued (the activity starts following the engine then). */
    private val onQueued: () -> Unit = {}
) {
    val engine: KlexDownloads get() = KlexDownloads.get(activity)

    private val clientId = com.kruxsys.klex.PlexClientId.get(activity)

    private val notificationPermission =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* downloads run either way */ }

    init {
        engine.onCompleted = { r -> scope.launch { completeExtras(r) } }
    }

    // =====================================================================================
    // Starting downloads
    // =====================================================================================

    /** What a pick in the Details panel or an item's options means: queue it, or its actions when it exists. */
    fun downloadOrShow(server: PlexServer, ratingKey: String) {
        val id = engine.idFor(server.clientIdentifier, ratingKey)
        if (engine.store.get(id) != null) showActions(id) else download(server, listOf(ratingKey), what = null)
    }

    /**
     * Download [ratingKeys] (movies or episodes) from [server]. Already downloaded ones are skipped. [what]
     * names a batch for the confirmation ("season 1"); null for a single title.
     */
    fun download(server: PlexServer, ratingKeys: List<String>, what: String?) {
        askNotificationPermissionOnce()
        val wanted = ratingKeys.filter { engine.store.get(engine.idFor(server.clientIdentifier, it)) == null }
        if (wanted.isEmpty()) {
            host.showMessage(if (ratingKeys.size == 1) "Already in Downloads" else "All of them are already in Downloads")
            return
        }
        if (wanted.size > 1) host.showMessage("Checking ${wanted.size} files…")
        scope.launch {
            val fetched = try {
                withContext(Dispatchers.IO) { fetchMetas(server, wanted) }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "Couldn't read Plex metadata for a download", t)
                host.showMessage("Couldn't reach ${server.name} to download")
                return@launch
            }
            val usable = fetched.filter { it.meta.partKey != null && it.meta.partId != null && it.meta.type in TYPES }
            if (usable.isEmpty()) {
                host.showMessage("Nothing here can be downloaded")
                return@launch
            }
            confirmAndQueue(server, usable, what)
        }
    }

    /** The Details panel for a show's season: the selected episode, the whole season, its unwatched episodes. */
    fun showSeasonPanel(server: PlexServer, seasonLabel: String, episodes: List<PlexEpisode>, selected: PlexEpisode?) {
        val sid = server.clientIdentifier
        val all = engine.statusesFor(sid)
        val statuses = episodes.associate { it.ratingKey to all[it.ratingKey] }
        val unwatched = episodes.filter { !it.isWatched && statuses[it.ratingKey] == null }
        val missing = episodes.filter { statuses[it.ratingKey] == null }
        val have = episodes.size - missing.size
        val rows = ArrayList<Pair<PanelOption, () -> Unit>>()
        if (selected != null) {
            val code = DownloadFormat.episodeCode(selected.seasonIndex, selected.episodeIndex)
            val name = listOfNotNull(code, selected.title).joinToString(" · ")
            val st = statuses[selected.ratingKey]
            rows += PanelOption(if (st == null) "Download $name" else name, st?.let(DownloadFormat::statusLine)) to {
                downloadOrShow(server, selected.ratingKey)
            }
        }
        if (missing.isNotEmpty()) {
            rows += PanelOption(
                "Download $seasonLabel",
                listOfNotNull(DownloadFormat.count(missing.size, "episode"), "$have already downloaded".takeIf { have > 0 }).joinToString(" · ")
            ) to { download(server, missing.map { it.ratingKey }, seasonLabel.lowercase()) }
        }
        if (unwatched.isNotEmpty()) {
            val note = if (unwatched.size == missing.size) " · the same as the whole season" else ""
            rows += PanelOption("Download all unwatched in $seasonLabel", DownloadFormat.count(unwatched.size, "episode") + note) to {
                download(server, unwatched.map { it.ratingKey }, "the unwatched episodes of ${seasonLabel.lowercase()}")
            }
        }
        if (rows.isEmpty() || (missing.isEmpty() && selected == null)) {
            host.showMessage("Every episode of $seasonLabel is in Downloads")
            return
        }
        host.showOptions("Download · $seasonLabel", rows.map { it.first }) { i -> rows.getOrNull(i)?.second?.invoke() }
    }

    private data class Fetched(val meta: PlexPlaybackMeta, val xml: String)

    /** Each title's playback metadata (4 at a time), as parsed and as the XML to keep. */
    private suspend fun fetchMetas(server: PlexServer, keys: List<String>): List<Fetched> {
        val gate = Semaphore(4)
        return kotlinx.coroutines.coroutineScope {
            keys.map { key ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        val xml = (host.api.plexApiFor(server) ?: error("Downloads are for Plex servers"))
                            .fetchPlaybackMetaXml(server.baseUrl, server.accessToken, key)
                        // ✅ The kept copy never carries the token (Plex doesn't echo it, but make sure).
                        val clean = DownloadSecrets.scrub(xml, server.accessToken)
                        Fetched(PlexPlaybackParser.parseXml(clean, key), clean)
                    }
                }
            }.awaitAll()
        }
    }

    private fun confirmAndQueue(server: PlexServer, items: List<Fetched>, what: String?) {
        // Storage first: nothing is asked if it can't fit anyway.
        val entries = engine.entries()
        val newBytes = items.sumOf { it.meta.partSize ?: 0L }
        val check = StorageLimit.check(
            newBytes = newBytes,
            committedBytes = entries.sumOf { it.record.sizeBytes },
            remainingBytes = entries.sumOf { it.remainingBytes },
            limitGb = host.prefs.downloadLimitGb,
            freeBytes = engine.freeBytes()
        )
        StorageLimit.message(check)?.let {
            host.showMessage(it)
            return
        }

        val blocked = items.associateWith { blocker(it.meta) }.filterValues { it != null }
        val playable = items.filter { it !in blocked }
        val size = DownloadFormat.size(newBytes)
        when {
            blocked.isNotEmpty() && items.size == 1 -> host.showOptions(
                "This file may not play offline on this device",
                listOf(PanelOption("Download anyway", "${blocked.values.first()} · $size"), PanelOption("Cancel"))
            ) { if (it == 0) queue(server, items) }

            blocked.isNotEmpty() -> {
                val rows = buildList {
                    add(PanelOption("Download all ${items.size}", size) to items)
                    if (playable.isNotEmpty()) add(PanelOption("Only the ${playable.size} that play here", DownloadFormat.size(playable.sumOf { it.meta.partSize ?: 0L })) to playable)
                    add(PanelOption("Cancel") to emptyList())
                }
                host.showOptions("${blocked.size} of ${items.size} files may not play offline on this device", rows.map { it.first }) { i ->
                    rows.getOrNull(i)?.second?.takeIf { it.isNotEmpty() }?.let { queue(server, it) }
                }
            }

            items.size > 1 -> host.showOptions(
                "Download ${what ?: "these"}?",
                listOf(PanelOption("Download ${DownloadFormat.count(items.size, "episode")}", size), PanelOption("Cancel"))
            ) { if (it == 0) queue(server, items) }

            else -> queue(server, items)
        }
    }

    /** Why this device may not play [meta]'s file (as direct play would judge it), or null. */
    private fun blocker(meta: PlexPlaybackMeta): String? {
        val audio = meta.streams.filter { it.streamType == PlexStream.AUDIO }
        val pick = audio.firstOrNull { it.selected } ?: audio.firstOrNull { it.isDefault } ?: audio.firstOrNull()
        return DirectPlay.blocker(activity, meta, pick, null, host.prefs.audioPassthrough, hdr = true)
    }

    private fun queue(server: PlexServer, items: List<Fetched>) {
        scope.launch {
            var started = 0
            for (f in items) {
                val record = try {
                    withContext(Dispatchers.IO) { saveRecord(server, f) }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Log.w(TAG, "Couldn't prepare download ${f.meta.ratingKey}", t)
                    null
                } ?: continue
                engine.start(record)
                started++
            }
            engine.notifyChanged()
            if (started > 0) onQueued()
            host.showMessage(
                when {
                    started == 0 -> "Couldn't start the download"
                    items.size == 1 -> "Downloading ${items[0].meta.title}"
                    else -> "${DownloadFormat.count(started, "download")} queued"
                }
            )
        }
    }

    /** Saves the record, the metadata and (best effort) the poster and text subtitles. Blocking. */
    private fun saveRecord(server: PlexServer, f: Fetched): DownloadRecord {
        val m = f.meta
        val id = DownloadUrls.idFor(server.clientIdentifier, m.ratingKey)
        val dir = engine.store.itemDir(id).apply { mkdirs() }
        File(dir, DownloadUrls.META_FILE).writeText(f.xml)
        var record = DownloadRecord(
            id = id,
            serverId = server.clientIdentifier,
            serverName = server.name,
            ratingKey = m.ratingKey,
            type = m.type,
            title = m.title,
            showTitle = m.grandparentTitle,
            showRatingKey = m.grandparentRatingKey,
            seasonRatingKey = m.parentRatingKey,
            seasonNumber = m.parentIndex,
            episodeNumber = m.index,
            year = m.year,
            durationMs = m.durationMs,
            partId = m.partId!!,
            partKey = m.partKey!!,
            sizeBytes = m.partSize ?: 0L,
            quality = DownloadFormat.qualitySummary(m.videoResolution, m.videoCodec, m.audioCodec, m.audioChannels, m.hdrFormat),
            addedAt = System.currentTimeMillis(),
            resumeMs = m.viewOffsetMs ?: 0L,
            watched = m.viewedBefore == true
        )
        record = saveExtras(server, record, m)
        engine.store.put(record)
        return record
    }

    /** Poster and srt/vtt subtitles into the item folder; whatever fails is simply left out. Blocking. */
    private fun saveExtras(server: PlexServer, record: DownloadRecord, m: PlexPlaybackMeta): DownloadRecord {
        val dir = engine.store.itemDir(record.id)
        var poster = record.poster
        if (poster == null) {
            val path = if (record.isEpisode) m.grandparentThumb ?: m.thumb else m.thumb
            val url = PlexThumbs.buildImageUrl(server.baseUrl, server.accessToken, path, POSTER_W, POSTER_H)
            if (url != null && fetchTo(url, null, File(dir, DownloadUrls.POSTER_FILE))) poster = DownloadUrls.POSTER_FILE
        }
        val subs = record.subtitles.toMutableList()
        for (s in m.streams) {
            if (s.streamType != PlexStream.SUBTITLE || subs.any { it.streamId == s.id }) continue
            val mime = PlaybackController.sidecarMimeType(s) ?: continue
            val ext = if (mime == MimeTypes.TEXT_VTT) "vtt" else "srt"
            val name = DownloadUrls.subtitleFileName(s.id, ext)
            val url = server.baseUrl.trimEnd('/') + s.key
            if (fetchTo(url, server.accessToken, File(File(dir, DownloadUrls.SUBS_DIR), name))) {
                subs += SubtitleFile(s.id, s.language, s.languageCode, s.codec, s.title, name)
            }
        }
        return record.copy(poster = poster, subtitles = subs)
    }

    /** GET [url] into [target] (the token, when given, as a header). Never logs the URL. */
    private fun fetchTo(url: String, token: String?, target: File): Boolean = try {
        val req = Request.Builder().url(url).apply { if (token != null) plexHeaders(token, clientId) }.build()
        PlexHttp.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return false
            target.parentFile?.mkdirs()
            val tmp = File(target.path + ".part")
            tmp.outputStream().use { out -> resp.body.byteStream().copyTo(out) }
            tmp.renameTo(target)
        }
    } catch (t: Throwable) {
        Log.w(TAG, "Couldn't save ${target.name} for a download: ${t.javaClass.simpleName}")
        false
    }

    /** A finished download without its poster or subtitles (the server was away when it was queued): try again. */
    private suspend fun completeExtras(r: DownloadRecord) {
        val server = DownloadServers.known(DownloadUrls.serverKey(r.serverId)) ?: return
        withContext(Dispatchers.IO) {
            val metaFile = File(engine.store.itemDir(r.id), DownloadUrls.META_FILE)
            val meta = runCatching { PlexPlaybackParser.parseXml(metaFile.readText(), r.ratingKey) }.getOrNull() ?: return@withContext
            val wantsSubs = meta.streams.any { it.streamType == PlexStream.SUBTITLE && PlaybackController.sidecarMimeType(it) != null }
            if (r.poster != null && (!wantsSubs || r.subtitles.isNotEmpty())) return@withContext
            val updated = saveExtras(server, r, meta)
            if (updated != r) engine.store.update(r.id) { it.copy(poster = updated.poster, subtitles = updated.subtitles) }
        }
        engine.notifyChanged()
    }

    private fun askNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < 33 || host.prefs.askedNotificationPermission) return
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        host.prefs.askedNotificationPermission = true
        runCatching { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    // =====================================================================================
    // One download's actions
    // =====================================================================================

    /** The side panel for one download: play, pause/resume, retry, delete. */
    fun showActions(id: String) {
        val e = engine.entry(id) ?: return
        val r = e.record
        val rows = ArrayList<Pair<PanelOption, () -> Unit>>()
        when (val s = e.status) {
            DownloadStatus.Done -> {
                val resume = r.resumeMs.takeIf { it > 30_000L && !r.watched }
                if (resume != null) {
                    rows += PanelOption("Resume from ${formatClock(resume)}", "Plays the downloaded copy") to { playDownload(id, resume) }
                    rows += PanelOption("Play from start") to { playDownload(id, 0L) }
                } else {
                    rows += PanelOption("Play", "Plays the downloaded copy") to { playDownload(id, 0L) }
                }
            }
            is DownloadStatus.Paused -> rows += PanelOption("Resume download", DownloadFormat.statusLine(s)) to { engine.resume(id) }
            is DownloadStatus.Failed -> rows += PanelOption("Retry", s.reason) to { engine.retry(id) }
            DownloadStatus.Queued, is DownloadStatus.Waiting, is DownloadStatus.Downloading ->
                rows += PanelOption("Pause download", DownloadFormat.statusLine(s)) to { engine.pause(id) }
            DownloadStatus.Removing -> Unit
        }
        rows += PanelOption("Delete download", "Frees ${DownloadFormat.size(e.onDiskBytes)}") to { confirmDelete(listOf(e), DownloadFormat.displayTitle(r)) }
        host.showOptions(DownloadFormat.displayTitle(r), rows.map { it.first }) { i -> rows.getOrNull(i)?.second?.invoke() }
    }

    /** Asks "Delete …? Frees X" in the side panel, then deletes. */
    fun confirmDelete(entries: List<DownloadEntry>, what: String, after: (() -> Unit)? = null) {
        if (entries.isEmpty()) {
            host.showMessage("Nothing to delete")
            return
        }
        val freed = DownloadFormat.size(DownloadSelection.bytesFreed(entries))
        host.showOptions(DownloadSelection.confirmTitle(what, entries), listOf(PanelOption("Delete"), PanelOption("Cancel"))) { i ->
            if (i != 0) return@showOptions
            engine.delete(entries.map { it.id })
            host.showMessage("Deleted · $freed freed")
            after?.invoke()
        }
    }

    fun confirmDeleteAll() {
        val all = engine.entries()
        if (all.isEmpty()) {
            host.showMessage("Nothing to delete")
            return
        }
        val freed = DownloadFormat.size(DownloadSelection.bytesFreed(all))
        host.showOptions(
            DownloadSelection.confirmTitle("all ${DownloadFormat.count(all.size, "download")}", all),
            listOf(PanelOption("Clear all downloads"), PanelOption("Cancel"))
        ) { i ->
            if (i != 0) return@showOptions
            engine.deleteAll()
            host.showMessage("All downloads deleted · $freed freed")
        }
    }

    private companion object {
        const val TAG = "PlexDownloads"
        val TYPES = setOf("movie", "episode")
        const val POSTER_W = 300
        const val POSTER_H = 450
    }
}
