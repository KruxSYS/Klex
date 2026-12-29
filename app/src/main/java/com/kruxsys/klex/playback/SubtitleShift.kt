package com.kruxsys.klex.playback

import android.content.Context
import com.kruxsys.klex.PlexHttp
import okhttp3.Request
import java.io.File
import java.util.Locale

/**
 * Subtitle sync for subtitle files shown beside the video (srt / vtt): a copy of the file with every
 * cue moved by the offset, which the player loads instead of the original. Subtitles inside the file
 * or burned in by Plex can't be moved this way.
 */
object SubtitleShift {
    /** Positive = subtitles later. */
    val STEPS_MS = listOf(-5000, -3000, -2000, -1500, -1000, -500, -250, 0, 250, 500, 1000, 1500, 2000, 3000, 5000)

    fun label(ms: Int): String = when {
        ms == 0 -> "Off"
        ms > 0 -> String.format(Locale.ROOT, "+%.2g s", ms / 1000.0)
        else -> String.format(Locale.ROOT, "−%.2g s", -ms / 1000.0)
    }

    // SRT 00:01:02,345 and VTT [00:]01:02.345, only on cue timing lines ("-->").
    private val TIME = Regex("""(?:(\d{1,3}):)?(\d{2}):(\d{2})([.,])(\d{3})""")

    /**
     * Download [url] (or read a `file://` one) and write a copy shifted by [offsetMs] into the cache (reused while it's there).
     * Blocking; call on IO.
     */
    fun shiftedFile(context: Context, url: String, name: String, extension: String, offsetMs: Int): File {
        val dir = File(context.cacheDir, "subtitles").apply { mkdirs() }
        val target = File(dir, "${name}_$offsetMs.$extension")
        if (target.exists()) {
            target.setLastModified(System.currentTimeMillis())
            return target
        }
        // A downloaded subtitle is a local file; otherwise it comes from the server.
        val bytes = if (url.startsWith("file:")) File(java.net.URI(url)).readBytes()
        else PlexHttp.client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body.bytes()
        }
        val tmp = File(dir, target.name + ".part")
        tmp.writeBytes(shiftBytes(bytes, offsetMs, extension == "vtt"))
        if (!tmp.renameTo(target)) throw IllegalStateException("couldn't save")
        prune(dir, keep = target)
        return target
    }

    /** Keep the most recently used shifted files; this folder used to grow by one per title and offset. */
    private fun prune(dir: File, keep: File) {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        files.drop(KEEP_FILES).filter { it != keep && !it.name.endsWith(".part") }.forEach { it.delete() }
    }

    private const val KEEP_FILES = 40

    /** [shiftText] on a whole file, whatever its encoding. */
    fun shiftBytes(bytes: ByteArray, offsetMs: Int, vtt: Boolean): ByteArray {
        val utf16 = bytes.size >= 2 && ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) || (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
        // ✅ Two bytes a character: read as one, no time was found and every line end tore a cue apart. The copy is UTF-8.
        if (utf16) return shiftText(String(bytes, Charsets.UTF_16), offsetMs, vtt).toByteArray(Charsets.UTF_8)
        // Latin-1 maps every byte to one char and back, so the text keeps whatever encoding it had.
        return shiftText(String(bytes, Charsets.ISO_8859_1), offsetMs, vtt).toByteArray(Charsets.ISO_8859_1)
    }

    /** Every cue timing line ("-->") of an srt/vtt [text] moved by [offsetMs]; other lines unchanged. */
    fun shiftText(text: String, offsetMs: Int, vtt: Boolean): String =
        text.lineSequence().joinToString("\n") { line ->
            if ("-->" !in line) line else TIME.replace(line) { m -> format(parse(m) + offsetMs, m, vtt) }
        }

    private fun parse(m: MatchResult): Long {
        val (h, min, s, _, ms) = m.destructured
        return (((h.toLongOrNull() ?: 0L) * 60 + min.toLong()) * 60 + s.toLong()) * 1000 + ms.toLong()
    }

    /** A cue can't start before 0, so the first lines of an earlier shift pile up at the start. */
    private fun format(totalMs: Long, m: MatchResult, vtt: Boolean): String {
        val t = totalMs.coerceAtLeast(0L)
        val h = t / 3_600_000
        val min = t / 60_000 % 60
        val s = t / 1000 % 60
        val ms = t % 1000
        val sep = m.groupValues[4]
        // VTT may leave the hours out; SRT always has them.
        // ✅ Locale.ROOT: with the device locale, Arabic or Persian digits went into the file and the
        // player could no longer read a single cue.
        return if (vtt && m.groupValues[1].isEmpty() && h == 0L) String.format(Locale.ROOT, "%02d:%02d%s%03d", min, s, sep, ms)
        else String.format(Locale.ROOT, "%02d:%02d:%02d%s%03d", h, min, s, sep, ms)
    }
}
