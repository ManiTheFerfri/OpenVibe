// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.chambers

import ai.openvibe.android.core.net.AllowedOrigin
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
    private val _catalogError = MutableStateFlow<String?>(null)
    val catalogError: StateFlow<String?> = _catalogError.asStateFlow()
    private var lastQuarantinedRaw: String? = null

    suspend fun load(): List<RemoteChamberProfile> = mutex.withLock {
        runCatching {
            val list = readCatalogLocked()
            _chambers.value = list
            _catalogError.value = null
            list
        }.getOrElse { err ->
            _catalogError.value = err.message ?: "Unable to read remote chamber catalog"
            _chambers.value
        }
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
            val cleanName = name.trim().ifEmpty {
                AllowedOrigin.parse(normalizedUrl)?.normalizedHost ?: "Remote Chamber"
            }
            val resolvedId = id?.trim()?.takeIf { it.isNotEmpty() && it != LOCAL_CHAMBER_ID }
                ?: "remote-${UUID.randomUUID().toString().take(8)}"

            val existing = readCatalogLocked(nowEpochMs)
            val previous = existing.firstOrNull { it.id == resolvedId }
            val pwSlot = passwordSlotFor(resolvedId)

            val newPassword = password?.takeIf { !clearExistingPassword && it.isNotEmpty() }
            val previousPassword = if (newPassword != null && previous?.hasPassword == true) {
                vault.getSecret(pwSlot)
            } else {
                null
            }

            val hasPasswordAfter = when {
                clearExistingPassword -> false
                newPassword != null -> {
                    vault.putSecret(pwSlot, newPassword)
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
            try {
                writeCatalogLocked(nextList)
            } catch (writeErr: Throwable) {
                if (newPassword != null) {
                    runCatching {
                        if (previousPassword != null) {
                            vault.putSecret(pwSlot, previousPassword)
                        } else {
                            vault.removeSecret(pwSlot)
                        }
                    }
                }
                throw writeErr
            }
            if (clearExistingPassword) {
                runCatching { vault.removeSecret(pwSlot) }
            }
            _chambers.value = nextList
            _catalogError.value = null
            updated
        }
    }

    suspend fun deleteChamber(id: String) = mutex.withLock {
        if (id == LOCAL_CHAMBER_ID) return@withLock
        val existing = runCatching { readCatalogLocked() }.getOrElse { err ->
            _catalogError.value = err.message ?: "Unable to read remote chamber catalog"
            return@withLock
        }
        val nextList = existing.filterNot { it.id == id }
        writeCatalogLocked(nextList)
        runCatching { vault.removeSecret(passwordSlotFor(id)) }
        _chambers.value = nextList
        _catalogError.value = null
    }

    suspend fun getPassword(id: String): String? = mutex.withLock {
        vault.getSecret(passwordSlotFor(id))
    }

    suspend fun markUsed(id: String, nowEpochMs: Long = System.currentTimeMillis()) = mutex.withLock {
        val existing = runCatching { readCatalogLocked(nowEpochMs) }.getOrElse { err ->
            _catalogError.value = err.message ?: "Unable to read remote chamber catalog"
            return@withLock
        }
        val idx = existing.indexOfFirst { it.id == id }
        if (idx < 0) return@withLock
        val updated = existing[idx].copy(lastUsedEpochMs = nowEpochMs)
        val nextList = (existing.filterNot { it.id == id } + updated)
            .sortedByDescending { it.lastUsedEpochMs }
        writeCatalogLocked(nextList)
        _chambers.value = nextList
    }

    private suspend fun readCatalogLocked(nowEpochMs: Long = System.currentTimeMillis()): List<RemoteChamberProfile> {
        val raw = vault.getSecret(CATALOG_SLOT_ID) ?: return emptyList()
        return runCatching { json.decodeFromString<List<RemoteChamberProfile>>(raw) }
            .getOrElse { err ->
                val quarantineSlot = "$CATALOG_SLOT_ID.corrupt.$nowEpochMs"
                if (raw != lastQuarantinedRaw) {
                    val saved = runCatching { vault.putSecret(quarantineSlot, raw) }.isSuccess
                    if (saved) {
                        lastQuarantinedRaw = raw
                    }
                }
                val message = "Remote chamber catalog is corrupted and was preserved at '$quarantineSlot' without overwriting."
                _catalogError.value = message
                throw IllegalStateException(message, err)
            }
    }

    private suspend fun writeCatalogLocked(items: List<RemoteChamberProfile>) {
        vault.putSecret(CATALOG_SLOT_ID, json.encodeToString(items))
    }

    companion object {
        const val LOCAL_CHAMBER_ID = "local"
        const val CATALOG_SLOT_ID = "remote_chambers_catalog_v1"
        private fun passwordSlotFor(id: String) = "remote_chamber_pw_$id"

        fun normalizeAndValidateUrl(rawUrl: String, allowInsecureHttp: Boolean): Result<String> = runCatching {
            val trimmed = rawUrl.trim().trimEnd('/')
            require(trimmed.isNotEmpty()) { "Server URL must not be empty" }
            val hasExplicitScheme = EXPLICIT_SCHEME_REGEX.containsMatchIn(trimmed)
            if (!hasExplicitScheme && NON_HTTP_SCHEME_PREFIX_REGEX.containsMatchIn(trimmed)) {
                error("Unsupported URL scheme; use https:// or http://")
            }
            val withScheme = if (hasExplicitScheme) trimmed else "https://$trimmed"
            val uri = URI(withScheme)
            val scheme = uri.scheme?.lowercase() ?: error("Invalid server URL scheme")
            require(scheme == "https" || scheme == "http") { "Unsupported URL scheme: $scheme (use https:// or http://)" }
            require(uri.rawUserInfo == null) { "Do not embed credentials directly in the URL; use Username / Password fields" }
            val origin = AllowedOrigin.parse(withScheme) ?: error("Server URL is invalid or missing a host/valid port")
            val host = origin.normalizedHost
            require(!AllowedOrigin.isBlockedMetadataOrUnspecifiedHost(host)) {
                "Server host '$host' is blocked for security reasons"
            }
            val isLoopback = AllowedOrigin.isLoopbackHost(host)
            if (isLoopback && origin.effectivePort in AllowedOrigin.OPENVIBE_RESERVED_LOCAL_PORTS) {
                error("Loopback port ${origin.effectivePort} is reserved for OpenVibe's local engine and proxies")
            }
            if (scheme == "http" && !isLoopback && !allowInsecureHttp) {
                error("Plain HTTP to non-loopback host '$host' requires enabling 'Allow insecure HTTP' or using HTTPS")
            }
            val formattedHost = if (':' in host) "[$host]" else host
            val isDefaultPort = (scheme == "http" && origin.effectivePort == 80) ||
                (scheme == "https" && origin.effectivePort == 443)
            val rebuiltPort = if (isDefaultPort) -1 else origin.effectivePort
            val rawPath = uri.rawPath?.trimEnd('/')?.takeIf { it.isNotEmpty() }.orEmpty()
            val portPart = if (isDefaultPort) "" else ":${origin.effectivePort}"
            "$scheme://$formattedHost$portPart$rawPath".trimEnd('/')
        }

        private val EXPLICIT_SCHEME_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
        private val NON_HTTP_SCHEME_PREFIX_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:(?!\\d+(?:/|$))")
    }
}
