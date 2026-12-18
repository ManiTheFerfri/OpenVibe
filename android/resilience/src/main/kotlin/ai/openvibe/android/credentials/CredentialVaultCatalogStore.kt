// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.credentials

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * Non-secret metadata for a Zone-1 Git HTTPS Personal Access Token.
 * Raw PAT bytes live strictly inside [EncryptedCredentialsVault] under [EncryptedCredentialsVault.credGitHttpsSlot].
 */
@Serializable
data class GitHttpsCredentialRecord(
    val credId: String,
    val label: String,
    val username: String = "x-access-token",
    val allowedHosts: Set<String> = emptySet(),
    val requireUserAuth: Boolean = false,
    val createdAtEpochMs: Long = 0L,
)

/**
 * Non-secret metadata for a Zone-1 SSH ECDSA P-256 (`ecdsa-sha2-nistp256`) keypair.
 * Raw PKCS#8 private key bytes live strictly inside [EncryptedCredentialsVault] under [EncryptedCredentialsVault.credSshPrivkeySlot].
 */
@Serializable
data class SshP256CredentialRecord(
    val credId: String,
    val label: String,
    val allowedHosts: Set<String> = emptySet(),
    val publicKeySshWireBase64: String,
    val publicKeyFingerprintSha256: String,
    val requireUserAuth: Boolean = false,
    val createdAtEpochMs: Long = 0L,
) {
    fun openSshAuthorizedKeyLine(): String =
        "$SSH_ECDSA_P256_KEY_TYPE $publicKeySshWireBase64 $label"

    companion object {
        const val SSH_ECDSA_P256_KEY_TYPE = "ecdsa-sha2-nistp256"
        const val SSH_ECDSA_P256_CURVE_NAME = "nistp256"
    }
}

@Serializable
data class CredentialCatalogSnapshot(
    val gitCredentials: List<GitHttpsCredentialRecord> = emptyList(),
    val sshCredentials: List<SshP256CredentialRecord> = emptyList(),
)

/**
 * Zone-1 metadata catalog for Git HTTPS PATs and SSH ECDSA P-256 keys (`<filesDir>/security/cred_catalog.json`).
 * Zero secrets are ever stored in this catalog or emitted into UI state.
 */
