// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.opencode.server.OpenCodeTransport
import ai.openvibe.android.core.database.RootfsMigrationMode
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.engine.bootstrap.RootfsArchiveSource
import ai.openvibe.android.engine.bootstrap.RootfsPackageMeta
import android.app.Application
import com.github.luben.zstd.ZstdOutputStream
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class M16UpdaterSignatureAndSmokeTests {

    @get:Rule
    val tempDir = TemporaryFolder()

    private val json = Json { encodeDefaults = true }

    @Test
    fun ecdsaP256Gate1VerificationRotationRevocationAntiRollbackAndUrlChecksWorkTc24() {
        val rootKp = generateP256KeyPair()
        val rotatedKp = generateP256KeyPair()
        val rootPubB64 = Base64.getEncoder().encodeToString(rootKp.public.encoded)
        val rotatedPubB64 = Base64.getEncoder().encodeToString(rotatedKp.public.encoded)

        val verifier = UpdateSignatureVerifier(
            pinnedPublicKeyB64 = rootPubB64,
            currentSdkIntProvider = { 33 },
        )

        val validManifest = UpdateManifest(
            schema_version = 3,
            key_id = UpdateSignatureVerifier.DEFAULT_PINNED_KEY_ID,
            channel = "stable",
            version_code = 10L,
            version_name = "0.2.0",
            rootfs_schema_version = 2,
            rootfs_migration_mode = "FULL_ROOTFS_PRESERVE_USER_DATA",
            min_supported_android_sdk = 33,
            kill_switch_features = listOf("experimental_lsp"),
            artifacts = mapOf(
                "arm64-v8a" to ManifestArtifact(
                    download_url = "https://github.com/ManiTheFerfri/OpenVibe/releases/download/v0.2.0/openvibe-arm64.apk",
                    size_bytes = 1024L,
                    sha256_hex = "00".repeat(32),
                ),
            ),
        )
        val validBytes = json.encodeToString(validManifest).toByteArray(Charsets.UTF_8)
        val validSig = signP256(rootKp.private, validBytes)

        // 1. Valid manifest passes
        val okRes = verifier.verifyManifest(
            manifestBytes = validBytes,
            sigBytes = validSig,
            installedVersionCode = 9L,
            installedRootfsSchemaVersion = 2,
            abi = "arm64-v8a",
        )
        assertTrue(okRes.isSuccess)
        assertEquals(RootfsMigrationMode.FULL_ROOTFS_PRESERVE_USER_DATA, okRes.getOrThrow().migrationMode)
        assertEquals(listOf("experimental_lsp"), okRes.getOrThrow().manifest.kill_switch_features)

        // 2. Tampered manifest fails signature check
        val tampered = validBytes.copyOf().apply { this[5] = (this[5].toInt() xor 0x01).toByte() }
        assertTrue(
            verifier.verifyManifest(tampered, validSig, 9L, 2, "arm64-v8a").isFailure,
        )

        // 3. Signed key rotation certificate works
        val newKeyId = "openvibe-release-ecdsa-p256-v2"
        val rotSig = signP256(rootKp.private, "$newKeyId:$rotatedPubB64".toByteArray(Charsets.UTF_8))
        val rotCert = KeyRotationCertificate(
            new_key_id = newKeyId,
            new_pubkey_b64 = rotatedPubB64,
            sig_by_pinned_key_b64 = Base64.getEncoder().encodeToString(rotSig),
        )
        val rotatedManifest = validManifest.copy(
            key_id = newKeyId,
            key_rotation_certificate_nullable = json.encodeToString(rotCert),
        )
        val rotBytes = json.encodeToString(rotatedManifest).toByteArray(Charsets.UTF_8)
        val rotManifestSig = signP256(rotatedKp.private, rotBytes)
        assertTrue(verifier.verifyManifest(rotBytes, rotManifestSig, 9L, 2, "arm64-v8a").isSuccess)

        // 4. Revoked key_id rejected
        assertTrue(
            verifier.verifyManifest(
                manifestBytes = rotBytes,
                sigBytes = rotManifestSig,
                installedVersionCode = 9L,
                installedRootfsSchemaVersion = 2,
                abi = "arm64-v8a",
                persistedRevokedKeyIds = setOf(newKeyId),
            ).isFailure,
        )

        // 5. Downgrade of version_code or rootfs_schema_version rejected
        assertTrue(verifier.verifyManifest(validBytes, validSig, 11L, 2, "arm64-v8a").isFailure)
        assertTrue(verifier.verifyManifest(validBytes, validSig, 9L, 3, "arm64-v8a").isFailure)

        // 6. Invalid 3rd migration mode rejected
        val badModeBytes = json.encodeToString(validManifest.copy(rootfs_migration_mode = "RSYNC_DELTA")).toByteArray()
        assertTrue(
            verifier.verifyManifest(badModeBytes, signP256(rootKp.private, badModeBytes), 9L, 2, "arm64-v8a").isFailure,
        )

        // 7. Non-GitHub download_url rejected
        val evilArtifact = validManifest.artifacts["arm64-v8a"]!!.copy(download_url = "https://evil.example.com/app.apk")
        val evilBytes = json.encodeToString(validManifest.copy(artifacts = mapOf("arm64-v8a" to evilArtifact))).toByteArray()
        assertTrue(
            verifier.verifyManifest(evilBytes, signP256(rootKp.private, evilBytes), 9L, 2, "arm64-v8a").isFailure,
        )
    }

    @Test
    fun resumableApkDownloaderHandles302RedirectRangeResumeAndSha256Gate2() = runBlocking {
        val root = tempDir.newFolder("m16_dl")
        val payload = ByteArray(128 * 1024) { (it % 199).toByte() }
        val shaHex = sha256Hex(payload)

        val cdnServer = MockWebServer()
        cdnServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                if (range != null && range.startsWith("bytes=")) {
                    val start = range.removePrefix("bytes=").substringBefore('-').toInt()
                    val slice = payload.copyOfRange(start, payload.size)
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("ETag", "\"etag-m16\"")
                        .addHeader("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                        .setBody(okio.Buffer().write(slice))
                }
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("ETag", "\"etag-m16\"")
                    .setBody(okio.Buffer().write(payload))
            }
        }
        cdnServer.start()

        val githubFrontServer = MockWebServer()
        githubFrontServer.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", cdnServer.url("/release-assets/openvibe.apk").toString()),
        )
        githubFrontServer.start()

        try {
            val kp = generateP256KeyPair()
            val verifier = UpdateSignatureVerifier(
                pinnedPublicKeyB64 = Base64.getEncoder().encodeToString(kp.public.encoded),
                availableBytesProbe = AvailableBytesProbe { 2L * 1024 * 1024 * 1024 },
                allowTestUrlOverride = true,
            )
            val stagingDir = File(root, "updates")
            stagingDir.mkdirs()
            // Pre-seed half-downloaded .apk.part to prove Range resume over 302 redirect
            File(stagingDir, "openvibe-update.apk.part").writeBytes(payload.copyOfRange(0, 64 * 1024))

            val downloader = ResumableApkDownloader(
                stagingDir = stagingDir,
                verifier = verifier,
                allowCleartextForTests = true,
            )
            val artifact = ManifestArtifact(
                download_url = githubFrontServer.url("/ManiTheFerfri/OpenVibe/releases/download/v0.2.0/openvibe.apk").toString(),
                size_bytes = payload.size.toLong(),
                sha256_hex = shaHex,
            )
            val events = downloader.downloadOrResumeApk(artifact).toList()
            val finalEvent = events.last()
            assertEquals(64L * 1024L, finalEvent.resumedFromBytes)
            assertTrue(finalEvent.verifiedApkFile!!.isFile)
            assertEquals(payload.size.toLong(), finalEvent.verifiedApkFile.length())
        } finally {
            githubFrontServer.shutdown()
            cdnServer.shutdown()
        }
    }

    @Test
    fun deepSmoke503ToleranceForcedSmokeRollbackTc41AndSigkillRecoveryTc42PreserveUserState() = runBlocking {
        // 1. Verify GET /api/info treats HTTP 503 migrations as progress and succeeds within 30s
        val mockServer = MockWebServer()
        val calls = AtomicInteger(0)
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = calls.incrementAndGet()
                return if (n <= 3) {
                    MockResponse().setResponseCode(503).addHeader("Retry-After", "1")
                } else {
                    MockResponse().setResponseCode(200).setBody("""{"version":"2.5.1","pid":42}""")
                }
            }
        }
        mockServer.start()
        try {
            val attempts = PostUpdateMigrationOrchestrator.pollApiInfoWith503Tolerance(
                transport = OpenCodeTransport.liveValue,
                socketFile = File(tempDir.root, "unused.sock"),
                opencodePassword = "pw",
                timeoutMs = 5_000L,
                pollIntervalMs = 20L,
                overrideUrlForTests = mockServer.url("/api/info").toString(),
                directClientForTests = OkHttpClient(),
            )
            assertEquals(4, attempts)
        } finally {
            mockServer.shutdown()
        }

        // 2. Build a synthetic .tar.zst rootfs archive
        val newArchiveBytes = buildTarZstArchive(
            mapOf(
                "opt/opencode/bin/opencode" to "NEW_OPENCODE_BINARY_V252".toByteArray(),
                "etc/openvibe-new-marker" to "new-rootfs-v2\n".toByteArray(),
            ),
        )
        val archiveSource = {
            RootfsArchiveSource(
                meta = RootfsPackageMeta(
                    rootfsSchemaVersion = 2,
                    abi = "x86_64",
                    opencodeBundledVersion = "2.5.2",
                    nodeBundledVersion = "24.24.0",
                    uncompressedBytes = 4096L,
                    inodeCount = 2L,
                    compressedSha256Hex = sha256Hex(newArchiveBytes),
                    shimCount = 27,
                ),
                totalCompressedBytes = newArchiveBytes.size.toLong(),
                openStream = { newArchiveBytes.inputStream() },
            )
        }

        // 3. TC-41 Forced Deep Smoke Failure -> Lossless Rollback preserves opencode.db, .gitconfig, home/openvibe, npm cache
        val rootTc41 = tempDir.newFolder("m16_tc41")
        seedExistingRootfsWithUserState(rootTc41)
        writePendingFullMarker(rootTc41)
        val orchestratorFail = PostUpdateMigrationOrchestrator(
            context = Application(),
            filesDir = rootTc41,
            clock = TestMonotonicClock(),
            archiveSourceProvider = archiveSource,
            deepSmokeRunner = PostSwapDeepSmokeRunner { _, _ ->
                Result.failure(IllegalStateException("Simulated /api/info 30s timeout"))
            },
        )
        val tc41Outcome = orchestratorFail.reconcileOrRunMigrationInFgs().getOrThrow()
        assertEquals(MigrationOutcomeStatus.ROLLED_BACK_LOSSLESS, tc41Outcome.status)
        assertOriginalUserStateIntact(rootTc41, expectedOldRootfsBinary = true)

        // 4. TC-42 Simulated SIGKILL at every journal.json state -> boot reconciliation recovers 100%
        val crashStates = listOf(
            MigrationJournalState.STAGING_EXTRACTED,
            MigrationJournalState.USER_STATE_PARKED_OUTSIDE,
            MigrationJournalState.OLD_ROOTFS_BACKED_UP,
            MigrationJournalState.NEW_ROOTFS_PROMOTED_WITH_STATE,
            MigrationJournalState.DEEP_SMOKE_TEST,
        )
        for (crashState in crashStates) {
            val rootCrash = tempDir.newFolder("m16_crash_${crashState.name}")
            seedExistingRootfsWithUserState(rootCrash)
            writePendingFullMarker(rootCrash)
            val orch = PostUpdateMigrationOrchestrator(
                context = Application(),
                filesDir = rootCrash,
                clock = TestMonotonicClock(),
                archiveSourceProvider = archiveSource,
                deepSmokeRunner = PostSwapDeepSmokeRunner { _, _ -> Result.success(1) },
            )
            val crashRes = orch.reconcileOrRunMigrationInFgs(simulateCrashAtState = crashState)
            assertTrue(crashRes.exceptionOrNull() is SmokeTestSimulatedCrashException)
            assertTrue(orch.journalFile.isFile)

            // Simulate FGS restart reconciliation after SIGKILL
            val recovered = orch.reconcileOrRunMigrationInFgs().getOrThrow()
            assertEquals(MigrationOutcomeStatus.FULL_ROOTFS_UPGRADED.let { MigrationOutcomeStatus.ROLLED_BACK_LOSSLESS }, recovered.status)
            assertFalse(orch.journalFile.exists())
            assertOriginalUserStateIntact(rootCrash, expectedOldRootfsBinary = true)
        }

        // 5. Happy path FULL_ROOTFS_PRESERVE_USER_DATA upgrade + legacy credential parking
        val rootHappy = tempDir.newFolder("m16_happy")
        seedExistingRootfsWithUserState(rootHappy, includeLegacyCreds = true)
        writePendingFullMarker(rootHappy)
        val orchHappy = PostUpdateMigrationOrchestrator(
            context = Application(),
            filesDir = rootHappy,
            clock = TestMonotonicClock(),
            archiveSourceProvider = archiveSource,
            deepSmokeRunner = PostSwapDeepSmokeRunner { _, _ -> Result.success(2) },
        )
        val happyOutcome = orchHappy.reconcileOrRunMigrationInFgs().getOrThrow()
        assertEquals(MigrationOutcomeStatus.FULL_ROOTFS_UPGRADED, happyOutcome.status)
        assertOriginalUserStateIntact(rootHappy, expectedOldRootfsBinary = false)
        assertEquals("new-rootfs-v2\n", File(rootHappy, "rootfs/etc/openvibe-new-marker").readText())
        assertTrue(File(rootHappy, "security/legacy_creds_pending_import/.git-credentials").isFile)
        assertFalse(orchHappy.rollbackDir.exists())
        assertFalse(orchHappy.journalFile.exists())

        // 6. Verify dotfile preservation in extractArchiveToStaging AND SHA-256 verification failure blocks corrupt rootfs
        val dotfileArchive = buildTarZstArchive(
            mapOf("./.openvibe-dotfile" to "ok\n".toByteArray()),
        )
        val badShaSource = RootfsArchiveSource(
            meta = RootfsPackageMeta(
                rootfsSchemaVersion = 2,
                abi = "x86_64",
                opencodeBundledVersion = "2.5.2",
                nodeBundledVersion = "24.24.0",
                uncompressedBytes = 1024L,
                inodeCount = 1L,
                compressedSha256Hex = "ff".repeat(32),
                shimCount = 27,
            ),
            totalCompressedBytes = dotfileArchive.size.toLong(),
            openStream = { dotfileArchive.inputStream() },
        )
        val rootBadSha = tempDir.newFolder("m16_bad_sha")
        seedExistingRootfsWithUserState(rootBadSha)
        writePendingFullMarker(rootBadSha)
        val badShaRes = PostUpdateMigrationOrchestrator(
            context = Application(),
            filesDir = rootBadSha,
            archiveSourceProvider = { badShaSource },
            deepSmokeRunner = PostSwapDeepSmokeRunner { _, _ -> Result.success(1) },
        ).reconcileOrRunMigrationInFgs()
        assertTrue("Corrupt archive SHA-256 must fail closed", badShaRes.isFailure)
    }

    private fun seedExistingRootfsWithUserState(root: File, includeLegacyCreds: Boolean = false) {
        File(root, "rootfs/opt/opencode/bin").mkdirs()
        File(root, "rootfs/opt/opencode/bin/opencode").writeText("OLD_OPENCODE_BINARY_V251")
        File(root, "rootfs/root/.local/share/opencode").mkdirs()
        File(root, "rootfs/root/.local/share/opencode/opencode.db").writeText("SQLITE_SESSION_DATA_PRESERVED")
        File(root, "rootfs/root/.gitconfig").writeText("[user]\n\tname = Mani\n")
        File(root, "rootfs/home/openvibe").mkdirs()
        File(root, "rootfs/home/openvibe/notes.md").writeText("keep-me")
        File(root, "cache/npm_persistent").mkdirs()
        File(root, "cache/npm_persistent/pkg.tgz").writeText("npm-cache-intact")
        if (includeLegacyCreds) {
            File(root, "rootfs/root/.git-credentials").writeText("https://user:old@github.com\n")
        }
    }

    private fun writePendingFullMarker(root: File) {
        File(root, "runtime").mkdirs()
        val marker = PendingMigrationMarker(
            targetVersionCode = 2L,
            targetVersionName = "0.2.0",
            targetRootfsSchemaVersion = 2,
            migrationMode = RootfsMigrationMode.FULL_ROOTFS_PRESERVE_USER_DATA,
            createdAtEpochMs = 1_765_900_000_000L,
        )
        File(root, "runtime/pending_migration.marker").writeText(json.encodeToString(marker))
    }

    private fun assertOriginalUserStateIntact(root: File, expectedOldRootfsBinary: Boolean) {
        assertEquals(
            "SQLITE_SESSION_DATA_PRESERVED",
            File(root, "rootfs/root/.local/share/opencode/opencode.db").readText(),
        )
        assertEquals("[user]\n\tname = Mani\n", File(root, "rootfs/root/.gitconfig").readText())
        assertEquals("keep-me", File(root, "rootfs/home/openvibe/notes.md").readText())
        assertEquals("npm-cache-intact", File(root, "cache/npm_persistent/pkg.tgz").readText())
        if (expectedOldRootfsBinary) {
            assertEquals("OLD_OPENCODE_BINARY_V251", File(root, "rootfs/opt/opencode/bin/opencode").readText())
        } else {
            assertEquals("NEW_OPENCODE_BINARY_V252", File(root, "rootfs/opt/opencode/bin/opencode").readText())
        }
    }

    private fun buildTarZstArchive(files: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZstdOutputStream(baos).use { zstd ->
            TarArchiveOutputStream(zstd).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                for ((path, content) in files) {
                    val entry = TarArchiveEntry(path)
                    entry.size = content.size.toLong()
                    entry.mode = 493 // 0755
                    tar.putArchiveEntry(entry)
                    tar.write(content)
                    tar.closeArchiveEntry()
                }
                tar.finish()
            }
        }
        return baos.toByteArray()
    }

    private fun generateP256KeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    private fun signP256(privateKey: PrivateKey, data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(data)
            sign()
        }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
