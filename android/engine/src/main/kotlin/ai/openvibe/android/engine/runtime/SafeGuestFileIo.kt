// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.runtime

import ai.openvibe.android.core.io.AtomicFilePersistence
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Security helpers for host-side writes/reads inside guest-writable directories
 * (e.g. `/root/.gitconfig` and `/run/openvibe-config/.openchamber-ui-password`).
 *
 * - Prevents `.gitconfig` INI injection via strict path/host/control-char validation.
 * - Prevents symlink-read and post-rename `chmod(path)` TOCTOU races using `O_NOFOLLOW`
 *   and `Os.fchmod(fd, mode)` prior to atomic rename.
 */
internal object SafeGuestFileIo {
    private val GIT_PROXY_HOST_REGEX = Regex("^([A-Za-z0-9][A-Za-z0-9.-]*)(?::([0-9]{1,5}))?$")

    fun isValidGitSafeDirectory(raw: String): Boolean {
        if (raw.isEmpty()) return false
        if (raw.any { it.code < 0x20 || it.code == 0x7F }) return false
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith('/')) return false
        if (trimmed.any { it == '*' || it == '[' || it == ']' || it == ';' || it == '#' || it == '\\' || it == '"' || it == '\'' }) {
            return false
        }
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." }) return false
        return true
    }

    fun isValidGitProxyHost(rawHost: String): Boolean {
        if (rawHost.isEmpty() || rawHost.length > 255) return false
        if (rawHost.any { it.code < 0x20 || it.code == 0x7F }) return false
        val match = GIT_PROXY_HOST_REGEX.matchEntire(rawHost) ?: return false
        val hostPart = match.groupValues[1]
        if (hostPart.endsWith('.') || hostPart.endsWith('-') || hostPart.contains("..")) return false
        val portPart = match.groupValues[2]
        if (portPart.isNotEmpty()) {
            val port = portPart.toIntOrNull() ?: return false
            if (port !in 1..65535) return false
        }
        return true
    }

    private const val DEFAULT_MAX_READ_BYTES = 256L * 1024L

    private fun isUnmockedAndroidStub(t: Throwable): Boolean {
        if (t is UnsupportedOperationException || t is UnsatisfiedLinkError) return true
        return t is RuntimeException && (t.message?.contains("not mocked", ignoreCase = true) == true)
    }

    private fun hasDisallowedGitUserChar(s: String): Boolean =
        s.any {
            it.code < 0x20 || it.code == 0x7F ||
                it == '[' || it == ']' || it == '\\' || it == '"' || it == ';' || it == '#'
        }

    fun sanitizeGitUserField(raw: String?, fallback: String): String {
        val cleanedFallback = if (hasDisallowedGitUserChar(fallback)) {
            "OpenVibe"
        } else {
            fallback.trim().ifEmpty { "OpenVibe" }
        }
        if (raw == null) return cleanedFallback
        if (hasDisallowedGitUserChar(raw)) {
            return cleanedFallback
        }
        val cleaned = raw.trim()
        return cleaned.ifEmpty { cleanedFallback }
    }

    fun isSymbolicLink(file: File): Boolean =
        Files.isSymbolicLink(file.toPath())

    fun hasAncestorSymlink(file: File, stopAtRoot: File? = null): Boolean {
        val parent = file.parentFile?.toPath()?.toAbsolutePath()?.normalize() ?: return false
        if (stopAtRoot == null) {
            return Files.isSymbolicLink(parent)
        }
        val normalizedRoot = stopAtRoot.toPath().toAbsolutePath().normalize()
        // Only walk upward when stopAtRoot is actually an ancestor of parent (or equal to it),
        // avoiding false positives on OS-managed symlinks like /data/user/0 -> /data/data.
        if (!parent.startsWith(normalizedRoot)) {
            return Files.isSymbolicLink(parent)
        }
        var current: java.nio.file.Path? = parent
        while (current != null) {
            if (Files.isSymbolicLink(current)) {
                return true
            }
            if (current == normalizedRoot) {
                break
            }
            current = current.parent
        }
        return false
    }

    fun readRegularFileLinesNoFollow(
        file: File,
        maxBytes: Long = DEFAULT_MAX_READ_BYTES,
        stopAtRoot: File? = null,
    ): List<String>? {
        val parent = file.parentFile ?: return null
        if (hasAncestorSymlink(file, stopAtRoot) || isSymbolicLink(parent) || isSymbolicLink(file)) {
            return null
        }
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return null
        }
        var fd: FileDescriptor? = null
        var ownedByStream = false
        try {
            fd = try {
                Os.open(
                    file.absolutePath,
                    OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK,
                    0,
                )
            } catch (err: ErrnoException) {
                if (err.errno == OsConstants.ELOOP || err.errno == OsConstants.ENOENT) {
                    return null
                }
                throw err
            } catch (t: Throwable) {
                if (isUnmockedAndroidStub(t)) null else throw t
            }
            if (fd != null && fd.valid()) {
                val stat = try {
                    Os.fstat(fd)
                } catch (err: ErrnoException) {
                    return null
                } catch (t: Throwable) {
                    if (isUnmockedAndroidStub(t)) null else return null
                }
                // Guard against stubbed StructStat(st_mode = 0) under Robolectric/host JVM.
                if (stat != null && stat.st_mode != 0 && !OsConstants.S_ISREG(stat.st_mode)) {
                    return null
                }
                if (stat != null && stat.st_size > maxBytes) {
                    return null
                }
                ownedByStream = true
                return FileInputStream(fd).use { input -> readUtf8LinesBounded(input, maxBytes) }
            }
            // JVM / Robolectric fallback where android.system.Os.open is a stub.
            if (hasAncestorSymlink(file, stopAtRoot) || isSymbolicLink(parent) || isSymbolicLink(file) ||
                !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) {
                return null
            }
            if (Files.size(file.toPath()) > maxBytes) {
                return null
            }
            return Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                readUtf8LinesBounded(input, maxBytes)
            }
        } finally {
            if (fd != null && fd.valid() && !ownedByStream) {
                runCatching { Os.close(fd) }
            }
        }
    }

    private fun readUtf8LinesBounded(input: java.io.InputStream, maxBytes: Long): List<String>? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name()).lineSequence().toList()
    }

    fun writeRegularFileAtomicNoFollow(
        target: File,
        bytes: ByteArray,
        mode: Int,
        stopAtRoot: File? = null,
    ) {
        val parent = target.parentFile ?: throw IOException("Target has no parent directory: $target")
        if (hasAncestorSymlink(target, stopAtRoot) || isSymbolicLink(parent)) {
            throw SecurityException("Refusing to write inside symlinked directory: ${parent.path}")
        }
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("Failed to create parent directory: $parent")
        }
        if (hasAncestorSymlink(target, stopAtRoot) || isSymbolicLink(parent)) {
            throw SecurityException("Refusing to write inside symlinked directory: ${parent.path}")
        }
        if (isSymbolicLink(target)) {
            throw SecurityException("Refusing to write through symlink: ${target.path}")
        }
        if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            throw SecurityException("Refusing to overwrite non-regular file: ${target.path}")
        }

        val tempFile = File(parent, "${target.name}.openvibe-tmp-${UUID.randomUUID()}")
        try {
            var fd: FileDescriptor? = null
            var ownedByStream = false
            try {
                fd = try {
                    Os.open(
                        tempFile.absolutePath,
                        OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
                        mode,
                    )
                } catch (err: ErrnoException) {
                    if (err.errno == OsConstants.ELOOP) {
                        throw SecurityException("Refusing to open symlink temp file: ${tempFile.path}")
                    }
                    throw err
                } catch (t: Throwable) {
                    if (isUnmockedAndroidStub(t)) null else throw t
                }

                if (fd != null && fd.valid()) {
                    ownedByStream = true
                    FileOutputStream(fd).use { fos ->
                        fos.write(bytes)
                        fos.flush()
                        runCatching { Os.fchmod(fos.fd, mode) }
                        fos.fd.sync()
                    }
                } else {
                    // JVM / Robolectric fallback where android.system.Os.open is a stub.
                    Files.newOutputStream(
                        tempFile.toPath(),
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE,
                    ).use { out ->
                        out.write(bytes)
                        out.flush()
                        if (out is FileOutputStream) {
                            runCatching { out.fd.sync() }
                        }
                    }
                }
            } finally {
                if (fd != null && fd.valid() && !ownedByStream) {
                    runCatching { Os.close(fd) }
                }
            }

            if (hasAncestorSymlink(target, stopAtRoot) || isSymbolicLink(parent) || isSymbolicLink(target)) {
                throw SecurityException("Refusing atomic rename onto symlink: ${target.path}")
            }

            var fallbackToFilesMove = false
            try {
                Os.rename(tempFile.absolutePath, target.absolutePath)
                // Robolectric shadows Os.rename as a no-op; detect by verifying temp file still exists.
                if (tempFile.exists()) {
                    fallbackToFilesMove = true
                }
            } catch (err: ErrnoException) {
                throw err
            } catch (t: Throwable) {
                if (isUnmockedAndroidStub(t)) {
                    fallbackToFilesMove = true
                } else {
                    throw t
                }
            }
            if (fallbackToFilesMove) {
                Files.move(
                    tempFile.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            }
            AtomicFilePersistence.fsyncDirectory(parent)
        } catch (t: Throwable) {
            runCatching { if (tempFile.exists()) tempFile.delete() }
            throw t
        }
    }
}
