// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.opencode.core.dependencies.DependencyKey
import ai.openvibe.android.core.database.RootfsMigrationMode
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.StatFs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

@Serializable
data class ManifestArtifact(
    val download_url: String,
    val size_bytes: Long,
    val sha256_hex: String,
    val uncompressed_rootfs_bytes: Long = 0L,
)

@Serializable
data class KeyRotationCertificate(
    val new_key_id: String,
    val new_pubkey_b64: String,
    val sig_by_pinned_key_b64: String,
)

@Serializable
data class UpdateManifest(
    val schema_version: Int,
    val key_id: String,
    val key_rotation_certificate_nullable: String? = null,
    val revoked_key_ids: List<String> = emptyList(),
    val channel: String,
    val version_code: Long,
    val version_name: String,
    val rootfs_schema_version: Int,
    val rootfs_migration_mode: String,
    val min_supported_android_sdk: Int,
    val is_critical_security_update: Boolean = false,
    val kill_switch_features: List<String> = emptyList(),
    val changelog_en: String = "",
    val changelog_fa: String = "",
    val artifacts: Map<String, ManifestArtifact> = emptyMap(),
)

data class VerifiedUpdateManifest(
    val manifest: UpdateManifest,
    val migrationMode: RootfsMigrationMode,
    val selectedAbi: String,
    val artifact: ManifestArtifact,
    val effectiveKeyId: String,
    val effectivePublicKeyB64: String,
)

data class PackageArchiveSnapshot(
    val packageName: String,
    val longVersionCode: Long,
    val apkContentsSigners: List<ByteArray>,
    val signingCertificateHistory: List<ByteArray> = emptyList(),
)

fun interface PackageArchiveInspector {
    fun inspect(apkFile: File): PackageArchiveSnapshot?
}

fun interface AvailableBytesProbe {
    fun availableBytes(dir: File): Long
}

class AndroidPackageArchiveInspector(private val context: Context) : PackageArchiveInspector {
    @Suppress("DEPRECATION")
    override fun inspect(apkFile: File): PackageArchiveSnapshot? {
        val pm = context.packageManager
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val info = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return null
        val signingInfo = info.signingInfo ?: return null
        val current = signingInfo.apkContentsSigners?.map { it.toByteArray() }.orEmpty()
        val history = signingInfo.signingCertificateHistory?.map { it.toByteArray() }.orEmpty()
        return PackageArchiveSnapshot(
            packageName = info.packageName,
            longVersionCode = info.longVersionCode,
            apkContentsSigners = current,
            signingCertificateHistory = history,
        )
    }

    fun installedSigners(): List<ByteArray> {
        val pm = context.packageManager
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val info = pm.getPackageInfo(context.packageName, flags)
        val signingInfo = info.signingInfo ?: return emptyList()
        return signingInfo.apkContentsSigners?.map { it.toByteArray() }.orEmpty()
    }
}

/**
 * Enforces the 4-Gate cryptographic, anti-rollback, storage, URL, and APK signer verification
 * pipeline (`Section 7.3`, `TC-24`).
 *
 * Uses native Android JCA **ECDSA P-256 (`SHA256withECDSA`)** (`RT-01` fix; never `Ed25519`).
 */
