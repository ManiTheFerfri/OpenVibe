// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.io

import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Crash-durable atomic persistence enforcing Invariant 4 and Section 13.1 Level 5:
 * 1. Write sibling `<name>.openvibe-tmp-<uuid>` + `FileDescriptor.sync()` on [AtomicIoPool] outside leaf locks.
 * 2. Acquire per-path leaf lock only for `Os.rename(tmp, target)`.
 * 3. `Os.open(parentDir, O_RDONLY, 0)` -> `Os.fsync(dirFd)` -> `Os.close(dirFd)` outside leaf locks.
 */
object AtomicFilePersistence {
    private val atomicIoPool = Executors.newFixedThreadPool(4) { runnable ->
        Thread(runnable, "openvibe-atomic-io").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    val dispatcher: CoroutineDispatcher get() = atomicIoPool

    private val renameLockStripes = Array(64) { ReentrantLock() }

    private fun renameLockFor(target: File): ReentrantLock {
        val hash = target.canonicalPath.hashCode() and 0x7FFFFFFF
        return renameLockStripes[hash % renameLockStripes.size]
    }

    suspend fun writeUtf8(target: File, content: String) {
        writeBytes(target, content.toByteArray(Charsets.UTF_8))
    }

    suspend fun writeBytes(target: File, bytes: ByteArray) {
        writeStreaming(target) { out -> out.write(bytes) }
    }

    suspend fun writeStreaming(target: File, writer: (OutputStream) -> Unit) {
        withContext(atomicIoPool) {
            writeStreamingBlocking(target, writer)
        }
    }

    /** Blocking variant for synchronous contexts (e.g. initialization or non-suspending callers). */
    fun writeBytesBlocking(target: File, bytes: ByteArray) {
        writeStreamingBlocking(target) { out -> out.write(bytes) }
    }

    fun writeStreamingBlocking(target: File, writer: (OutputStream) -> Unit) {
        val parent = target.parentFile ?: throw IOException("Target has no parent directory: $target")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("Failed to create parent directory: $parent")
        }
        val tempFile = File(parent, "${target.name}.openvibe-tmp-${UUID.randomUUID()}")
        try {
            FileOutputStream(tempFile).use { fos ->
                writer(fos)
                fos.flush()
                fos.fd.sync()
            }
            // Rename inside per-path leaf lock (slow file sync already finished above).
            renameLockFor(target).withLock {
                atomicRename(tempFile, target)
            }
            fsyncDirectory(parent)
        } catch (t: Throwable) {
            runCatching { if (tempFile.exists()) tempFile.delete() }
            throw t
        }
    }

    fun readBytesOrNull(target: File): ByteArray? =
        if (target.isFile) target.readBytes() else null

    fun readUtf8OrNull(target: File): String? =
        if (target.isFile) target.readText(Charsets.UTF_8) else null

    private fun atomicRename(source: File, target: File) {
        try {
            Os.rename(source.absolutePath, target.absolutePath)
            // Under JVM unit tests (`isReturnDefaultValues = true`), Os.rename is a no-op stub.
            if (source.exists()) {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            }
        } catch (_: Throwable) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }
    }

    fun fsyncDirectory(parent: File) {
        try {
            val dirFd = Os.open(parent.absolutePath, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(dirFd)
            } finally {
                Os.close(dirFd)
            }
        } catch (_: UnsupportedOperationException) {
            // Host Windows JVM does not support POSIX directory fsync.
        } catch (_: Throwable) {
            // On Android/Linux filesystems where O_RDONLY directory fsync is unsupported (EINVAL), ignore safely.
        }
    }
}
