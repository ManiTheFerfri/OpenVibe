// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.bootstrap

import ai.openvibe.android.core.concurrency.LockLevel
import ai.openvibe.android.core.concurrency.LockOrderTracker
import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.engine.runtime.SafeGuestFileIo
import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import android.os.StatFs
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.github.luben.zstd.ZstdInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale

data class GitProxyRule(
    val allowedHost: String,
    val gitProxyPort: Int,
)

data class RootfsArchiveSource(
    val meta: RootfsPackageMeta,
    val totalCompressedBytes: Long,
    val openStream: () -> InputStream,
)

fun interface AvailableBytesProvider {
    fun availableBytes(path: File): Long
}

class AssetRootfsVerifyAndExtractor(
    private val context: Context,
    private val filesDir: File = context.filesDir,
    private val atomicIo: AtomicFilePersistence = AtomicFilePersistence,
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val availableBytesProvider: AvailableBytesProvider = AvailableBytesProvider { dir ->
        StatFs(dir.absolutePath).availableBytes
    },
    private val abiOverride: String? = null,
) {
    private val bootstrapMutex = Mutex()
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    val rootfsDir: File get() = File(filesDir, "rootfs")
    val stagingDir: File get() = File(filesDir, "rootfs_staging")
    val runtimeDir: File get() = File(filesDir, "runtime")
    val migrationJournalFile: File get() = File(File(filesDir, "migration"), "journal.json")
    val manifestFile: File get() = File(rootfsDir, MANIFEST_FILENAME)

    fun activeAbi(): String {
        abiOverride?.let { return it }
        for (candidate in Build.SUPPORTED_ABIS) {
            if (candidate == "arm64-v8a" || candidate == "x86_64") {
                return candidate
            }
        }
        return Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
    }

    fun readBundledMeta(): RootfsPackageMeta {
        val abi = activeAbi()
        val metaRaw = context.assets.open("runtime/rootfs-$abi.meta").bufferedReader().use { it.readText() }
        return json.decodeFromString(RootfsPackageMeta.serializer(), metaRaw)
    }

    suspend fun verifyOrExtractIfNeeded(
        archiveOverride: RootfsArchiveSource? = null,
        onProgress: (BootstrapProgress) -> Unit = {},
    ): Result<InstalledRootfsManifest> = withContext(Dispatchers.IO) {
        runCatching {
            LockOrderTracker.withOrderedLock(
                level = LockLevel.LEVEL_2_DAEMON_BOOTSTRAP,
                mutex = bootstrapMutex,
                label = "AssetRootfsVerifyAndExtractor",
            ) {
                verifyOrExtractLocked(archiveOverride, onProgress)
            }
        }
    }

    private fun verifyOrExtractLocked(
        archiveOverride: RootfsArchiveSource?,
        onProgress: (BootstrapProgress) -> Unit,
    ): InstalledRootfsManifest {
        // Step 1.3.0: Check migration journal FIRST so interrupted Phase 7 upgrades roll back/recover safely
        if (migrationJournalFile.exists()) {
            val rawJournal = runCatching { migrationJournalFile.readText() }.getOrDefault("")
            if (rawJournal.isNotBlank()) {
                val journalState = runCatching {
                    json.parseToJsonElement(rawJournal).jsonObject["state"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                if (journalState != "SMOKE_OK" && journalState != "COMPLETED") {
                    throw BootstrapFailureException(
                        BootstrapFailureReason.MIGRATION_JOURNAL_PRESENT,
                        "Interrupted upgrade journal (state=${journalState ?: "unparseable"}) found at ${migrationJournalFile.absolutePath}; reconcile before clean install.",
                    )
                }
            }
        }

        val source = archiveOverride ?: openBundledArchiveSource()
        val existingManifest = readExistingValidManifest(source.meta)
        if (existingManifest != null) {
            return existingManifest
        }

        runtimeDir.mkdirs()
        val lockFile = File(runtimeDir, "bootstrap.lock")
        FileChannel.open(
            lockFile.toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
        ).use { channel ->
            channel.lock().use {
                // Step 1.3.1: Purge any orphan staging dir and leftover backup dirs from interrupted swaps
                if (stagingDir.exists()) {
                    stagingDir.deleteRecursively()
                }
                sweepLeftoverOldTmpDirs()

                // Step 1.3.2: StatFs headroom gate before any staging write
                val requiredBytes = (source.meta.uncompressedBytes * OVERHEAD_MULTIPLIER).toLong() + MIN_HEADROOM_BYTES
                val availableBytes = availableBytesProvider.availableBytes(filesDir)
                if (availableBytes < requiredBytes) {
                    throw BootstrapFailureException(
                        reason = BootstrapFailureReason.INSUFFICIENT_STORAGE,
                        message = "Insufficient storage: need $requiredBytes bytes, only $availableBytes bytes free.",
                        missingBytes = requiredBytes - availableBytes,
                    )
                }

                stagingDir.mkdirs()

                val expectedShaBytes = hexToBytes(source.meta.compressedSha256Hex)
                val digest = MessageDigest.getInstance("SHA-256")
                val createdSymlinksInStaging = HashSet<Path>()
                val deferredDirModes = ArrayList<Pair<File, Int>>()
                var link2symlinkRequired = false
                var extractedEntries = 0
                var lastProgressMs = 0L

                val rawStream = source.openStream()
                val countingStream = CountingInputStream(BufferedInputStream(rawStream, BUFFER_SIZE_BYTES))
                val digestStream = DigestInputStream(countingStream, digest)

                try {
                    ZstdInputStream(digestStream).use { zstdIn ->
                        TarArchiveInputStream(zstdIn).use { tarIn ->
                            val canonicalStagingRoot = stagingDir.canonicalFile
                            val stagingPrefix = canonicalStagingRoot.path + File.separator
                            val copyBuf = ByteArray(BUFFER_SIZE_BYTES)

                            while (true) {
                                val entry = tarIn.nextEntry ?: break
                                val relTokens = sanitizeRelativePath(entry.name)
                                if (relTokens.isEmpty()) {
                                    continue
                                }

                                val relPath = Paths.get(relTokens.first(), *relTokens.drop(1).toTypedArray())
                                // Reject two-step symlink escape via any created ancestor symlink
                                var prefixPath: Path? = null
                                for (i in 0 until relTokens.size - 1) {
                                    prefixPath = if (prefixPath == null) Paths.get(relTokens[0]) else prefixPath.resolve(relTokens[i])
                                    if (prefixPath in createdSymlinksInStaging) {
                                        throw BootstrapFailureException(
                                            BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE,
                                            "Blocked tar write through symlink ancestor '$prefixPath' -> '${entry.name}'",
                                        )
                                    }
                                }

                                val target = File(stagingDir, relTokens.joinToString(File.separator))
                                val targetParent = target.parentFile ?: canonicalStagingRoot
                                if (!targetParent.exists()) {
                                    targetParent.mkdirs()
                                }
                                val parentCanonical = targetParent.canonicalFile
                                if (parentCanonical != canonicalStagingRoot && !parentCanonical.path.startsWith(stagingPrefix)) {
                                    throw BootstrapFailureException(
                                        BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE,
                                        "Tar entry parent escapes staging root: '${entry.name}' -> '${parentCanonical.path}'",
                                    )
                                }

                                val mode = entry.mode and 0xFFF
                                when {
                                    entry.isSymbolicLink -> {
                                        val linkTarget = validateSymlinkTarget(relTokens, entry.linkName)
                                        if (isSymlink(target)) {
                                            java.nio.file.Files.deleteIfExists(target.toPath())
                                        } else if (target.exists()) {
                                            if (target.isDirectory) {
                                                target.deleteRecursively()
                                            } else {
                                                java.nio.file.Files.deleteIfExists(target.toPath())
                                            }
                                        }
                                        Os.symlink(linkTarget, target.absolutePath)
                                        createdSymlinksInStaging.add(relPath)
                                    }

                                    entry.isLink -> {
                                        val hardTargetTokens = sanitizeRelativePath(entry.linkName)
                                        if (hardTargetTokens.isEmpty()) {
                                            throw BootstrapFailureException(
                                                BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE,
                                                "Invalid empty hardlink target for '${entry.name}'",
                                            )
                                        }
                                        var hardPrefix: Path? = null
                                        for (i in 0 until hardTargetTokens.size) {
                                            hardPrefix = if (hardPrefix == null) Paths.get(hardTargetTokens[0]) else hardPrefix.resolve(hardTargetTokens[i])
                                            if (hardPrefix in createdSymlinksInStaging) {
                                                throw BootstrapFailureException(
                                                    BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE,
                                                    "Blocked hardlink targeting symlink '$hardPrefix' -> '${entry.linkName}'",
                                                )
                                            }
                                        }
                                        val existingFile = File(stagingDir, hardTargetTokens.joinToString(File.separator))
                                        val existingCanonical = existingFile.canonicalFile
                                        if (!existingCanonical.path.startsWith(stagingPrefix)) {
                                            throw BootstrapFailureException(
                                                BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE,
                                                "Hardlink source escapes staging root: '${entry.linkName}'",
                                            )
                                        }
                                        if (target.exists() || isSymlink(target)) {
                                            target.delete()
                                        }
                                        try {
                                            Os.link(existingFile.absolutePath, target.absolutePath)
                                        } catch (err: ErrnoException) {
                                            if (err.errno == OsConstants.EPERM || err.errno == OsConstants.EACCES) {
                                                link2symlinkRequired = true
                                                val relativeLink = target.parentFile!!.toPath().relativize(existingFile.toPath()).toString()
                                                Os.symlink(relativeLink, target.absolutePath)
                                                createdSymlinksInStaging.add(relPath)
                                            } else {
                                                throw err
                                            }
                                        }
                                    }

                                    entry.isDirectory -> {
                                        if (!target.exists()) {
                                            target.mkdirs()
                                        }
                                        // Keep directories writable during extraction; enforce restrictive modes afterwards
                                        if (mode != 0 && (mode and 0x1C0) != 0x1C0) {
                                            deferredDirModes.add(target to mode)
                                        } else if (mode != 0) {
                                            safeChmod(target, mode)
                                        }
                                    }

                                    else -> {
                                        if (isSymlink(target)) {
                                            java.nio.file.Files.deleteIfExists(target.toPath())
                                        } else if (target.exists()) {
                                            if (target.isDirectory) {
                                                target.deleteRecursively()
                                            } else {
                                                java.nio.file.Files.deleteIfExists(target.toPath())
                                            }
                                        }
                                        FileOutputStream(target).use { out ->
                                            while (true) {
                                                val read = tarIn.read(copyBuf)
                                                if (read < 0) break
                                                out.write(copyBuf, 0, read)
                                            }
                                            out.flush()
                                            if ((mode and 0x49) != 0) {
                                                out.fd.sync()
                                            }
                                        }
                                        if (mode != 0) {
                                            safeChmod(target, mode)
                                        }
                                    }
                                }

                                extractedEntries++
                                val now = clock.elapsedRealtime()
                                if (now - lastProgressMs >= PROGRESS_INTERVAL_MS) {
                                    lastProgressMs = now
                                    onProgress(
                                        BootstrapProgress(
                                            compressedBytesRead = countingStream.bytesRead,
                                            totalCompressedBytes = source.totalCompressedBytes,
                                            extractedEntries = extractedEntries,
                                        ),
                                    )
                                }
                            }

                            // Drain remaining zstd frame trailer & compressed stream bytes BEFORE ZstdInputStream closes digestStream
                            val drain = ByteArray(8192)
                            while (zstdIn.read(drain) >= 0) {
                                // consume zstd frame trailer
                            }
                            while (digestStream.read(drain) >= 0) {
                                // consume any trailing compressed stream bytes
                            }
                        }
                    }
                } catch (e: BootstrapFailureException) {
                    stagingDir.deleteRecursively()
                    throw e
                } catch (e: Throwable) {
                    stagingDir.deleteRecursively()
                    throw BootstrapFailureException(
                        BootstrapFailureReason.IO_FAILURE,
                        "Rootfs archive extraction failed: ${e.message}",
                        cause = e,
                    )
                }

                // Step 1.3.4: Cryptographic Digest Gate BEFORE directory promotion
                val actualDigest = digest.digest()
                if (!MessageDigest.isEqual(expectedShaBytes, actualDigest)) {
                    stagingDir.deleteRecursively()
                    throw BootstrapFailureException(
                        BootstrapFailureReason.ARCHIVE_DIGEST_MISMATCH,
                        "Rootfs archive SHA-256 digest mismatch; aborted before commit.",
                    )
                }

                // Apply deferred restrictive directory modes from deepest path to shallowest
                for ((dir, mode) in deferredDirModes.sortedByDescending { it.first.path.length }) {
                    safeChmod(dir, mode)
                }

                // Step 1.3.5: Synthesize guest /etc & base .gitconfig inside staging, normalize symlinks
                synthesiseBaseGuestFiles(stagingDir)
                normalizeRuntimeSymlinks(stagingDir)

                val manifest = InstalledRootfsManifest(
                    rootfsSchemaVersion = source.meta.rootfsSchemaVersion,
                    abi = source.meta.abi,
                    opencodeBundledVersion = source.meta.opencodeBundledVersion,
                    nodeBundledVersion = source.meta.nodeBundledVersion,
                    compressedSha256Hex = source.meta.compressedSha256Hex.lowercase(Locale.US),
                    installedAtEpochMs = clock.currentTimeMillis(),
                    link2symlinkRequired = link2symlinkRequired,
                    extractedEntries = extractedEntries,
                    openchamberBundledVersion = source.meta.openchamberBundledVersion,
                )

                // Step 1.3.6: ENOTEMPTY-safe atomic directory swap
                atomicIo.writeBytesBlocking(
                    File(stagingDir, MANIFEST_FILENAME),
                    json.encodeToString(InstalledRootfsManifest.serializer(), manifest).toByteArray(Charsets.UTF_8),
                )

                val oldBackup = File(filesDir, "rootfs_old_tmp_${clock.elapsedRealtime()}")
                if (rootfsDir.exists()) {
                    if (oldBackup.exists()) oldBackup.deleteRecursively()
                    renameDirAtomic(rootfsDir, oldBackup)
                }
                renameDirAtomic(stagingDir, rootfsDir)
                atomicIo.fsyncDirectory(filesDir)
                if (oldBackup.exists()) {
                    oldBackup.deleteRecursively()
                }

                onProgress(
                    BootstrapProgress(
                        compressedBytesRead = source.totalCompressedBytes,
                        totalCompressedBytes = source.totalCompressedBytes,
                        extractedEntries = extractedEntries,
                    ),
                )
                return manifest
            }
        }
    }

    fun synthesiseBaseGuestFiles(
        rootDir: File,
        userName: String = "OpenVibe Developer",
        userEmail: String = "openvibe@localhost",
        activeProjectUuid: String? = null,
        gitProxyRules: List<GitProxyRule> = emptyList(),
        additionalSafeDirectories: List<String> = emptyList(),
    ) {
        val etcDir = File(rootDir, "etc").apply { mkdirs() }
        atomicIo.writeBytesBlocking(
            File(etcDir, "hosts"),
            "127.0.0.1 localhost openvibe-local\n::1 ip6-localhost\n".toByteArray(Charsets.UTF_8),
        )
        safeChmod(File(etcDir, "hosts"), 0x1A4)
        val resolvConf = File(etcDir, "resolv.conf")
        if (!resolvConf.exists()) {
            atomicIo.writeBytesBlocking(
                resolvConf,
                "nameserver 1.1.1.1\nnameserver 8.8.8.8\n".toByteArray(Charsets.UTF_8),
            )
            safeChmod(resolvConf, 0x1A4)
        }
        atomicIo.writeBytesBlocking(
            File(etcDir, "passwd"),
            "root:x:0:0:root:/root:/bin/bash\nopenvibe:x:1000:1000:OpenVibe:/home/openvibe:/bin/bash\n".toByteArray(Charsets.UTF_8),
        )
        safeChmod(File(etcDir, "passwd"), 0x1A4)
        atomicIo.writeBytesBlocking(
            File(etcDir, "group"),
            "root:x:0:\nopenvibe:x:1000:\n".toByteArray(Charsets.UTF_8),
        )
        safeChmod(File(etcDir, "group"), 0x1A4)
        val profileD = File(etcDir, "profile.d").apply { mkdirs() }
        val profileFile = File(profileD, "openvibe.sh")
        atomicIo.writeBytesBlocking(
            profileFile,
            ("""
            export LANG=C.UTF-8
            export LC_ALL=C.UTF-8
            export TERM=xterm-256color
            export COLORTERM=truecolor
            export HOME=/root
            export GIT_TERMINAL_PROMPT=0
            export PIP_ONLY_BINARY=:all:
            export PIP_BREAK_SYSTEM_PACKAGES=1
            export PATH=/opt/openvibe-shims/bin:/opt/opencode/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            """.trimIndent() + "\n").toByteArray(Charsets.UTF_8),
        )
        safeChmod(profileFile, 0x1ED)

        val rootHome = File(rootDir, "root")
        if (SafeGuestFileIo.isSymbolicLink(rootHome)) {
            throw SecurityException("Refusing to write .gitconfig inside symlinked directory: ${rootHome.path}")
        }
        rootHome.mkdirs()
        val gitConfigFile = File(rootHome, ".gitconfig")
        if (SafeGuestFileIo.isSymbolicLink(gitConfigFile)) {
            throw SecurityException("Refusing to write .gitconfig through symlink: ${gitConfigFile.path}")
        }
        val existingUser = parseExistingGitUserSection(gitConfigFile, rootHome)
        val resolvedName = SafeGuestFileIo.sanitizeGitUserField(existingUser.first, userName)
        val resolvedEmail = SafeGuestFileIo.sanitizeGitUserField(existingUser.second, userEmail)
        val gitConfigText = buildString {
            appendLine("[user]")
            appendLine("\tname = $resolvedName")
            appendLine("\temail = $resolvedEmail")
            appendLine("[init]")
            appendLine("\tdefaultBranch = main")
            appendLine("[core]")
            appendLine("\tautocrlf = input")
            appendLine("\tfileMode = false")
            appendLine("\tsymlinks = false")
            appendLine("\tcreateObject = rename")
            appendLine("[credential]")
            appendLine("\thelper = /opt/openvibe-shims/git-credential-openvibe")
            val safeDirs = linkedSetOf("/storage/emulated/0/OpenVibe/projects", "/root/projects-private")
            if (!activeProjectUuid.isNullOrBlank()) {
                val workspaceCandidate = "/workspace/$activeProjectUuid"
                if (SafeGuestFileIo.isValidGitSafeDirectory(workspaceCandidate)) {
                    safeDirs += workspaceCandidate
                }
            }
            for (dir in additionalSafeDirectories) {
                val trimmed = dir.trim()
                if (SafeGuestFileIo.isValidGitSafeDirectory(dir) && trimmed.isNotEmpty()) {
                    safeDirs += trimmed
                }
            }
            if (safeDirs.isNotEmpty()) {
                appendLine("[safe]")
                for (safeDir in safeDirs) {
                    appendLine("\tdirectory = $safeDir")
                }
            }
            for (rule in gitProxyRules) {
                if (rule.gitProxyPort in 1..65535 && SafeGuestFileIo.isValidGitProxyHost(rule.allowedHost)) {
                    appendLine("[url \"http://127.0.0.1:${rule.gitProxyPort}/https/${rule.allowedHost}/\"]")
                    appendLine("\tinsteadOf = https://${rule.allowedHost}/")
                }
            }
        }
        SafeGuestFileIo.writeRegularFileAtomicNoFollow(
            gitConfigFile,
            gitConfigText.toByteArray(Charsets.UTF_8),
            mode = 0x1A4,
            stopAtRoot = rootHome,
        )
    }

    private fun parseExistingGitUserSection(gitConfig: File, stopAtRoot: File): Pair<String?, String?> {
        val lines = runCatching { SafeGuestFileIo.readRegularFileLinesNoFollow(gitConfig, stopAtRoot = stopAtRoot) }.getOrNull()
            ?: return null to null
        var inUser = false
        var name: String? = null
        var email: String? = null
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.startsWith("[")) {
                inUser = line.equals("[user]", ignoreCase = true)
                continue
            }
            if (!inUser || !line.contains("=")) continue
            val (k, v) = line.split("=", limit = 2).map { it.trim() }
            when (k.lowercase(Locale.US)) {
                "name" -> if (v.isNotEmpty()) name = v
                "email" -> if (v.isNotEmpty()) email = v
            }
        }
        return name to email
    }

    /**
     * Repairs symlinks whose targets accidentally baked in a staging path or `/data/user/0/<pkg>/...`
     * prefix after extraction/upgrades, converting internal targets cleanly back to relative links.
     */
    fun normalizeRuntimeSymlinks(rootDir: File = rootfsDir) {
        if (!rootDir.isDirectory) return
        val stagingPrefix = runCatching { stagingDir.canonicalPath }.getOrDefault(stagingDir.absolutePath).trimEnd('/') + "/"
        val rootPrefix = runCatching { rootDir.canonicalPath }.getOrDefault(rootDir.absolutePath).trimEnd('/') + "/"
        val packageName = context.packageName

        runCatching {
            java.nio.file.Files.walk(rootDir.toPath()).use { stream ->
                stream.forEach { entry ->
                    if (!java.nio.file.Files.isSymbolicLink(entry)) return@forEach
                    val rawTarget = runCatching {
                        java.nio.file.Files.readSymbolicLink(entry).toString()
                    }.onFailure { err ->
                        runCatching { Log.w(TAG, "Failed reading symlink ${entry.toAbsolutePath()}", err) }
                    }.getOrNull() ?: return@forEach
                    val normalizedTarget = when {
                        rawTarget.startsWith(stagingPrefix) -> {
                            val relInsideRoot = rawTarget.removePrefix(stagingPrefix)
                            val desiredAbs = rootDir.toPath().resolve(relInsideRoot).normalize()
                            runCatching { entry.parent.relativize(desiredAbs).toString() }.getOrNull()
                        }
                        rawTarget.startsWith(rootPrefix) -> {
                            val relInsideRoot = rawTarget.removePrefix(rootPrefix)
                            val desiredAbs = rootDir.toPath().resolve(relInsideRoot).normalize()
                            runCatching { entry.parent.relativize(desiredAbs).toString() }.getOrNull()
                        }
                        rawTarget.startsWith("/data/user/") && rawTarget.contains("/$packageName/files/") -> {
                            rawTarget.replaceFirst(Regex("^/data/user/\\d+/"), "/data/data/")
                        }
                        else -> null
                    }
                    if (normalizedTarget != null && normalizedTarget != rawTarget) {
                        runCatching {
                            java.nio.file.Files.deleteIfExists(entry)
                            Os.symlink(normalizedTarget, entry.toAbsolutePath().toString())
                        }.onFailure { err ->
                            runCatching { Log.w(TAG, "Failed rewriting symlink ${entry.toAbsolutePath()} -> $normalizedTarget", err) }
                        }
                    }
                }
            }
        }.onFailure { err ->
            runCatching { Log.w(TAG, "Failed walking rootfs for symlink normalization: ${rootDir.path}", err) }
        }
    }

    private fun sweepLeftoverOldTmpDirs() {
        val children = filesDir.listFiles() ?: return
        for (child in children) {
            if (child.name.startsWith("rootfs_old_tmp_") && !isSymlink(child) && child.isDirectory) {
                runCatching {
                    if (!child.deleteRecursively()) {
                        Log.w(TAG, "Failed to sweep leftover backup directory: ${child.path}")
                    }
                }.onFailure { err ->
                    runCatching { Log.w(TAG, "Error sweeping leftover backup directory: ${child.path}", err) }
                }
            }
        }
    }

    private fun readExistingValidManifest(meta: RootfsPackageMeta): InstalledRootfsManifest? {
        if (!manifestFile.isFile) return null
        val manifest = runCatching {
            json.decodeFromString(InstalledRootfsManifest.serializer(), manifestFile.readText())
        }.getOrNull() ?: return null
        if (manifest.rootfsSchemaVersion != meta.rootfsSchemaVersion) return null
        if (manifest.abi != meta.abi) return null
        if (!manifest.compressedSha256Hex.equals(meta.compressedSha256Hex, ignoreCase = true)) return null
        if (meta.openchamberBundledVersion.isNotEmpty() &&
            manifest.openchamberBundledVersion.isNotEmpty() &&
            manifest.openchamberBundledVersion != meta.openchamberBundledVersion
        ) {
            return null
        }
        val opencodeBin = File(rootfsDir, "opt/opencode/bin/opencode")
        val nodeBin = File(rootfsDir, "usr/local/bin/node")
        if (!opencodeBin.isFile || !nodeBin.isFile) return null
        if (!opencodeBin.canExecute() || !nodeBin.canExecute()) return null
        if (meta.rootfsSchemaVersion >= 2) {
            val openchamberCli = File(rootfsDir, "usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js")
            val androidShim = File(rootfsDir, "opt/openvibe/android-shim.cjs")
            if (!openchamberCli.isFile || !androidShim.isFile) return null
        } else {
            val bridgeScript = File(rootfsDir, "opt/opencode/bin/openvibe-opencode-bridge.mjs")
            if (!bridgeScript.isFile) return null
        }
        return manifest
    }

    private fun openBundledArchiveSource(): RootfsArchiveSource {
        val abi = activeAbi()
        val meta = readBundledMeta()
        val assetPath = "runtime/rootfs-$abi.tar.zst"
        val totalBytes = runCatching {
            context.assets.openFd(assetPath).use { it.length }
        }.getOrElse {
            // Compressed size unknown if AssetManager compressed the entry; report 0 so UI does not skew progress.
            0L
        }
        return RootfsArchiveSource(
            meta = meta,
            totalCompressedBytes = totalBytes,
            openStream = { context.assets.open(assetPath, AssetManager.ACCESS_STREAMING) },
        )
    }

    private fun sanitizeRelativePath(rawName: String): List<String> {
        if (rawName.indexOf('\u0000') >= 0) {
            throw BootstrapFailureException(
                BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE,
                "NUL byte detected in tar entry name",
            )
        }
        val trimmed = rawName.trimStart('/').removePrefix("./")
        if (trimmed.isEmpty() || trimmed == ".") return emptyList()
        val parts = trimmed.split('/').filter { it.isNotEmpty() && it != "." }
        for (segment in parts) {
            if (segment == "..") {
                throw BootstrapFailureException(
                    BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE,
                    "Parent traversal '..' rejected in tar entry '$rawName'",
                )
            }
        }
        return parts
    }

    private fun validateSymlinkTarget(relTokens: List<String>, rawLinkTarget: String): String {
        if (rawLinkTarget.isEmpty() || rawLinkTarget.indexOf('\u0000') >= 0) {
            throw BootstrapFailureException(
                BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE,
                "Invalid empty or NUL symlink target for '${relTokens.joinToString("/")}'",
            )
        }
        if (rawLinkTarget.startsWith("/")) {
            val parts = rawLinkTarget.split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.any { it == ".." }) {
                throw BootstrapFailureException(
                    BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE,
                    "Absolute symlink target contains '..': '$rawLinkTarget'",
                )
            }
            for (forbiddenPrefix in FORBIDDEN_ABS_SYMLINK_PREFIXES) {
                if (rawLinkTarget == forbiddenPrefix || rawLinkTarget.startsWith("$forbiddenPrefix/")) {
                    throw BootstrapFailureException(
                        BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE,
                        "Absolute symlink target points to forbidden host path '$rawLinkTarget'",
                    )
                }
            }
            return rawLinkTarget
        }
        // Relative symlink must resolve lexically inside virtual '/'
        val depth = (relTokens.size - 1).coerceAtLeast(0)
        var currentDepth = depth
        for (segment in rawLinkTarget.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    currentDepth--
                    if (currentDepth < 0) {
                        throw BootstrapFailureException(
                            BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE,
                            "Relative symlink escapes virtual root '/': '$rawLinkTarget' from '${relTokens.joinToString("/")}'",
                        )
                    }
                }
                else -> currentDepth++
            }
        }
        return rawLinkTarget
    }

    private fun renameDirAtomic(src: File, dst: File) {
        try {
            Os.rename(src.absolutePath, dst.absolutePath)
            if (src.exists() && !dst.exists()) {
                // Non-Robolectric JVM test fallback where android.system.Os.rename is mocked as no-op
                if (!src.renameTo(dst)) {
                    throw IOException("Failed to rename ${src.absolutePath} -> ${dst.absolutePath}")
                }
            }
        } catch (err: ErrnoException) {
            throw IOException("Os.rename(${src.absolutePath}, ${dst.absolutePath}) failed: ${err.message}", err)
        }
    }

    private fun safeChmod(file: File, mode: Int) {
        try {
            Os.chmod(file.absolutePath, mode)
        } catch (_: Throwable) {
            // Host Windows JVM tests may not support POSIX chmod bits
        }
    }

    private fun isSymlink(file: File): Boolean = runCatching {
        java.nio.file.Files.isSymbolicLink(file.toPath())
    }.getOrDefault(false)

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Invalid SHA-256 hex length: ${clean.length}" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private class CountingInputStream(delegate: InputStream) : FilterInputStream(delegate) {
        @Volatile
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            if (count > 0) bytesRead += count
            return count
        }
    }

    companion object {
        private const val TAG = "AssetRootfsExtractor"
        const val MANIFEST_FILENAME = ".openvibe_rootfs_manifest"
        const val OVERHEAD_MULTIPLIER = 1.35
        const val MIN_HEADROOM_BYTES = 524_288_000L
        private const val BUFFER_SIZE_BYTES = 65_536
        private const val PROGRESS_INTERVAL_MS = 100L
        private val FORBIDDEN_ABS_SYMLINK_PREFIXES = listOf(
            "/data", "/sdcard", "/storage", "/proc", "/apex", "/mnt", "/vendor", "/system",
            "/system_ext", "/odm", "/product", "/debug_ramdisk", "/linkerconfig", "/metadata",
            "/oem", "/acct", "/config", "/cache",
        )
    }
}