class CredentialVaultCatalogStore(
    private val catalogFile: File,
    private val vault: EncryptedCredentialsVault,
    private val clock: MonotonicClock = SystemMonotonicClock(),
) {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _catalog = MutableStateFlow(loadInitialCatalog())
    val catalog: StateFlow<CredentialCatalogSnapshot> = _catalog.asStateFlow()

    suspend fun saveGitHttpsCredential(
        label: String,
        username: String,
        rawPat: CharArray,
        allowedHosts: Set<String>,
        requireUserAuth: Boolean = false,
        credId: String = "git_${UUID.randomUUID().toString().replace("-", "").take(12)}",
    ): GitHttpsCredentialRecord {
        val normalizedHosts = normalizeHosts(allowedHosts)
        require(label.isNotBlank()) { "Credential label must not be blank" }
        require(normalizedHosts.isNotEmpty()) { "At least one allowed host is required" }
        val patString = String(rawPat).trim()
        require(patString.isNotEmpty()) { "PAT must not be blank" }

        val record = GitHttpsCredentialRecord(
            credId = credId,
            label = label.trim(),
            username = username.trim().ifEmpty { "x-access-token" },
            allowedHosts = normalizedHosts,
            requireUserAuth = requireUserAuth,
            createdAtEpochMs = clock.currentTimeMillis(),
        )
        try {
            vault.putSecret(
                slotId = EncryptedCredentialsVault.credGitHttpsSlot(credId),
                secretUtf8 = patString,
                requireUserAuth = requireUserAuth,
            )
            mutex.withLock {
                val cur = _catalog.value
                val next = cur.copy(
                    gitCredentials = cur.gitCredentials.filterNot { it.credId == credId } + record,
                )
                persistLocked(next)
            }
            return record
        } finally {
            rawPat.fill('\u0000')
        }
    }

    suspend fun generateSshP256Credential(
        label: String,
        allowedHosts: Set<String> = emptySet(),
        requireUserAuth: Boolean = false,
        credId: String = "ssh_${UUID.randomUUID().toString().replace("-", "").take(12)}",
    ): SshP256CredentialRecord {
        require(label.isNotBlank()) { "SSH key label must not be blank" }
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val ecPub = kp.public as ECPublicKey
        val pkcs8Bytes = kp.private.encoded
        return storeSshP256KeyBytes(
            credId = credId,
            label = label.trim(),
            allowedHosts = allowedHosts,
            ecPublicKey = ecPub,
            pkcs8PrivateKeyBytes = pkcs8Bytes,
            requireUserAuth = requireUserAuth,
        )
    }

    suspend fun storeSshP256KeyBytes(
        label: String,
        ecPublicKey: ECPublicKey,
        pkcs8PrivateKeyBytes: ByteArray,
        allowedHosts: Set<String> = emptySet(),
        requireUserAuth: Boolean = false,
        credId: String = "ssh_${UUID.randomUUID().toString().replace("-", "").take(12)}",
    ): SshP256CredentialRecord {
        val wireBlob = encodeEcdsaP256SshPublicKeyBlob(ecPublicKey)
        val wireB64 = Base64.getEncoder().encodeToString(wireBlob)
        val fingerprint = computeOpenSshSha256Fingerprint(wireBlob)
        val record = SshP256CredentialRecord(
            credId = credId,
            label = label.trim(),
            allowedHosts = normalizeHosts(allowedHosts),
            publicKeySshWireBase64 = wireB64,
            publicKeyFingerprintSha256 = fingerprint,
            requireUserAuth = requireUserAuth,
            createdAtEpochMs = clock.currentTimeMillis(),
        )
        try {
            vault.putSecretBytes(
                slotId = EncryptedCredentialsVault.credSshPrivkeySlot(credId),
                secretBytes = pkcs8PrivateKeyBytes,
                requireUserAuth = requireUserAuth,
            )
            mutex.withLock {
                val cur = _catalog.value
                val next = cur.copy(
                    sshCredentials = cur.sshCredentials.filterNot { it.credId == credId } + record,
                )
                persistLocked(next)
            }
            return record
        } finally {
            pkcs8PrivateKeyBytes.fill(0)
        }
    }

    suspend fun removeGitCredential(credId: String) {
        vault.removeSecret(EncryptedCredentialsVault.credGitHttpsSlot(credId))
        mutex.withLock {
            val cur = _catalog.value
            persistLocked(cur.copy(gitCredentials = cur.gitCredentials.filterNot { it.credId == credId }))
        }
    }

    suspend fun removeSshCredential(credId: String) {
        vault.removeSecret(EncryptedCredentialsVault.credSshPrivkeySlot(credId))
        mutex.withLock {
            val cur = _catalog.value
            persistLocked(cur.copy(sshCredentials = cur.sshCredentials.filterNot { it.credId == credId }))
        }
    }

    fun findGitCredentialForHost(host: String): GitHttpsCredentialRecord? {
        val normalized = normalizeHost(host)
        if (normalized.isEmpty()) return null
        return _catalog.value.gitCredentials.firstOrNull { normalized in it.allowedHosts }
    }

    fun findGitCredentialById(credId: String): GitHttpsCredentialRecord? =
        _catalog.value.gitCredentials.firstOrNull { it.credId == credId }

    fun findSshCredentialByWireBlob(wireBlob: ByteArray): SshP256CredentialRecord? {
        val b64 = Base64.getEncoder().encodeToString(wireBlob)
        return _catalog.value.sshCredentials.firstOrNull { it.publicKeySshWireBase64 == b64 }
    }

    suspend fun loadSshPrivateKey(record: SshP256CredentialRecord): PrivateKey? {
        val raw = vault.getSecretBytes(
            slotId = EncryptedCredentialsVault.credSshPrivkeySlot(record.credId),
            requireUserAuth = record.requireUserAuth,
        ) ?: return null
        return try {
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(raw))
        } finally {
            raw.fill(0)
        }
    }

    private fun loadInitialCatalog(): CredentialCatalogSnapshot {
        val raw = AtomicFilePersistence.readUtf8OrNull(catalogFile) ?: return CredentialCatalogSnapshot()
        return runCatching { json.decodeFromString<CredentialCatalogSnapshot>(raw) }
            .getOrDefault(CredentialCatalogSnapshot())
    }

    private suspend fun persistLocked(snapshot: CredentialCatalogSnapshot) {
        AtomicFilePersistence.writeUtf8(catalogFile, json.encodeToString(snapshot))
        _catalog.value = snapshot
    }

    companion object Key : DependencyKey<CredentialVaultCatalogStore> {
        override val liveValue: CredentialVaultCatalogStore by lazy {
            CredentialVaultCatalogStore(
                catalogFile = File(dependency(AppContext).filesDir, "security/cred_catalog.json"),
                vault = dependency(EncryptedCredentialsVault),
            )
        }
        override val testValue: CredentialVaultCatalogStore by lazy {
            CredentialVaultCatalogStore(
                catalogFile = File(System.getProperty("java.io.tmpdir"), "openvibe-test-cred-catalog.json"),
                vault = dependency(EncryptedCredentialsVault),
            )
        }

        fun normalizeHost(rawHost: String): String {
            var h = rawHost.trim().lowercase(Locale.US)
            h = h.removePrefix("https://").removePrefix("http://")
            h = h.substringBefore('/')
            if (h.startsWith("[") && h.contains("]")) {
                h = h.substringAfter('[').substringBefore(']')
            } else if (h.count { it == ':' } == 1) {
                h = h.substringBefore(':')
            }
            return h
        }

        fun normalizeHosts(hosts: Set<String>): Set<String> =
            hosts.map { normalizeHost(it) }.filter { it.isNotEmpty() }.toSet()

        fun encodeEcdsaP256SshPublicKeyBlob(publicKey: ECPublicKey): ByteArray {
            val point = publicKey.w
            val x32 = toFixed32UnsignedBytes(point.affineX)
            val y32 = toFixed32UnsignedBytes(point.affineY)
            val qUncompressed = ByteArray(65).apply {
                this[0] = 0x04
                System.arraycopy(x32, 0, this, 1, 32)
                System.arraycopy(y32, 0, this, 33, 32)
            }
            val out = ByteArrayOutputStream()
            writeSshString(out, SshP256CredentialRecord.SSH_ECDSA_P256_KEY_TYPE.toByteArray(Charsets.US_ASCII))
            writeSshString(out, SshP256CredentialRecord.SSH_ECDSA_P256_CURVE_NAME.toByteArray(Charsets.US_ASCII))
            writeSshString(out, qUncompressed)
            return out.toByteArray()
        }

        fun computeOpenSshSha256Fingerprint(wireBlob: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(wireBlob)
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        }

        internal fun toFixed32UnsignedBytes(value: BigInteger): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(32)
            val srcOffset = if (raw.size > 32) raw.size - 32 else 0
            val copyLen = minOf(raw.size, 32)
            System.arraycopy(raw, srcOffset, out, 32 - copyLen, copyLen)
            return out
        }

        internal fun writeSshString(out: ByteArrayOutputStream, data: ByteArray) {
            writeUint32(out, data.size)
            out.write(data)
        }

        internal fun writeUint32(out: ByteArrayOutputStream, value: Int) {
            out.write((value ushr 24) and 0xFF)
            out.write((value ushr 16) and 0xFF)
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }
    }
}
