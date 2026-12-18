// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine

import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.engine.bootstrap.AssetRootfsVerifyAndExtractor
import ai.openvibe.android.engine.bootstrap.BootstrapFailureException
import ai.openvibe.android.engine.bootstrap.BootstrapFailureReason
import ai.openvibe.android.engine.bootstrap.BootstrapUiState
import ai.openvibe.android.engine.bootstrap.EngineBootstrapController
import ai.openvibe.android.engine.bootstrap.GitProxyRule
import ai.openvibe.android.engine.bootstrap.ProotCommandResult
import ai.openvibe.android.engine.bootstrap.ProotProcessExecutor
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.bootstrap.RootfsArchiveSource
import ai.openvibe.android.engine.bootstrap.RootfsPackageMeta
import com.github.luben.zstd.ZstdOutputStream
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class M05BootstrapTests {
    @get:Rule val tempDir = TemporaryFolder()

    private fun newTestPrefs(name: String): OpenVibePreferencesRepository =
        OpenVibePreferencesRepository(
            RuntimeEnvironment.getApplication(),
            file = File(tempDir.newFolder("ds-$name"), "openvibe_preferences.preferences_pb"),
        )

    private sealed interface TarSpec {
        val name: String
        data class Regular(override val name: String, val body: ByteArray, val mode: Int = 0x1A4) : TarSpec
        data class Symlink(override val name: String, val target: String) : TarSpec
        data class Dir(override val name: String, val mode: Int = 0x1ED) : TarSpec
    }

    private fun buildTarZst(entries: List<TarSpec>): Pair<ByteArray, String> {
        val baos = ByteArrayOutputStream()
        ZstdOutputStream(baos).use { zos ->
            TarArchiveOutputStream(zos).apply {
                setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            }.use { tos ->
                for (item in entries) {
                    when (item) {
                        is TarSpec.Dir -> {
                            val e = TarArchiveEntry("${item.name.trimEnd('/')}/")
                            e.mode = item.mode
                            tos.putArchiveEntry(e)
                            tos.closeArchiveEntry()
                        }
                        is TarSpec.Regular -> {
                            val e = TarArchiveEntry(item.name)
                            e.size = item.body.size.toLong()
                            e.mode = item.mode
                            tos.putArchiveEntry(e)
                            tos.write(item.body)
                            tos.closeArchiveEntry()
                        }
                        is TarSpec.Symlink -> {
                            val e = TarArchiveEntry(item.name, TarArchiveEntry.LF_SYMLINK)
                            e.linkName = item.target
                            tos.putArchiveEntry(e)
                            tos.closeArchiveEntry()
                        }
                    }
                }
                tos.finish()
            }
        }
        val bytes = baos.toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return bytes to sha
    }

    private fun makeMeta(shaHex: String, uncompressedBytes: Long = 1_000_000L): RootfsPackageMeta =
        RootfsPackageMeta(
            rootfsSchemaVersion = 2,
            abi = "x86_64",
            opencodeBundledVersion = "2.5.1",
            nodeBundledVersion = "24.24.0",
            uncompressedBytes = uncompressedBytes,
            inodeCount = 20,
            compressedSha256Hex = shaHex,
            shimCount = 27,
        )

    @Test
    fun extractsRootfsSwapsAtomicallyPreservesGitUserAndEnforcesScopedSafeDirectory() = runBlocking {
        val filesRoot = tempDir.newFolder("files")
        // Pre-seed non-empty existing rootfs dir to test ENOTEMPTY-safe directory promotion
        val oldRootfs = File(filesRoot, "rootfs").apply {
            mkdirs()
            File(this, "stale_marker.txt").writeText("old")
        }

        val (archive, sha) = buildTarZst(
            listOf(
                TarSpec.Regular("opt/opencode/bin/opencode", "opencode-elf".toByteArray(), mode = 0x1ED),
                TarSpec.Regular("usr/local/bin/node", "node-elf".toByteArray(), mode = 0x1ED),
                TarSpec.Symlink("usr/bin/fd", "fdfind"),
                TarSpec.Regular("etc/npmrc", "cache=/var/cache/npm\n".toByteArray()),
            ),
        )
        val extractor = AssetRootfsVerifyAndExtractor(
            context = RuntimeEnvironment.getApplication(),
            filesDir = filesRoot,
            clock = TestMonotonicClock(),
            availableBytesProvider = { 4_000_000_000L },
            abiOverride = "x86_64",
        )
        val source = RootfsArchiveSource(
            meta = makeMeta(sha),
            totalCompressedBytes = archive.size.toLong(),
            openStream = { ByteArrayInputStream(archive) },
        )

        val manifest = extractor.verifyOrExtractIfNeeded(archiveOverride = source).getOrThrow()
        assertEquals("2.5.1", manifest.opencodeBundledVersion)
        assertTrue(File(oldRootfs, "opt/opencode/bin/opencode").isFile)
        assertFalse("Old rootfs stale marker must be atomically replaced", File(oldRootfs, "stale_marker.txt").exists())

        // Preserve existing [user] section while updating scoped safe.directory and insteadOf proxy rules
        val gitConfig = File(oldRootfs, "root/.gitconfig")
        gitConfig.writeText("[user]\n\tname = Mani\n\temail = mani@example.com\n")
        extractor.synthesiseBaseGuestFiles(
            rootDir = oldRootfs,
            activeProjectUuid = "proj-123",
            gitProxyRules = listOf(
                GitProxyRule(allowedHost = "github.com", gitProxyPort = 4099),
                GitProxyRule(allowedHost = "bad.com/\"]\n[core]\n\tfsmonitor=evil", gitProxyPort = 4099),
            ),
            additionalSafeDirectories = listOf("/storage/emulated/0/bad\n[core]\n\tsshCommand=pwned"),
        )
        val synthesized = gitConfig.readText()
        assertTrue(synthesized.contains("name = Mani"))
        assertTrue(synthesized.contains("email = mani@example.com"))
        assertTrue(synthesized.contains("directory = /workspace/proj-123"))
        assertFalse("Wildcard safe.directory = * is strictly forbidden", synthesized.contains("directory = *"))
        assertFalse("Injected fsmonitor must be rejected", synthesized.contains("fsmonitor"))
        assertFalse("Injected sshCommand must be rejected", synthesized.contains("sshCommand"))
        assertTrue(synthesized.contains("[url \"http://127.0.0.1:4099/https/github.com/\"]"))
        assertTrue(synthesized.contains("insteadOf = https://github.com/"))

        // Symlinked .gitconfig must be refused
        val victim = File(filesRoot, "victim_m05.txt").apply { writeText("keep") }
        gitConfig.delete()
        java.nio.file.Files.createSymbolicLink(gitConfig.toPath(), victim.toPath())
        val symRes = runCatching { extractor.synthesiseBaseGuestFiles(rootDir = oldRootfs) }
        assertTrue("Expected SecurityException on symlinked .gitconfig", symRes.exceptionOrNull() is SecurityException)
        assertEquals("keep", victim.readText())
    }

    @Test
    fun tc33BlocksTwoStepSymlinkEscapeAndDigestMismatchAndLowDiskSpace() = runBlocking {
        val filesRoot = tempDir.newFolder("files-sec")
        val outsideTarget = File(filesRoot, "outside_secret.txt").apply { writeText("keep") }
        val extractor = AssetRootfsVerifyAndExtractor(
            context = RuntimeEnvironment.getApplication(),
            filesDir = filesRoot,
            clock = TestMonotonicClock(),
            availableBytesProvider = { 4_000_000_000L },
            abiOverride = "x86_64",
        )

        // 1. Two-step tar symlink escape: etc/sym -> /data/user/0/ai.openvibe.android/files, then etc/sym/pwn
        val (escapeArchive, escapeSha) = buildTarZst(
            listOf(
                TarSpec.Symlink("etc/sym", "/data/user/0/ai.openvibe.android/files"),
                TarSpec.Regular("etc/sym/pwn", "pwned".toByteArray()),
            ),
        )
        val escRes = extractor.verifyOrExtractIfNeeded(
            RootfsArchiveSource(makeMeta(escapeSha), escapeArchive.size.toLong()) { ByteArrayInputStream(escapeArchive) },
        )
        assertTrue(escRes.isFailure)
        val escErr = escRes.exceptionOrNull() as BootstrapFailureException
        assertEquals(BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE, escErr.reason)
        assertFalse("Staging must be wiped after escape", extractor.stagingDir.exists())
        assertEquals("keep", outsideTarget.readText())

        // 2. Relative symlink escape: opt/evil -> ../../../outside
        val (relEscArchive, relEscSha) = buildTarZst(
            listOf(TarSpec.Symlink("opt/evil", "../../../outside")),
        )
        val relRes = extractor.verifyOrExtractIfNeeded(
            RootfsArchiveSource(makeMeta(relEscSha), relEscArchive.size.toLong()) { ByteArrayInputStream(relEscArchive) },
        )
        assertEquals(BootstrapFailureReason.CORRUPT_ARCHIVE_PATH_ESCAPE, (relRes.exceptionOrNull() as BootstrapFailureException).reason)

        // 3. Digest mismatch before promotion
        val (validArchive, _) = buildTarZst(listOf(TarSpec.Regular("bin/true", "ok".toByteArray())))
        val badDigestRes = extractor.verifyOrExtractIfNeeded(
            RootfsArchiveSource(makeMeta("0".repeat(64)), validArchive.size.toLong()) { ByteArrayInputStream(validArchive) },
        )
        assertEquals(BootstrapFailureReason.ARCHIVE_DIGEST_MISMATCH, (badDigestRes.exceptionOrNull() as BootstrapFailureException).reason)
        assertFalse(extractor.rootfsDir.exists())

        // 4. StatFs headroom gate before staging writes
        val lowSpaceExtractor = AssetRootfsVerifyAndExtractor(
            context = RuntimeEnvironment.getApplication(),
            filesDir = tempDir.newFolder("files-low"),
            clock = TestMonotonicClock(),
            availableBytesProvider = { 100_000_000L },
            abiOverride = "x86_64",
        )
        val lowRes = lowSpaceExtractor.verifyOrExtractIfNeeded(
            RootfsArchiveSource(makeMeta("0".repeat(64), uncompressedBytes = 500_000_000L), 100L) {
                ByteArrayInputStream(validArchive)
            },
        )
        val lowErr = lowRes.exceptionOrNull() as BootstrapFailureException
        assertEquals(BootstrapFailureReason.INSUFFICIENT_STORAGE, lowErr.reason)
        assertTrue(lowErr.missingBytes > 0L)
        assertFalse(lowSpaceExtractor.stagingDir.exists())
    }

    @Test
    fun selfTesterRejectsLegacyKernelAndPersistsSeccompFallbackOnSigsys() = runBlocking {
        val root = tempDir.newFolder("selftest")
        val nativeDir = File(root, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val prefsRepo = newTestPrefs("sigsys")

        // Pre-3.18 legacy Linux kernel rejected as non-recoverable
        val legacyTester = ProotSeccompSelfTester(
            context = RuntimeEnvironment.getApplication(),
            preferencesRepository = prefsRepo,
            filesDir = root,
            nativeLibraryDir = nativeDir,
            kernelReleaseProvider = { "3.10.108-android6" },
            primaryAbiProvider = { "arm64-v8a" },
            processExecutor = { _, _, _ -> ProotCommandResult(0, "") },
        )
        val legacyRes = legacyTester.verifyKernelAndGuestRuntimes(rootfs)
        assertEquals(
            BootstrapFailureReason.UNSUPPORTED_LEGACY_KERNEL,
            (legacyRes.exceptionOrNull() as BootstrapFailureException).reason,
        )

        // Android 13+ vendor/custom-ROM 3.18 / 4.4 / 4.9 / 4.14 kernels pass sanity gate into PRoot probes,
        // and Stage B SIGSYS (159) also triggers PROOT_NO_SECCOMP=1 retry + persistence.
        for (supportedRelease in listOf("3.18.140-lineage", "4.4.302-perf", "4.14.190-perf-g7da93debc0ee")) {
            val freshPrefs = newTestPrefs("k_${supportedRelease.replace('.', '_')}")
            val stageBSigsysTester = ProotSeccompSelfTester(
                context = RuntimeEnvironment.getApplication(),
                preferencesRepository = freshPrefs,
                filesDir = root,
                nativeLibraryDir = nativeDir,
                kernelReleaseProvider = { supportedRelease },
                primaryAbiProvider = { "arm64-v8a" },
                processExecutor = { args, env, _ ->
                    val cmd = args.joinToString(" ")
                    when {
                        cmd.contains("opencode --version") && env["PROOT_NO_SECCOMP"] != "1" -> ProotCommandResult(159, "SIGSYS")
                        cmd.contains("opencode --version") -> ProotCommandResult(0, "2.5.1\n")
                        else -> ProotCommandResult(0, "")
                    }
                },
            )
            val report = stageBSigsysTester.verifyKernelAndGuestRuntimes(rootfs).getOrThrow()
            assertTrue("Expected Stage B SIGSYS fallback on $supportedRelease", report.prootNoSeccompCompat)
            assertTrue(freshPrefs.current().prootDisableSeccompCompat)
        }

        // Stage A SIGSYS (159) triggers PROOT_NO_SECCOMP=1 retry & persistence; PROOT_WITH_LIBANDROID_SHMEM must stay unset
        val recordedEnvs = mutableListOf<Map<String, String>>()
        val recordedCmds = mutableListOf<List<String>>()
        val executor = ProotProcessExecutor { args, env, _ ->
            recordedEnvs += env
            recordedCmds += args
            assertFalse("PROOT_WITH_LIBANDROID_SHMEM must never be set", env.containsKey("PROOT_WITH_LIBANDROID_SHMEM"))
            val cmdStr = args.joinToString(" ")
            when {
                cmdStr.contains("/bin/true") && env["PROOT_NO_SECCOMP"] != "1" -> ProotCommandResult(159, "SIGSYS")
                cmdStr.contains("/bin/true") -> ProotCommandResult(0, "")
                cmdStr.contains("opencode --version") -> ProotCommandResult(0, "2.5.1\n")
                else -> ProotCommandResult(0, "")
            }
        }
        val tester = ProotSeccompSelfTester(
            context = RuntimeEnvironment.getApplication(),
            preferencesRepository = prefsRepo,
            filesDir = root,
            nativeLibraryDir = nativeDir,
            kernelReleaseProvider = { "5.10.168-android13-4-00001" },
            primaryAbiProvider = { "arm64-v8a" },
            processExecutor = executor,
        )
        val okReport = tester.verifyKernelAndGuestRuntimes(rootfs).getOrThrow()
        assertTrue(okReport.prootNoSeccompCompat)
        assertTrue(okReport.nodeCheckPassed)
        assertEquals("2.5.1", okReport.opencodeVersion)
        assertTrue(prefsRepo.current().prootDisableSeccompCompat)
        assertEquals("1", recordedEnvs.last()["PROOT_NO_SECCOMP"])
        assertTrue(recordedCmds.first().contains("5.10.168-openvibe-arm64"))
    }

    @Test
    fun resetAndReextractPreservesWorkspaceAndSecurity() = runBlocking {
        val filesRoot = tempDir.newFolder("controller")
        val nativeDir = File(filesRoot, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        val workspaceMarker = File(filesRoot, "workspace/p1/main.ts").apply {
            parentFile?.mkdirs()
            writeText("console.log('user code');")
        }
        val secretMarker = File(filesRoot, "security/openvibe_secrets.bin").apply {
            parentFile?.mkdirs()
            writeText("encrypted-vault")
        }

        val (archive, sha) = buildTarZst(
            listOf(
                TarSpec.Regular("opt/opencode/bin/opencode", "oc".toByteArray(), mode = 0x1ED),
                TarSpec.Regular("usr/local/bin/node", "nd".toByteArray(), mode = 0x1ED),
            ),
        )
        val extractor = AssetRootfsVerifyAndExtractor(
            context = RuntimeEnvironment.getApplication(),
            filesDir = filesRoot,
            clock = TestMonotonicClock(),
            availableBytesProvider = { 4_000_000_000L },
            abiOverride = "x86_64",
        )
        val badArchiveSource = RootfsArchiveSource(makeMeta("f".repeat(64)), archive.size.toLong()) {
            ByteArrayInputStream(archive)
        }
        val controller = EngineBootstrapController(
            extractor = extractor,
            selfTester = ProotSeccompSelfTester(
                context = RuntimeEnvironment.getApplication(),
                preferencesRepository = newTestPrefs("reset"),
                filesDir = filesRoot,
                nativeLibraryDir = nativeDir,
                kernelReleaseProvider = { "6.6.30-android15" },
                primaryAbiProvider = { "x86_64" },
                processExecutor = { args, _, _ ->
                    if (args.contains("--version")) ProotCommandResult(0, "2.5.1\n") else ProotCommandResult(0, "")
                },
            ),
        )

        assertTrue(extractor.verifyOrExtractIfNeeded(badArchiveSource).isFailure)
        extractor.rootfsDir.mkdirs()
        File(extractor.rootfsDir, "corrupt").writeText("bad")
        val failReset = controller.resetAndReextractRootfs()
        // Bundled asset doesn't exist inside unit test APK, so verify failed cleanly AND preserved workspace + security
        assertTrue(failReset.isFailure || controller.state.value is BootstrapUiState.Failed)
        assertFalse(File(extractor.rootfsDir, "corrupt").exists())
        assertEquals("console.log('user code');", workspaceMarker.readText())
        assertEquals("encrypted-vault", secretMarker.readText())
    }

    @Test
    fun migrationJournalBlocksInterruptedStateEvenWithCompletedPathAndAllowsSmokeOk() = runBlocking {
        val filesRoot = tempDir.newFolder("journal-check")
        val journalFile = File(filesRoot, "migration/journal.json").apply { parentFile?.mkdirs() }
        // Interrupted journal whose backupDbPath happens to contain "COMPLETED" must still block!
        journalFile.writeText(
            """{"state":"NEW_ROOTFS_PROMOTED_WITH_STATE","backupDbPath":"/data/COMPLETED/opencode.db"}""",
        )
        val (archive, sha) = buildTarZst(
            listOf(
                TarSpec.Regular("opt/opencode/bin/opencode", "oc".toByteArray(), mode = 0x1ED),
                TarSpec.Regular("usr/local/bin/node", "nd".toByteArray(), mode = 0x1ED),
                TarSpec.Regular("opt/opencode/bin/openvibe-opencode-bridge.mjs", "// bridge\n".toByteArray()),
                TarSpec.Regular("opt/openvibe/android-shim.cjs", "// shim\n".toByteArray()),
                TarSpec.Regular("usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js", "// cli\n".toByteArray(), mode = 0x1ED),
            ),
        )
        val extractor = AssetRootfsVerifyAndExtractor(
            context = RuntimeEnvironment.getApplication(),
            filesDir = filesRoot,
            clock = TestMonotonicClock(),
            availableBytesProvider = { 4_000_000_000L },
            abiOverride = "x86_64",
        )
        val src = RootfsArchiveSource(makeMeta(sha), archive.size.toLong()) { ByteArrayInputStream(archive) }
        val blocked = extractor.verifyOrExtractIfNeeded(src)
        assertTrue(blocked.isFailure)
        assertEquals(
            BootstrapFailureReason.MIGRATION_JOURNAL_PRESENT,
            (blocked.exceptionOrNull() as BootstrapFailureException).reason,
        )

        // Completed journal (SMOKE_OK) allows extraction cleanly
        journalFile.writeText("""{"state":"SMOKE_OK","backupDbPath":""}""")
        val ok = extractor.verifyOrExtractIfNeeded(src)
        assertTrue(ok.isSuccess)
    }
}
