package com.kruxsys.klex.update

import java.io.InputStream
import java.security.MessageDigest

/** Why a downloaded APK was refused. The Android side words each one from string resources. */
enum class ApkProblem {
    /** Not the size the feed announced (truncated or a different file). */
    SIZE,
    /** SHA-256 differs from the feed's. */
    HASH,
    /** Android can't read it as an app. */
    NOT_AN_APK,
    /** Some other app's package. */
    WRONG_PACKAGE,
    /** Not newer than the installed build. */
    NOT_NEWER,
    /** Signed with another key than the installed app (e.g. a debug build vs a release one). */
    SIGNATURE
}

/** The checks a downloaded APK must pass before it goes to the installer. Pure. */
object ApkCheck {

    fun sizeMatches(expected: Long?, actual: Long): Boolean = expected == null || expected == actual

    fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
        return hex(digest.digest())
    }

    fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun hashMatches(expected: String?, actual: String): Boolean =
        expected != null && expected.equals(actual, ignoreCase = true)

    /** The archive's package and versionCode against ours ([expectedPackage], [installedCode]). */
    fun archiveProblem(packageName: String?, versionCode: Long?, expectedPackage: String, installedCode: Long): ApkProblem? = when {
        packageName == null || versionCode == null -> ApkProblem.NOT_AN_APK
        packageName != expectedPackage -> ApkProblem.WRONG_PACKAGE
        versionCode <= installedCode -> ApkProblem.NOT_NEWER
        else -> null
    }

    /**
     * Signers as SHA-256 digests of their certificates: the update must be signed by exactly the
     * installed app's set. An empty set (unsigned, or unreadable) never matches.
     */
    fun signersMatch(archive: Collection<String>, installed: Collection<String>): Boolean {
        val a = archive.map { it.lowercase() }.toSet()
        return a.isNotEmpty() && a == installed.map { it.lowercase() }.toSet()
    }

    /**
     * Every check in order; the first failure wins. Size and hash come first, so a corrupted download is
     * named as such before Android is asked to parse it.
     */
    fun verify(
        expectedSize: Long?, actualSize: Long,
        expectedSha: String?, actualSha: String,
        packageName: String?, versionCode: Long?, expectedPackage: String, installedCode: Long,
        archiveSigners: Collection<String>, installedSigners: Collection<String>
    ): ApkProblem? = when {
        !sizeMatches(expectedSize, actualSize) -> ApkProblem.SIZE
        !hashMatches(expectedSha, actualSha) -> ApkProblem.HASH
        else -> archiveProblem(packageName, versionCode, expectedPackage, installedCode)
            ?: if (!signersMatch(archiveSigners, installedSigners)) ApkProblem.SIGNATURE else null
    }

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    private const val HEX = "0123456789abcdef"
}
