package com.jarves.mh.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TarExtractionSafetyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun fileEntryReplacingSymlinkDoesNotWriteOutside() {
        val root = temp.newFolder("rootfs")
        val outside = temp.newFile("outside.txt").apply { writeText("original") }
        val target = File(root, "x")
        Files.createSymbolicLink(target.toPath(), outside.toPath())
        // Simulate the extractor writing a regular file entry over the symlink.
        prepareArchiveTarget(safeArchiveChild(root, "x")).writeText("payload")
        assertEquals("original", outside.readText())
        assertEquals("payload", target.readText())
        assertFalse(Files.isSymbolicLink(target.toPath()))
    }

    @Test
    fun parentSymlinkEscapeIsRejected() {
        val root = temp.newFolder("rootfs")
        val outsideDir = temp.newFolder("outside")
        Files.createSymbolicLink(File(root, "a").toPath(), outsideDir.toPath())
        try {
            safeArchiveChild(root, "a/evil.txt")
            fail("expected escape to be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun dotDotEscapeIsRejected() {
        val root = temp.newFolder("rootfs")
        try {
            safeArchiveChild(root, "../evil.txt")
            fail("expected escape to be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun hardLinkSourceSymlinkOutsideIsNotResolved() {
        val root = temp.newFolder("rootfs")
        val outside = temp.newFile("secret.txt").apply { writeText("secret") }
        val link = File(root, "link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        // Absolute guest-style target that maps outside the rootfs content:
        // /secret.txt does not exist inside root, so resolution must not
        // fall back to the host file.
        assertNull(resolveArchiveLinkTarget(root, link)?.takeIf { it.exists() })
    }

    @Test
    fun hardLinkSourceSymlinkInsideRootfsResolves() {
        val root = temp.newFolder("rootfs")
        val real = File(root, "usr/lib/libfoo.so").apply {
            parentFile.mkdirs()
            writeText("lib")
        }
        val link = File(root, "usr/lib/libfoo.so.1")
        Files.createSymbolicLink(link.toPath(), File("/usr/lib/libfoo.so").toPath())
        val resolved = resolveArchiveLinkTarget(root, link)
        assertTrue(resolved != null && resolved.isFile)
        assertEquals("lib", resolved!!.readText())
        assertEquals(real.canonicalFile, resolved.canonicalFile)
    }
}
