package com.example.plexsync.playback

import android.content.Context
import com.example.plexsync.PlexHttp
import okhttp3.Request
import java.io.File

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
        ms > 0 -> "+%.2g s".format(ms / 1000.0)
        else -> "−%.2g s".format(-ms / 1000.0)
    }

    // SRT 00:01:02,345 and VTT [00:]01:02.345, only on cue timing lines ("-->").
    private val TIME = Regex("""(?:(\d{1,3}):)?(\d{2}):(\d{2})([.,])(\d{3})""")

    /**
     * Download [url] and write a copy shifted by [offsetMs] into the cache (reused while it's there).
     * Blocking; call on IO.
     */
    fun shiftedFile(context: Context, url: String, name: String, extension: String, offsetMs: Int): File {
        val dir = File(context.cacheDir, "subtitles").apply { mkdirs() }
        val target = File(dir, "${name}_$offsetMs.$extension")
        if (target.exists()) return target
        val bytes = PlexHttp.client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body.bytes()
        }
        // Latin-1 maps every byte to one char and back, so the text keeps whatever encoding it had.
        val text = String(bytes, Charsets.ISO_8859_1)
        val shifted = text.lineSequence().joinToString("\n") { line ->
            if ("-->" !in line) line else TIME.replace(line) { m -> format(parse(m) + offsetMs, m, extension == "vtt") }
        }
        val tmp = File(dir, target.name + ".part")
        tmp.writeBytes(shifted.toByteArray(Charsets.ISO_8859_1))
        if (!tmp.renameTo(target)) throw IllegalStateException("couldn't save")
        return target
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
        return if (vtt && m.groupValues[1].isEmpty() && h == 0L) "%02d:%02d%s%03d".format(min, s, sep, ms)
        else "%02d:%02d:%02d%s%03d".format(h, min, s, sep, ms)
    }
}
