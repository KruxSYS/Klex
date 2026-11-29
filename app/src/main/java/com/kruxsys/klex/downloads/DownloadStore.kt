package com.kruxsys.klex.downloads

import android.content.Context
import android.util.Log
import com.kruxsys.klex.AppPrefs
import java.io.File

/**
 * The download records: `items/<id>/record.json` under the downloads root, read once and kept in memory.
 * Writes go to a temporary file first and are renamed into place, so a crash never leaves half a record.
 * Thread-safe; file work is small (a few KB) and may run on any thread.
 */
class DownloadStore(val root: File) {
    private val records = LinkedHashMap<String, DownloadRecord>()

    init {
        load()
    }

    @Synchronized
    private fun load() {
        val items = File(root, DownloadUrls.ITEMS_DIR).listFiles() ?: return
        for (dir in items) {
            val file = File(dir, DownloadUrls.RECORD_FILE)
            if (!file.isFile) continue
            val r = runCatching { DownloadRecord.fromJsonText(file.readText()) }.getOrNull()
            if (r == null || r.id != dir.name) {
                Log.w(TAG, "Unreadable download record in ${dir.name}")
                continue
            }
            records[r.id] = r
        }
    }

    @Synchronized
    fun all(): List<DownloadRecord> = records.values.toList()

    @Synchronized
    fun get(id: String): DownloadRecord? = records[id]

    fun itemDir(id: String): File = DownloadUrls.itemDir(root, id)

    @Synchronized
    fun put(record: DownloadRecord) {
        val dir = itemDir(record.id).apply { mkdirs() }
        val tmp = File(dir, DownloadUrls.RECORD_FILE + ".tmp")
        tmp.writeText(record.toJson().toString())
        val target = File(dir, DownloadUrls.RECORD_FILE)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) throw IllegalStateException("Couldn't save the download record")
        }
        records[record.id] = record
    }

    /** Changes a record (saved at once); null when there is none. */
    @Synchronized
    fun update(id: String, change: (DownloadRecord) -> DownloadRecord): DownloadRecord? {
        val old = records[id] ?: return null
        val new = change(old)
        if (new != old) runCatching { put(new) }.onFailure { Log.w(TAG, "Couldn't update $id", it) }
        return new
    }

    /** Forgets a record and deletes its folder (metadata, poster, subtitles; the media is Media3's). */
    @Synchronized
    fun delete(id: String) {
        records.remove(id)
        itemDir(id).deleteRecursively()
    }

    /** Bytes of the records' folders (posters, subtitles, metadata). */
    fun extrasBytes(): Long = File(root, DownloadUrls.ITEMS_DIR).walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    companion object {
        private const val TAG = "PlexDownloads"

        /** Whether this device holds any download, without starting the download engine (for the offline start). */
        fun hasAny(context: Context): Boolean {
            val root = AppPrefs(context).downloadRoot ?: return false
            val items = File(root, DownloadUrls.ITEMS_DIR).listFiles() ?: return false
            return items.any { File(it, DownloadUrls.RECORD_FILE).isFile }
        }
    }
}
