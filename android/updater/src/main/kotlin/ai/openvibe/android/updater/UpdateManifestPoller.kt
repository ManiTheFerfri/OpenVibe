// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.openvibe.android.core.database.AutonomousUpdateStateDao
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.UpdaterLifecycleState
import ai.openvibe.android.core.preferences.ReleaseChannel
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Polls static GitHub Releases download endpoints (`stable`, `beta-latest`, `nightly-latest`)
 * over `ConnectionSpec.MODERN_TLS` (never hitting the rate-limited GitHub REST API),
 * verifies ECDSA P-256 signatures & anti-rollback gates via [UpdateSignatureVerifier],
 * and persists state transitions in [AutonomousUpdateStateDao] (`Section 7.1`–`7.2`).
 */
class UpdateManifestPoller(
    private val verifier: UpdateSignatureVerifier,
    private val updateStateDao: AutonomousUpdateStateDao? = null,
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val repoSlug: String = UpdateSignatureVerifier.DEFAULT_REPO_SLUG,
    private val installedVersionCodeProvider: () -> Long = { 1L },
    private val installedRootfsSchemaVersionProvider: () -> Int = { 1 },
    private val abiProvider: () -> String = { "arm64-v8a" },
    private val baseUrlOverrideForTests: String? = null,
    private val allowCleartextForTests: Boolean = false,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private val client: OkHttpClient by lazy {
        val b = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
        if (!allowCleartextForTests) {
            b.connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        }
        b.build()
    }

    fun manifestUrlsForChannel(channel: ReleaseChannel): Pair<String, String> {
        baseUrlOverrideForTests?.let { base ->
            val trimmed = base.trimEnd('/')
            return "$trimmed/${channel.wireValue}/manifest.json" to "$trimmed/${channel.wireValue}/manifest.json.sig"
        }
        val manifestUrl = when (channel) {
            ReleaseChannel.STABLE -> "https://github.com/$repoSlug/releases/latest/download/manifest.json"
            ReleaseChannel.BETA -> "https://github.com/$repoSlug/releases/download/beta-latest/manifest.json"
            ReleaseChannel.NIGHTLY -> "https://github.com/$repoSlug/releases/download/nightly-latest/manifest.json"
        }
        return manifestUrl to "$manifestUrl.sig"
    }

    suspend fun checkForUpdates(channel: String): Result<VerifiedUpdateManifest?> {
        val parsedChannel = ReleaseChannel.fromWire(channel)
        return checkForUpdates(
            channel = parsedChannel,
            installedVersionCode = installedVersionCodeProvider(),
            installedRootfsSchemaVersion = installedRootfsSchemaVersionProvider(),
            abi = abiProvider(),
        )
    }

    suspend fun checkForUpdates(
        channel: ReleaseChannel,
        installedVersionCode: Long = installedVersionCodeProvider(),
        installedRootfsSchemaVersion: Int = installedRootfsSchemaVersionProvider(),
        abi: String = abiProvider(),
    ): Result<VerifiedUpdateManifest?> = withContext(Dispatchers.IO) {
        val existingState = updateStateDao?.get() ?: AutonomousUpdateStateEntity()
        val nowEpoch = clock.currentTimeMillis()
        updateStateDao?.upsert(
            existingState.copy(
                lastManifestCheckEpochMs = nowEpoch,
                updateStatus = UpdaterLifecycleState.CHECKING_MANIFEST,
            ),
        )

        val result = runCatching {
            val (manifestUrl, sigUrl) = manifestUrlsForChannel(channel)
            val manifestBytes = fetchBytes(manifestUrl, MAX_MANIFEST_BYTES)
            val sigBytes = fetchBytes(sigUrl, MAX_SIGNATURE_BYTES)

            val persistedRevoked = runCatching {
                json.decodeFromString<List<String>>(existingState.revokedKeyIdsJson)
            }.getOrDefault(emptyList()).toSet()

            // Verify manifest first allowing same versionCode so up-to-date returns null cleanly
            val verifiedOrSame = verifier.verifyManifest(
                manifestBytes = manifestBytes,
                sigBytes = sigBytes,
                installedVersionCode = installedVersionCode,
                installedRootfsSchemaVersion = installedRootfsSchemaVersion,
                abi = abi,
                persistedRevokedKeyIds = persistedRevoked,
                allowSameVersionCode = true,
            ).getOrThrow()

            val m = verifiedOrSame.manifest
            val mergedRevoked = (persistedRevoked + m.revoked_key_ids).sorted()
            val killSwitchesJson = json.encodeToString(m.kill_switch_features)
            val revokedJson = json.encodeToString(mergedRevoked)

            if (m.version_code == installedVersionCode) {
                updateStateDao?.upsert(
                    existingState.copy(
                        lastManifestCheckEpochMs = nowEpoch,
                        activeKeyId = verifiedOrSame.effectiveKeyId,
                        rotatedPubkeyHexNullable = if (verifiedOrSame.effectiveKeyId != UpdateSignatureVerifier.DEFAULT_PINNED_KEY_ID) {
                            verifiedOrSame.effectivePublicKeyB64
                        } else {
                            null
                        },
                        revokedKeyIdsJson = revokedJson,
                        activeKillSwitchesJson = killSwitchesJson,
                        updateStatus = UpdaterLifecycleState.IDLE_UP_TO_DATE,
                    ),
                )
                null
            } else {
                updateStateDao?.upsert(
                    existingState.copy(
                        lastManifestCheckEpochMs = nowEpoch,
                        activeKeyId = verifiedOrSame.effectiveKeyId,
                        rotatedPubkeyHexNullable = if (verifiedOrSame.effectiveKeyId != UpdateSignatureVerifier.DEFAULT_PINNED_KEY_ID) {
                            verifiedOrSame.effectivePublicKeyB64
                        } else {
                            null
                        },
                        revokedKeyIdsJson = revokedJson,
                        activeKillSwitchesJson = killSwitchesJson,
                        availableVersionCode = m.version_code,
                        availableVersionName = m.version_name,
                        availableRootfsSchemaVersion = m.rootfs_schema_version,
                        rootfsMigrationMode = verifiedOrSame.migrationMode,
                        expectedSizeBytes = verifiedOrSame.artifact.size_bytes,
                        expectedSha256Hex = verifiedOrSame.artifact.sha256_hex,
                        updateStatus = UpdaterLifecycleState.UPDATE_AVAILABLE,
                    ),
                )
                verifiedOrSame
            }
        }

        if (result.isFailure) {
            val latest = updateStateDao?.get() ?: existingState
            updateStateDao?.upsert(
                latest.copy(
                    lastManifestCheckEpochMs = nowEpoch,
                    updateStatus = UpdaterLifecycleState.MANIFEST_VERIFY_FAILED,
                ),
            )
        }
        result
    }

    private fun fetchBytes(url: String, maxBytes: Int): ByteArray {
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code} fetching $url")
            }
            val declaredLen = resp.body.contentLength()
            if (declaredLen > maxBytes) {
                throw IOException("Response from $url exceeds bounded $maxBytes-byte limit ($declaredLen)")
            }
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0
            resp.body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IOException("Streaming response from $url exceeded $maxBytes-byte limit")
                    }
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        }
    }

    companion object {
        const val MAX_MANIFEST_BYTES: Int = 1_048_576 // 1 MiB
        const val MAX_SIGNATURE_BYTES: Int = 4_096
    }
}
