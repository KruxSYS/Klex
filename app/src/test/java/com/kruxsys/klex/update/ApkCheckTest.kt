package com.kruxsys.klex.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ApkCheckTest {

    private val release = "a".repeat(64)
    private val debug = "b".repeat(64)

    @Test
    fun sha256KnownVectors() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ApkCheck.sha256Hex(ByteArrayInputStream(ByteArray(0)))
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ApkCheck.sha256Hex(ByteArrayInputStream("abc".toByteArray()))
        )
        // Longer than the read buffer.
        val big = ByteArray(200_000) { (it % 251).toByte() }
        assertEquals(ApkCheck.sha256Hex(big), ApkCheck.sha256Hex(ByteArrayInputStream(big)))
    }

    @Test
    fun hashComparison() {
        val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertTrue(ApkCheck.hashMatches(abc.uppercase(), abc))
        assertFalse(ApkCheck.hashMatches(abc.replace('a', 'c'), abc))
        assertFalse(ApkCheck.hashMatches(null, abc))
    }

    @Test
    fun size() {
        assertTrue(ApkCheck.sizeMatches(null, 5))
        assertTrue(ApkCheck.sizeMatches(5, 5))
        assertFalse(ApkCheck.sizeMatches(5, 4))
    }

    @Test
    fun archive() {
        assertNull(ApkCheck.archiveProblem("com.kruxsys.klex", 14, "com.kruxsys.klex", 13))
        assertEquals(ApkProblem.NOT_AN_APK, ApkCheck.archiveProblem(null, null, "com.kruxsys.klex", 13))
        assertEquals(ApkProblem.WRONG_PACKAGE, ApkCheck.archiveProblem("com.example.other", 14, "com.kruxsys.klex", 13))
        // The .shots test build is another package.
        assertEquals(ApkProblem.WRONG_PACKAGE, ApkCheck.archiveProblem("com.kruxsys.klex", 14, "com.kruxsys.klex.shots", 13))
        assertEquals(ApkProblem.NOT_NEWER, ApkCheck.archiveProblem("com.kruxsys.klex", 13, "com.kruxsys.klex", 13))
    }

    @Test
    fun signers() {
        assertTrue(ApkCheck.signersMatch(listOf(release.uppercase()), listOf(release)))
        assertFalse(ApkCheck.signersMatch(listOf(debug), listOf(release)))
        assertFalse(ApkCheck.signersMatch(emptyList(), emptyList()))
        assertFalse(ApkCheck.signersMatch(listOf(release, debug), listOf(release)))
    }

    private fun verify(
        size: Long = 100, sha: String = release, pkg: String? = "com.kruxsys.klex", code: Long? = 14, signers: List<String> = listOf(release)
    ) = ApkCheck.verify(100, size, release, sha, pkg, code, "com.kruxsys.klex", 13, signers, listOf(release))

    @Test
    fun verifyOrder() {
        assertNull(verify())
        assertEquals(ApkProblem.SIZE, verify(size = 99, sha = debug))
        assertEquals(ApkProblem.HASH, verify(sha = debug))
        assertEquals(ApkProblem.NOT_AN_APK, verify(pkg = null))
        assertEquals(ApkProblem.NOT_NEWER, verify(code = 12, signers = listOf(debug)))
        assertEquals(ApkProblem.SIGNATURE, verify(signers = listOf(debug)))
    }
}
