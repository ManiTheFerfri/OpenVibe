// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.chambers

import ai.openvibe.android.core.security.EncryptedCredentialsVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.util.UUID

@Serializable
data class RemoteChamberProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val username: String = "",
    val hasPassword: Boolean = false,
    val allowInsecureHttp: Boolean = false,
    val defaultDirectory: String = "",
    val createdAtEpochMs: Long = 0L,
    val lastUsedEpochMs: Long = 0L,
)

/**
 * Hardware-Keystore-backed repository for remote OpenChamber servers.
 * Both the server catalog metadata and per-server passwords/tokens are persisted in
 * [EncryptedCredentialsVault] (AES-256-GCM) so credentials never touch plaintext preferences.
 */
class RemoteChamberStore(
    private val vault: EncryptedCredentialsVault,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val _chambers = MutableStateFlow<List<RemoteChamberProfile>>(emptyList())
    val chambers: StateFlow<List<RemoteChamberProfile>> = _chambers.asStateFlow()

    suspend fun load(): List<RemoteChamberProfile> = mutex.withLock {
        val list = readCatalogLocked()
        _chambers.value = list
        list
    }

    suspend fun upsertChamber(
        id: String? = null,
        name: String,
        rawBaseUrl: String,
        username: String = "",
        password: String? = null,
        clearExistingPassword: Boolean = false,
        allowInsecureHttp: Boolean = false,
        defaultDirectory: String = "",
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Result<RemoteChamberProfile> = mutex.withLock {
        runCatching {
            val normalizedUrl = normalizeAndValidateUrl(rawBaseUrl, allowInsecureHttp).getOrThrow()
            val cleanName = name.trim().ifEmpty { URI(normalizedUrl).host ?: "Remote Chamber" }
            val resolvedId = id?.trim()?.takeIf { it.isNotEmpty() && it != LOCAL_CHAMBER_ID }
                ?: "remote-${UUID.randomUUID().toString().take(8)}"

            val existing = readCatalogLocked()
            val previous = existing.firstOrNull { it.id == resolvedId }
            val pwSlot = passwordSlotFor(resolvedId)

            val hasPasswordAfter = when {
                clearExistingPassword -> {
                    vault.removeSecret(pwSlot)
                    false
                }
                !password.isNullOrEmpty() -> {
                    vault.putSecret(pwSlot, password)
                    true
                }
                else -> previous?.hasPassword ?: false
            }

            val updated = RemoteChamberProfile(
                id = resolvedId,
                name = cleanName,
                baseUrl = normalizedUrl,
                username = username.trim(),
                hasPassword = hasPasswordAfter,
                allowInsecureHttp = allowInsecureHttp,
                defaultDirectory = defaultDirectory.trim(),
                createdAtEpochMs = previous?.createdAtEpochMs ?: nowEpochMs,
                lastUsedEpochMs = previous?.lastUsedEpochMs ?: nowEpochMs,
            )

            val nextList = (existing.filterNot { it.id == resolvedId } + updated)
                .sortedByDescending { it.lastUsedEpochMs }
            writeCatalogLocked(nextList)
            _chambers.value = nextList
            updated
        }
    }

    suspend fun deleteChamber(id: String) = mutex.withLock {
        if (id == LOCAL_CHAMBER_ID) return@withLock
        val existing = readCatalogLocked()
        val nextList = existing.filterNot { it.id == id }
        vault.removeSecret(passwordSlotFor(id))
        writeCatalogLocked(nextList)
        _chambers.value = nextList
    }

    suspend fun getPassword(id: String): String? = vault.getSecret(passwordSlotFor(id))

    suspend fun markUsed(id: String, nowEpochMs: Long = System.currentTimeMillis()) = mutex.withLock {
        val existing = readCatalogLocked()
        val idx = existing.indexOfFirst { it.id == id }
        if (idx < 0) return@withLock
        val updated = existing[idx].copy(lastUsedEpochMs = nowEpochMs)
        val nextList = (existing.filterNot { it.id == id } + updated)
            .sortedByDescending { it.lastUsedEpochMs }
        writeCatalogLocked(nextList)
        _chambers.value = nextList
    }

    private suspend fun readCatalogLocked(): List<RemoteChamberProfile> {
        val raw = vault.getSecret(CATALOG_SLOT_ID) ?: return emptyList()
        return runCatching { json.decodeFromString<List<RemoteChamberProfile>>(raw) }
            .getOrDefault(emptyList())
    }

    private suspend fun writeCatalogLocked(items: List<RemoteChamberProfile>) {
        vault.putSecret(CATALOG_SLOT_ID, json.encodeToString(items))
    }

    companion object {
        const val LOCAL_CHAMBER_ID = "local"
        private const val CATALOG_SLOT_ID = "remote_chambers_catalog_v1"
        private fun passwordSlotFor(id: String) = "remote_chamber_pw_$id"

        fun normalizeAndValidateUrl(rawUrl: String, allowInsecureHttp: Boolean): Result<String> = runCatching {
            val trimmed = rawUrl.trim().trimEnd('/')
            require(trimmed.isNotEmpty()) { "Server URL must not be empty" }
            val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
            val uri = URI(withScheme)
            val scheme = uri.scheme?.lowercase() ?: error("Invalid server URL scheme")
            require(scheme == "https" || scheme == "http") { "Unsupported URL scheme: $scheme (use https:// or http://)" }
            val host = uri.host?.lowercase()?.trim('[', ']') ?: error("Server URL is missing a host")
            val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1"
            if (scheme == "http" && !isLoopback && !allowInsecureHttp) {
                error("Plain HTTP to non-loopback host '$host' requires enabling 'Allow insecure HTTP' or using HTTPS")
            }
            require(uri.userInfo.isNullOrEmpty()) { "Do not embed credentials directly in the URL; use Username / Password fields" }
            val rebuilt = URI(
                scheme,
                null,
                uri.host,
                uri.port,
                uri.path?.trimEnd('/')?.takeIf { it.isNotEmpty() },
                null,
                null,
            ).toString().trimEnd('/')
            rebuilt
        }
    }
}
