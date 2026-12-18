// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.credentials

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.network.proxy.CustomEndpointSsrfGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class CredentialGrantKind {
    GIT_HTTPS,
    SSH_SIGNING,
}

data class CredentialGrantApprovalRequest(
    val requestId: String,
    val kind: CredentialGrantKind,
    val projectUuid: String,
    val credId: String,
    val credLabel: String,
    val targetHost: String,
    val repoPath: String,
    val hostkeySha256: String? = null,
    val defaultDeny: Boolean = true,
    val createdAtElapsedMs: Long,
    val deadlineElapsedMs: Long,
)

data class ActiveGitProxyGrant(
    val localProxyToken: String,
    val projectUuid: String,
    val credId: String,
    val targetHost: String,
    val issuedAtElapsedMs: Long,
    val expiresAtElapsedMs: Long,
    val expiresAtEpochMs: Long,
)

data class ActiveSshSigningGrant(
    val projectUuid: String,
    val credId: String,
    val boundHostkeySha256: String?,
    val issuedAtElapsedMs: Long,
    val expiresAtElapsedMs: Long,
    val expiresAtEpochMs: Long,
)

/**
 * Zone-1 `AF_UNIX` NDJSON credential broker serving `<filesDir>/runtime/cred_broker/broker.sock`
 * (`0600` + `SO_PEERCRED`), gating Git Smart-HTTP proxy grants and SSH challenge signing behind
 * thumb-zone user approval (`30 min` auto-Deny) and 10-minute random `ovgit_<64Hex>` tokens
 * (`Section 9.2`, `Section 14.4`, `TC-40`).
 */
