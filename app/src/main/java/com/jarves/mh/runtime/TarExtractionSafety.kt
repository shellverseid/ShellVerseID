package com.jarves.mh.runtime

import java.io.File
import java.nio.file.Files

/**
 * Path safety for archive extraction into the runtime rootfs.
 *
 * Checking only the canonical parent is not enough: an archive can first
 * create a symlink entry `x -> /outside/file` and then a regular file entry
 * `x`, and opening `x` for writing would follow the symlink and write
 * outside the destination. [prepareArchiveTarget] removes a symlink at the
 * target itself before anything writes through it, and
 * [resolveArchiveLinkTarget] keeps hard-link reads inside the destination
 * even when the link target is a symlink.
 */
internal fun safeArchiveChild(root: File, relative: String): File {
    require(relative.isNotBlank() && !relative.startsWith('/')) { "Unsafe archive path" }
    val file = File(root, relative)
    val rootPath = root.canonicalFile.toPath()
    val parentPath = (file.parentFile ?: root).canonicalFile.toPath()
    require(parentPath.startsWith(rootPath)) { "Archive path escapes runtime" }
    return file
}

/** Deletes a symlink sitting at [target] so writing to it cannot follow it outside. */
internal fun prepareArchiveTarget(target: File): File {
    if (Files.isSymbolicLink(target.toPath())) {
        Files.delete(target.toPath())
    }
    return target
}

/**
 * Resolves a hard-link source inside [root], following symlinks manually so
 * absolute guest paths (e.g. `/usr/lib/libfoo.so`) map back into the rootfs
 * instead of the host filesystem. Returns null when the chain escapes the
 * destination or loops.
 */
internal fun resolveArchiveLinkTarget(root: File, linkTarget: File): File? {
    val rootPath = root.canonicalFile.toPath()
    var current = linkTarget
    repeat(16) {
        if (!Files.isSymbolicLink(current.toPath())) {
            return current.takeIf { it.canonicalFile.toPath().startsWith(rootPath) }
        }
        val pointed = Files.readSymbolicLink(current.toPath())
        current = if (pointed.isAbsolute) {
            File(root, pointed.toString().trimStart('/'))
        } else {
            File(current.parentFile ?: root, pointed.toString())
        }
        val parentPath = (current.parentFile ?: root).canonicalFile.toPath()
        if (!parentPath.startsWith(rootPath)) return null
    }
    return null
}