class UpdateSignatureVerifier(
    private val pinnedPublicKeyB64: String,
    private val pinnedKeyId: String = DEFAULT_PINNED_KEY_ID,
    private val repoSlug: String = DEFAULT_REPO_SLUG,
    private val currentSdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val availableBytesProbe: AvailableBytesProbe = AvailableBytesProbe { dir ->
        StatFs(dir.absolutePath).availableBytes
    },
    private val allowTestUrlOverride: Boolean = false,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun verifyDetachedEcdsaP256(
        manifestBytes: ByteArray,
        sigBytes: ByteArray,
        keyId: String,
    ): Result<Unit> = verifyDetachedEcdsaP256WithKey(
        payload = manifestBytes,
        sigBytes = sigBytes,
        publicKeyB64 = pinnedPublicKeyB64,
        keyId = keyId,
    )

    fun verifyDetachedEcdsaP256WithKey(
        payload: ByteArray,
        sigBytes: ByteArray,
        publicKeyB64: String,
        keyId: String,
    ): Result<Unit> = runCatching {
        require(keyId.isNotBlank()) { "key_id must not be blank" }
        val pubKey = decodeEcPublicKey(publicKeyB64)
        val verifier = Signature.getInstance(ECDSA_SHA256_ALGORITHM)
        verifier.initVerify(pubKey)
        verifier.update(payload)
        if (!verifier.verify(sigBytes)) {
            throw SecurityException("ECDSA P-256 signature verification failed for key_id=$keyId")
        }
    }

    /**
     * Gate 0 (`/data` `StatFs` headroom check, Section 7.3.1).
     */
    fun verifyStorageHeadroom(
        targetDir: File,
        artifactSizeBytes: Long,
        pendingFullRootfsUncompressedBytes: Long = 0L,
    ): Result<Unit> = runCatching {
        val required = (artifactSizeBytes * 2L) + STORAGE_HEADROOM_MIN_BYTES + pendingFullRootfsUncompressedBytes
        val available = availableBytesProbe.availableBytes(targetDir)
        if (available < required) {
            throw IllegalStateException(
                "Insufficient /data storage for update: available=$available, required=$required",
            )
        }
    }

    /**
     * Gate 1: ECDSA P-256 signature (supporting signed key rotation), key revocation,
     * schema version, SDK floor, strict 2-mode migration enum, anti-rollback `version_code`
     * and `rootfs_schema_version`, and GitHub Releases `download_url` prefix (`TC-24`).
     */
    fun verifyManifest(
        manifestBytes: ByteArray,
        sigBytes: ByteArray,
        installedVersionCode: Long,
        installedRootfsSchemaVersion: Int,
        abi: String,
        persistedRevokedKeyIds: Set<String> = emptySet(),
        allowSameVersionCode: Boolean = false,
    ): Result<VerifiedUpdateManifest> = runCatching {
        val manifest = json.decodeFromString(UpdateManifest.serializer(), manifestBytes.toString(Charsets.UTF_8))
        if (manifest.schema_version != SUPPORTED_SCHEMA_VERSION) {
            throw SecurityException("Unsupported manifest schema_version=${manifest.schema_version}")
        }

        val allRevoked = persistedRevokedKeyIds + manifest.revoked_key_ids
        if (manifest.key_id in allRevoked) {
            throw SecurityException("Manifest signed by revoked key_id=${manifest.key_id}")
        }

        val (effectiveKeyId, effectivePubkeyB64) = resolveAndVerifySigningKey(manifest, allRevoked)
        verifyDetachedEcdsaP256WithKey(
            payload = manifestBytes,
            sigBytes = sigBytes,
            publicKeyB64 = effectivePubkeyB64,
            keyId = effectiveKeyId,
        ).getOrThrow()

        if (manifest.min_supported_android_sdk < MIN_ALLOWED_ANDROID_SDK) {
            throw SecurityException("Manifest min_supported_android_sdk=${manifest.min_supported_android_sdk} < 33")
        }
        val sdkInt = currentSdkIntProvider()
        if (sdkInt < manifest.min_supported_android_sdk) {
            throw IllegalStateException("Device SDK $sdkInt below min_supported_android_sdk=${manifest.min_supported_android_sdk}")
        }

        val migrationMode = runCatching { RootfsMigrationMode.valueOf(manifest.rootfs_migration_mode) }
            .getOrElse {
                throw SecurityException("Invalid rootfs_migration_mode='${manifest.rootfs_migration_mode}'")
            }

        if (manifest.version_code < installedVersionCode) {
            throw SecurityException(
                "Version downgrade rejected: manifest=${manifest.version_code} < installed=$installedVersionCode",
            )
        }
        if (!allowSameVersionCode && manifest.version_code == installedVersionCode) {
            throw IllegalStateException("Already on version_code=$installedVersionCode")
        }
        if (manifest.rootfs_schema_version < installedRootfsSchemaVersion) {
            throw SecurityException(
                "Rootfs schema downgrade rejected: manifest=${manifest.rootfs_schema_version} < installed=$installedRootfsSchemaVersion",
            )
        }

        val artifact = manifest.artifacts[abi]
            ?: throw IllegalStateException("Manifest missing artifact for ABI '$abi'")
        validateDownloadUrl(artifact.download_url)

        VerifiedUpdateManifest(
            manifest = manifest,
            migrationMode = migrationMode,
            selectedAbi = abi,
            artifact = artifact,
            effectiveKeyId = effectiveKeyId,
            effectivePublicKeyB64 = effectivePubkeyB64,
        )
    }

    /**
     * Gate 2: Exact byte size + constant-time SHA-256 verification on `.apk.part`.
     */
    fun verifyDownloadedApkPayload(
        apkFile: File,
        expectedSizeBytes: Long,
        expectedSha256Hex: String,
    ): Result<Unit> = runCatching {
        require(apkFile.isFile) { "APK payload missing: ${apkFile.absolutePath}" }
        val actualSize = apkFile.length()
        if (actualSize != expectedSizeBytes) {
            throw SecurityException("APK byte size mismatch: actual=$actualSize expected=$expectedSizeBytes")
        }
        val expectedDigest = hexToBytes(expectedSha256Hex)
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        apkFile.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val actualDigest = md.digest()
        if (!MessageDigest.isEqual(actualDigest, expectedDigest)) {
            throw SecurityException("APK SHA-256 digest mismatch")
        }
    }

    /**
     * Gates 3 & 4: API 33+ `PackageInfoFlags.of(GET_SIGNING_CERTIFICATES)` package name,
     * `longVersionCode`, and constant-time X.509 signer continuity verification.
     */
    fun verifyArchiveSignatureAndMetadata(
        apkFile: File,
        expectedPackageName: String,
        expectedVersionCode: Long,
        installedSigners: List<ByteArray>,
        inspector: PackageArchiveInspector,
    ): Result<Unit> = runCatching {
        require(installedSigners.isNotEmpty()) { "Installed app signers must not be empty" }
        val archive = inspector.inspect(apkFile)
            ?: throw SecurityException("Unable to parse APK archive metadata/signingInfo")
        if (archive.packageName != expectedPackageName) {
            throw SecurityException("APK packageName mismatch: ${archive.packageName} != $expectedPackageName")
        }
        if (archive.longVersionCode != expectedVersionCode) {
            throw SecurityException("APK longVersionCode mismatch: ${archive.longVersionCode} != $expectedVersionCode")
        }
        val candidateSigners = archive.apkContentsSigners + archive.signingCertificateHistory
        val matched = candidateSigners.any { candidate ->
            installedSigners.any { installed -> MessageDigest.isEqual(candidate, installed) }
        }
        if (!matched) {
            throw SecurityException("APK X.509 signing certificate does not match installed app")
        }
    }

    fun validateDownloadUrl(rawUrl: String) {
        if (allowTestUrlOverride && (rawUrl.startsWith("http://127.0.0.1") || rawUrl.startsWith("http://localhost"))) {
            return
        }
        val requiredPrefix = "https://github.com/$repoSlug/releases/download/"
        if (!rawUrl.startsWith(requiredPrefix)) {
            throw SecurityException("Untrusted download_url rejected (must start with $requiredPrefix): $rawUrl")
        }
    }

    private fun resolveAndVerifySigningKey(
        manifest: UpdateManifest,
        revokedIds: Set<String>,
    ): Pair<String, String> {
        val certRaw = manifest.key_rotation_certificate_nullable
        if (manifest.key_id == pinnedKeyId && certRaw.isNullOrBlank()) {
            return pinnedKeyId to pinnedPublicKeyB64
        }
        if (certRaw.isNullOrBlank()) {
            throw SecurityException("Manifest key_id='${manifest.key_id}' requires valid key_rotation_certificate")
        }
        val cert = json.decodeFromString(KeyRotationCertificate.serializer(), certRaw)
        if (cert.new_key_id != manifest.key_id) {
            throw SecurityException("Rotation cert new_key_id='${cert.new_key_id}' != manifest.key_id='${manifest.key_id}'")
        }
        if (cert.new_key_id in revokedIds) {
            throw SecurityException("Rotated key_id='${cert.new_key_id}' is revoked")
        }
        val signedMessage = "${cert.new_key_id}:${cert.new_pubkey_b64}".toByteArray(Charsets.UTF_8)
        val rotSigBytes = Base64.getDecoder().decode(cert.sig_by_pinned_key_b64)
        verifyDetachedEcdsaP256WithKey(
            payload = signedMessage,
            sigBytes = rotSigBytes,
            publicKeyB64 = pinnedPublicKeyB64,
            keyId = pinnedKeyId,
        ).getOrThrow()
        return cert.new_key_id to cert.new_pubkey_b64
    }

    private fun decodeEcPublicKey(b64: String): PublicKey {
        val bytes = Base64.getDecoder().decode(b64)
        return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes))
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Invalid hex length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    companion object {
        const val DEFAULT_REPO_SLUG: String = "ManiTheFerfri/OpenVibe"
        const val DEFAULT_PINNED_KEY_ID: String = "openvibe-release-ecdsa-p256-v1"
        const val ECDSA_SHA256_ALGORITHM: String = "SHA256withECDSA"
        const val SUPPORTED_SCHEMA_VERSION: Int = 3
        const val MIN_ALLOWED_ANDROID_SDK: Int = 33
        const val STORAGE_HEADROOM_MIN_BYTES: Long = 104_857_600L // 100 MiB
    }
}

data class UpdaterRuntimeConfig(
    val pinnedPublicKeyB64: String,
    val repoSlug: String = UpdateSignatureVerifier.DEFAULT_REPO_SLUG,
    val installedVersionCode: Long = 1L,
    val installedRootfsSchemaVersion: Int = UpdateSignatureVerifier.SUPPORTED_SCHEMA_VERSION,
) {
    companion object Key : DependencyKey<UpdaterRuntimeConfig> {
        override val liveValue: UpdaterRuntimeConfig = UpdaterRuntimeConfig(
            pinnedPublicKeyB64 = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEruiMbZ1Z0Rar8ty3+85krZlO3DfzN8VDxCXNjwbbzdb7E9HBMv96fn/nvuRXqqmu++GTcZF4H5TNN/orr26T3w==",
        )
    }
}