class HostCredentialHelperServer(
    private val filesDir: File,
    private val catalogStore: CredentialVaultCatalogStore,
    private val ssrfGuard: CustomEndpointSsrfGuard = CustomEndpointSsrfGuard(),
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val socketFactory: UnixSocketServerFactory = AndroidLocalUnixSocketServerFactory,
    private val expectedUidProvider: () -> Int = AndroidLocalUnixSocketServerFactory::defaultUid,
    private val activeProjectUuidProvider: () -> String = { "default-project" },
    private val approvalTimeoutMs: Long = GRANT_APPROVAL_TIMEOUT_MS,
    private val tokenTtlMs: Long = CRED_TOKEN_TTL_MS,
    private val onApprovalRequested: ((CredentialGrantApprovalRequest) -> Unit)? = null,
    private val validateUpstreamHostWithDns: Boolean = false,
) {
    private val running = AtomicBoolean(false)
    private var serverBinding: UnixSocketServerBinding? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null
    private val secureRandom = SecureRandom()

    private val pendingApprovalsById = ConcurrentHashMap<String, PendingApprovalEntry>()
    private val activeGitGrantsByToken = ConcurrentHashMap<String, ActiveGitProxyGrant>()
    private val activeSshGrantsByKey = ConcurrentHashMap<String, ActiveSshSigningGrant>()

    @Volatile
    var approvalListener: ((CredentialGrantApprovalRequest) -> Unit)? = onApprovalRequested

    @Volatile
    var activeProjectUuidLookup: () -> String = activeProjectUuidProvider

    private val _pendingApprovals = MutableStateFlow<List<CredentialGrantApprovalRequest>>(emptyList())
    val pendingApprovals: StateFlow<List<CredentialGrantApprovalRequest>> = _pendingApprovals.asStateFlow()

    private val _activeGrantsCount = MutableStateFlow(0)
    val activeGrantsCount: StateFlow<Int> = _activeGrantsCount.asStateFlow()

    val socketFile: File
        get() = File(filesDir, "runtime/cred_broker/broker.sock")

    fun start(): File {
        synchronized(this) {
            if (running.get()) return socketFile
            val target = socketFile
            val binding = socketFactory.bind(target, expectedUidProvider())
            serverBinding = binding
            running.set(true)

            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "openvibe-cred-broker-worker").apply { isDaemon = true }
            }
            workerPool = pool
            acceptThread = Thread({
                while (running.get()) {
                    try {
                        val peer = binding.accept()
                        pool.submit { handlePeerConnection(peer) }
                    } catch (_: IOException) {
                        if (!running.get()) break
                    } catch (_: Throwable) {
                        if (!running.get()) break
                    }
                }
            }, "openvibe-cred-broker-accept").apply {
                isDaemon = true
                start()
            }
            return target
        }
    }

    fun stop() {
        synchronized(this) {
            if (!running.getAndSet(false)) return
            revokeAllGrants()
            runCatching { serverBinding?.close() }
            serverBinding = null
            acceptThread?.interrupt()
            acceptThread = null
            workerPool?.shutdownNow()
            workerPool = null
        }
    }

    fun resolveApproval(requestId: String, approved: Boolean): Boolean {
        val entry = pendingApprovalsById.remove(requestId) ?: return false
        publishPendingApprovals()
        entry.decision.complete(approved)
        return true
    }

    fun expireTimedOutApprovals(): Int {
        val now = clock.elapsedRealtime()
        var expired = 0
        for ((id, entry) in pendingApprovalsById.entries.toList()) {
            if (now >= entry.request.deadlineElapsedMs) {
                if (pendingApprovalsById.remove(id) != null) {
                    entry.decision.complete(false)
                    expired++
                }
            }
        }
        if (expired > 0) {
            publishPendingApprovals()
        }
        return expired
    }

    fun revokeAllGrants() {
        activeGitGrantsByToken.clear()
        activeSshGrantsByKey.clear()
        for ((id, entry) in pendingApprovalsById.entries.toList()) {
            pendingApprovalsById.remove(id)
            entry.decision.complete(false)
        }
        publishPendingApprovals()
        refreshActiveGrantCount()
    }

    fun validateProxyToken(token: String, targetHost: String): ActiveGitProxyGrant? {
        if (!token.startsWith(PROXY_TOKEN_PREFIX)) return null
        val normalizedHost = CredentialVaultCatalogStore.normalizeHost(targetHost)
        if (normalizedHost.isEmpty()) return null
        val now = clock.elapsedRealtime()

        var matched: ActiveGitProxyGrant? = null
        for ((storedToken, grant) in activeGitGrantsByToken.entries) {
            if (MessageDigest.isEqual(
                    storedToken.toByteArray(Charsets.UTF_8),
                    token.toByteArray(Charsets.UTF_8),
                )
            ) {
                if (now < grant.expiresAtElapsedMs && grant.targetHost == normalizedHost) {
                    matched = grant
                } else if (now >= grant.expiresAtElapsedMs) {
                    activeGitGrantsByToken.remove(storedToken)
                }
                break
            }
        }
        refreshActiveGrantCount()
        return matched
    }

    suspend fun acquireGitProxyGrant(
        projectUuid: String,
        targetHttpsHost: String,
        repoPath: String,
    ): JsonObject {
        val normalizedHost = CredentialVaultCatalogStore.normalizeHost(targetHttpsHost)
        if (normalizedHost.isEmpty()) {
            return deniedResponse("USER_REJECTED_OR_HOST_NOT_ALLOWED")
        }
        if (validateUpstreamHostWithDns) {
            val url = "https://$normalizedHost/".toHttpUrlOrNull()
            if (url == null || ssrfGuard.validateUrlAndResolvedIps(url, allowLanOptIn = false).isFailure) {
                return deniedResponse("USER_REJECTED_OR_HOST_NOT_ALLOWED")
            }
        }

        val cred = catalogStore.findGitCredentialForHost(normalizedHost)
            ?: return deniedResponse("USER_REJECTED_OR_HOST_NOT_ALLOWED")

        val nowElapsed = clock.elapsedRealtime()
        val existing = activeGitGrantsByToken.values.firstOrNull { grant ->
            grant.projectUuid == projectUuid &&
                grant.credId == cred.credId &&
                grant.targetHost == normalizedHost &&
                nowElapsed < grant.expiresAtElapsedMs
        }
        if (existing != null) {
            return approvedResponse(existing)
        }

        val approved = awaitUserApproval(
            kind = CredentialGrantKind.GIT_HTTPS,
            projectUuid = projectUuid,
            credId = cred.credId,
            credLabel = cred.label,
            targetHost = normalizedHost,
            repoPath = repoPath,
            hostkeySha256 = null,
        )
        if (!approved) {
            return deniedResponse("USER_REJECTED_OR_HOST_NOT_ALLOWED")
        }

        val grantNowElapsed = clock.elapsedRealtime()
        val grantNowEpoch = clock.currentTimeMillis()
        val token = generateProxyToken()
        val grant = ActiveGitProxyGrant(
            localProxyToken = token,
            projectUuid = projectUuid,
            credId = cred.credId,
            targetHost = normalizedHost,
            issuedAtElapsedMs = grantNowElapsed,
            expiresAtElapsedMs = grantNowElapsed + tokenTtlMs,
            expiresAtEpochMs = grantNowEpoch + tokenTtlMs,
        )
        activeGitGrantsByToken[token] = grant
        refreshActiveGrantCount()
        return approvedResponse(grant)
    }

    suspend fun acquireOrCheckSshGrant(
        projectUuid: String,
        record: SshP256CredentialRecord,
        boundHostkeySha256: String?,
        timeoutOverrideMs: Long? = null,
    ): Boolean {
        val nowElapsed = clock.elapsedRealtime()
        val key = sshGrantMapKey(projectUuid, record.credId)
        val existing = activeSshGrantsByKey[key]
        if (existing != null && nowElapsed < existing.expiresAtElapsedMs) {
            // If session-bind@openssh.com bound a hostkey, ensure grant matches when previously bound.
            if (existing.boundHostkeySha256 == null ||
                boundHostkeySha256 == null ||
                existing.boundHostkeySha256 == boundHostkeySha256
            ) {
                if (existing.boundHostkeySha256 == null && boundHostkeySha256 != null) {
                    activeSshGrantsByKey[key] = existing.copy(boundHostkeySha256 = boundHostkeySha256)
                }
                return true
            }
        } else if (existing != null && nowElapsed >= existing.expiresAtElapsedMs) {
            activeSshGrantsByKey.remove(key)
            refreshActiveGrantCount()
        }

        val approved = awaitUserApproval(
            kind = CredentialGrantKind.SSH_SIGNING,
            projectUuid = projectUuid,
            credId = record.credId,
            credLabel = record.label,
            targetHost = record.allowedHosts.firstOrNull() ?: "ssh-remote",
            repoPath = boundHostkeySha256 ?: "",
            hostkeySha256 = boundHostkeySha256,
            timeoutOverrideMs = timeoutOverrideMs,
        )
        if (!approved) {
            return false
        }

        val grantNowElapsed = clock.elapsedRealtime()
        val grantNowEpoch = clock.currentTimeMillis()
        activeSshGrantsByKey[key] = ActiveSshSigningGrant(
            projectUuid = projectUuid,
            credId = record.credId,
            boundHostkeySha256 = boundHostkeySha256,
            issuedAtElapsedMs = grantNowElapsed,
            expiresAtElapsedMs = grantNowElapsed + tokenTtlMs,
            expiresAtEpochMs = grantNowEpoch + tokenTtlMs,
        )
        refreshActiveGrantCount()
        return true
    }

    fun getGitGrantExpiryForCred(credId: String): Long? {
        val now = clock.elapsedRealtime()
        return activeGitGrantsByToken.values
            .filter { it.credId == credId && now < it.expiresAtElapsedMs }
            .maxOfOrNull { it.expiresAtEpochMs }
    }

    fun getSshGrantExpiryForCred(credId: String): Long? {
        val now = clock.elapsedRealtime()
        return activeSshGrantsByKey.values
            .filter { it.credId == credId && now < it.expiresAtElapsedMs }
            .maxOfOrNull { it.expiresAtEpochMs }
    }

    internal fun handleNdjsonLine(rawLine: String): String {
        val reqObj = runCatching { Json.parseToJsonElement(rawLine).jsonObject }.getOrNull()
            ?: return deniedResponse("INVALID_NDJSON_REQUEST").toString()
        val op = reqObj["op"]?.jsonPrimitive?.contentOrNull ?: ""
        if (op != OP_ACQUIRE_GIT_PROXY_GRANT) {
            return deniedResponse("UNSUPPORTED_OP").toString()
        }
        val projectUuid = reqObj["project_uuid"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: activeProjectUuidLookup()
        val host = reqObj["target_https_host"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: reqObj["host"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val repoPath = reqObj["repo_path"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: reqObj["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val action = reqObj["git_action"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: "get"
        if (action != "get") {
            return deniedResponse("UNSUPPORTED_GIT_ACTION").toString()
        }
        return runBlocking {
            acquireGitProxyGrant(
                projectUuid = projectUuid,
                targetHttpsHost = host,
                repoPath = repoPath,
            ).toString()
        }
    }

    private fun handlePeerConnection(peer: UnixAcceptedPeer) {
        try {
            if (peer.peerUid != expectedUidProvider()) {
                return
            }
            peer.setSoTimeout(SOCKET_READ_TIMEOUT_MS)
            val line = readBoundedNdjsonLine(peer.inputStream, MAX_NDJSON_FRAME_BYTES)
            val responseJson = if (line == null) {
                deniedResponse("FRAME_TOO_LARGE_OR_EOF").toString()
            } else {
                handleNdjsonLine(line)
            }
            peer.outputStream.write((responseJson + "\n").toByteArray(Charsets.UTF_8))
            peer.outputStream.flush()
        } catch (_: Throwable) {
            // Fail closed without exposing internal error details
        } finally {
            peer.close()
        }
    }

    private suspend fun awaitUserApproval(
        kind: CredentialGrantKind,
        projectUuid: String,
        credId: String,
        credLabel: String,
        targetHost: String,
        repoPath: String,
        hostkeySha256: String?,
        timeoutOverrideMs: Long? = null,
    ): Boolean {
        val effectiveTimeoutMs = (timeoutOverrideMs ?: approvalTimeoutMs).coerceAtLeast(1L)
        val now = clock.elapsedRealtime()
        val requestId = UUID.randomUUID().toString()
        val req = CredentialGrantApprovalRequest(
            requestId = requestId,
            kind = kind,
            projectUuid = projectUuid,
            credId = credId,
            credLabel = credLabel,
            targetHost = targetHost,
            repoPath = repoPath,
            hostkeySha256 = hostkeySha256,
            defaultDeny = true,
            createdAtElapsedMs = now,
            deadlineElapsedMs = now + effectiveTimeoutMs,
        )
        val deferred = CompletableDeferred<Boolean>()
        pendingApprovalsById[requestId] = PendingApprovalEntry(req, deferred)
        publishPendingApprovals()
        approvalListener?.invoke(req)

        return try {
            withTimeoutOrNull(effectiveTimeoutMs) {
                deferred.await()
            } ?: false
        } finally {
            if (pendingApprovalsById.remove(requestId) != null) {
                publishPendingApprovals()
            }
        }
    }

    private fun publishPendingApprovals() {
        _pendingApprovals.value = pendingApprovalsById.values
            .map { it.request }
            .sortedBy { it.createdAtElapsedMs }
    }

    private fun refreshActiveGrantCount() {
        val now = clock.elapsedRealtime()
        activeGitGrantsByToken.entries.removeIf { now >= it.value.expiresAtElapsedMs }
        activeSshGrantsByKey.entries.removeIf { now >= it.value.expiresAtElapsedMs }
        _activeGrantsCount.value = activeGitGrantsByToken.size + activeSshGrantsByKey.size
    }

    private fun generateProxyToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "$PROXY_TOKEN_PREFIX$hex"
    }

    private fun approvedResponse(grant: ActiveGitProxyGrant): JsonObject = buildJsonObject {
        put("v", JsonPrimitive(1))
        put("ok", JsonPrimitive(true))
        put("status", JsonPrimitive("APPROVED"))
        put("proxy_username", JsonPrimitive(PROXY_USERNAME))
        put("username", JsonPrimitive(PROXY_USERNAME))
        put("local_proxy_token", JsonPrimitive(grant.localProxyToken))
        put("password", JsonPrimitive(grant.localProxyToken))
        put("expires_at_epoch_ms", JsonPrimitive(grant.expiresAtEpochMs))
    }

    private fun deniedResponse(errorCode: String): JsonObject = buildJsonObject {
        put("v", JsonPrimitive(1))
        put("ok", JsonPrimitive(false))
        put("status", JsonPrimitive("DENIED"))
        put("error_code", JsonPrimitive(errorCode))
    }

    private data class PendingApprovalEntry(
        val request: CredentialGrantApprovalRequest,
        val decision: CompletableDeferred<Boolean>,
    )

    companion object Key : DependencyKey<HostCredentialHelperServer> {
        override val liveValue: HostCredentialHelperServer by lazy {
            HostCredentialHelperServer(
                filesDir = File(dependency(AppContext).filesDir, "openvibe"),
                catalogStore = dependency(CredentialVaultCatalogStore),
            )
        }
        override val testValue: HostCredentialHelperServer by lazy {
            HostCredentialHelperServer(
                filesDir = File(System.getProperty("java.io.tmpdir"), "openvibe-test-broker"),
                catalogStore = dependency(CredentialVaultCatalogStore),
            )
        }

        const val OP_ACQUIRE_GIT_PROXY_GRANT = "ACQUIRE_GIT_PROXY_GRANT"
        const val PROXY_USERNAME = "x-openvibe-git"
        const val PROXY_TOKEN_PREFIX = "ovgit_"
        const val CRED_TOKEN_TTL_MS: Long = 600_000L
        const val GRANT_APPROVAL_TIMEOUT_MS: Long = 1_800_000L
        const val MAX_NDJSON_FRAME_BYTES: Int = 4_096
        private const val SOCKET_READ_TIMEOUT_MS: Int = 10_000

        private fun sshGrantMapKey(projectUuid: String, credId: String): String =
            "$projectUuid::$credId"

        internal fun readBoundedNdjsonLine(input: InputStream, maxBytes: Int): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b == -1) break
                if (b == '\n'.code) {
                    return buf.toString(Charsets.UTF_8.name()).trim()
                }
                if (buf.size() >= maxBytes) {
                    return null
                }
                buf.write(b)
            }
            return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8.name()).trim()
        }
    }
}
