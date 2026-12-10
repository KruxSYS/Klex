package com.kruxsys.klex.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DebugOverridesTest {

    @Test
    fun onlyDebugBuildsHonourTheSwitches() {
        assertFalse(DebugOverrides.active(isDebugBuild = false, flag = true))
        assertFalse(DebugOverrides.active(isDebugBuild = true, flag = false))
        assertTrue(DebugOverrides.active(isDebugBuild = true, flag = true))
    }

    @Test
    fun everyReadIsGatedOnBuildConfigDebug() {
        // The switches are read in one place only, and that read is behind BuildConfig.DEBUG (a release constant false).
        val src = File("src/main/java/com/kruxsys/klex/playback/PlaybackController.kt").readText()
        val reads = Regex("""getBoolean\(key""").findAll(src).count()
        assertTrue("one read of the debug switches", reads == 1)
        assertTrue(src.contains("if (!BuildConfig.DEBUG) return false"))
        // Every call site is behind the compile-time constant too, so a release build never calls it.
        val calls = Regex("""debugOverride\(DebugOverrides\.""").findAll(src).map { m -> src.substring(maxOf(0, m.range.first - 40), m.range.first) }.toList()
        assertTrue("call sites: $calls", calls.size == 2 && calls.all { it.contains("BuildConfig.DEBUG &&") })
        val others = File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { it.name != "DebugOverrides.kt" && it.name != "PlaybackController.kt" }
            .filter { it.readText().contains("debugForceTrueHdPassthrough") || it.readText().contains("debugBreakDashStart") }
            .toList()
        assertTrue("debug keys used elsewhere: $others", others.isEmpty())
    }
}
