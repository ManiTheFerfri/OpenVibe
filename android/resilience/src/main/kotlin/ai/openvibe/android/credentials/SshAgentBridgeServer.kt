// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.credentials

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.Signature
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zone-1 RFC `draft-miller-ssh-agent` bridge listening on `<filesDir>/runtime/cred_broker/ssh-agent.sock`
 * (`0600` + `SO_PEERCRED`).
 *
 * Implements:
 * - `SSH_AGENTC_REQUEST_IDENTITIES` (`11`) -> `SSH_AGENT_IDENTITIES_ANSWER` (`12`, public keys only).
 * - `SSH_AGENTC_EXTENSION` (`27`) supporting `session-bind@openssh.com` -> records verified server
 *   hostkey SHA-256 fingerprint on the connection session (`SSH_AGENT_SUCCESS` `6`).
 * - `SSH_AGENTC_SIGN_REQUEST` (`13`) -> enforces time-scoped `(project_uuid, cred_id)` grant
 *   (`10 min` TTL, revocable via Revoke All) + bound hostkey fingerprint, signs inside Zone-1 memory
 *   using native platform JCA **ECDSA P-256 (`SHA256withECDSA`)** (never Ed25519), and emits
 *   RFC 5656 `ecdsa-sha2-nistp256` `SSH_AGENT_SIGN_RESPONSE` (`14`).
 */
class SshAgentBridgeServer(
    private val filesDir: File,
    private val catalogStore: CredentialVaultCatalogStore,
    private val credentialHelperServer: HostCredentialHelperServer,
    private val socketFactory: UnixSocketServerFactory = AndroidLocalUnixSocketServerFactory,
    private val expectedUidProvider: () -> Int = AndroidLocalUnixSocketServerFactory::defaultUid,
    private val activeProjectUuidProvider: () -> String = { "default-project" },
) {
    private val running = AtomicBoolean(false)
    private var serverBinding: UnixSocketServerBinding? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null
    private val approvalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeApprovalJobs = ConcurrentHashMap.newKeySet<Job>()

    @Volatile
    var activeProjectUuidLookup: () -> String = activeProjectUuidProvider

    val socketFile: File
        get() = File(filesDir, "runtime/cred_broker/ssh-agent.sock")

    fun start(): File {
        synchronized(this) {
            if (running.get()) return socketFile
            val target = socketFile
            val binding = socketFactory.bind(target, expectedUidProvider())
            serverBinding = binding
            running.set(true)

            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "openvibe-ssh-agent-worker").apply { isDaemon = true }
            }
            workerPool = pool
            acceptThread = Thread({
                while (running.get()) {
                    try {
                        val peer = binding.accept()
                        pool.submit { handlePeer(peer) }
                    } catch (_: IOException) {
                        if (!running.get()) break
                    } catch (_: Throwable) {
                        if (!running.get()) break
                    }
                }
            }, "openvibe-ssh-agent-accept").apply {
                isDaemon = true
                start()
            }
            return target
        }
    }

    fun stop() {
        synchronized(this) {
            if (!running.getAndSet(false)) return
            val jobs = activeApprovalJobs.toList()
            activeApprovalJobs.clear()
            jobs.forEach { it.cancel() }
            runCatching { serverBinding?.close() }
            serverBinding = null
            acceptThread?.interrupt()
            acceptThread = null
            workerPool?.shutdownNow()
            workerPool = null
        }
    }

    internal class SessionState {
        var boundHostkeySha256: String? = null
    }

    internal fun processPacket(packetPayload: ByteArray, session: SessionState): ByteArray {
        if (packetPayload.isEmpty()) {
            return byteArrayOf(SSH_AGENT_FAILURE)
        }
        val msgType = packetPayload[0]
        val buf = ByteBuffer.wrap(packetPayload, 1, packetPayload.size - 1)
        return when (msgType) {
            SSH_AGENTC_REQUEST_IDENTITIES -> handleRequestIdentities()
            SSH_AGENTC_EXTENSION -> handleExtension(buf, session)
            SSH_AGENTC_SIGN_REQUEST -> handleSignRequest(buf, session)
            else -> byteArrayOf(SSH_AGENT_FAILURE)
        }
    }

    private fun handleRequestIdentities(): ByteArray {
        val records = catalogStore.catalog.value.sshCredentials
        val out = ByteArrayOutputStream()
        out.write(SSH_AGENT_IDENTITIES_ANSWER.toInt())
        CredentialVaultCatalogStore.writeUint32(out, records.size)
        for (record in records) {
            val blob = java.util.Base64.getDecoder().decode(record.publicKeySshWireBase64)
            CredentialVaultCatalogStore.writeSshString(out, blob)
            CredentialVaultCatalogStore.writeSshString(out, record.label.toByteArray(Charsets.UTF_8))
        }
        return out.toByteArray()
    }

    private fun handleExtension(buf: ByteBuffer, session: SessionState): ByteArray {
        val extNameBytes = readSshString(buf) ?: return byteArrayOf(SSH_AGENT_FAILURE)
        val extName = String(extNameBytes, Charsets.UTF_8)
        if (extName != EXTENSION_SESSION_BIND) {
            return byteArrayOf(SSH_AGENT_FAILURE)
        }
        val hostkeyBlob = readSshString(buf) ?: return byteArrayOf(SSH_AGENT_FAILURE)
        // Consume session_id, signature, and is_forwarding when present per PROTOCOL.agent
        if (buf.hasRemaining()) {
            readSshString(buf) ?: return byteArrayOf(SSH_AGENT_FAILURE)
        }
        if (buf.hasRemaining()) {
            readSshString(buf) ?: return byteArrayOf(SSH_AGENT_FAILURE)
        }
        if (buf.hasRemaining()) {
            buf.get()
        }
        session.boundHostkeySha256 = CredentialVaultCatalogStore.computeOpenSshSha256Fingerprint(hostkeyBlob)
        return byteArrayOf(SSH_AGENT_SUCCESS)
    }

    private fun handleSignRequest(buf: ByteBuffer, session: SessionState): ByteArray {
        val keyBlob = readSshString(buf) ?: return byteArrayOf(SSH_AGENT_FAILURE)
        val dataToSign = readSshString(buf) ?: return byteArrayOf(SSH_AGENT_FAILURE)
        if (buf.remaining() < 4) return byteArrayOf(SSH_AGENT_FAILURE)
        buf.int // flags

        val record = catalogStore.findSshCredentialByWireBlob(keyBlob) ?: return byteArrayOf(SSH_AGENT_FAILURE)
        val granted = awaitSshGrantCancellable(
            projectUuid = activeProjectUuidLookup(),
            record = record,
            boundHostkeySha256 = session.boundHostkeySha256,
        )
        if (!granted) {
            return byteArrayOf(SSH_AGENT_FAILURE)
        }

        val privateKey = runBlocking { catalogStore.loadSshPrivateKey(record) }
            ?: return byteArrayOf(SSH_AGENT_FAILURE)

        val derSig = runCatching {
            Signature.getInstance("SHA256withECDSA").run {
                initSign(privateKey)
                update(dataToSign)
                sign()
            }
        }.getOrNull() ?: return byteArrayOf(SSH_AGENT_FAILURE)

        val sshSigBlob = encodeDerEcdsaSignatureToSshBlob(derSig) ?: return byteArrayOf(SSH_AGENT_FAILURE)
        val out = ByteArrayOutputStream()
        out.write(SSH_AGENT_SIGN_RESPONSE.toInt())
        CredentialVaultCatalogStore.writeSshString(out, sshSigBlob)
        return out.toByteArray()
    }

    private fun awaitSshGrantCancellable(
        projectUuid: String,
        record: SshP256CredentialRecord,
        boundHostkeySha256: String?,
    ): Boolean {
        val future = CompletableFuture<Boolean>()
        val job = approvalScope.launch {
            try {
                val ok = credentialHelperServer.acquireOrCheckSshGrant(
                    projectUuid = projectUuid,
                    record = record,
                    boundHostkeySha256 = boundHostkeySha256,
                    timeoutOverrideMs = SSH_SIGN_APPROVAL_TIMEOUT_MS,
                )
                future.complete(ok)
            } catch (t: Throwable) {
                future.complete(false)
            }
        }
        activeApprovalJobs.add(job)
        return try {
            future.get(SSH_SIGN_APPROVAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            job.cancel()
            false
        } catch (_: TimeoutException) {
            job.cancel()
            false
        } catch (_: Throwable) {
            job.cancel()
            false
        } finally {
            activeApprovalJobs.remove(job)
            if (!future.isDone) {
                job.cancel()
            }
        }
    }

    private fun handlePeer(peer: UnixAcceptedPeer) {
        try {
            if (peer.peerUid != expectedUidProvider()) return
            peer.setSoTimeout(SSH_SOCKET_READ_TIMEOUT_MS)
            val session = SessionState()
            while (running.get()) {
                val reqPayload = readPacket(peer.inputStream) ?: break
                val respPayload = processPacket(reqPayload, session)
                writePacket(peer.outputStream, respPayload)
            }
        } catch (_: Throwable) {
            // Connection closed or protocol error
        } finally {
            peer.close()
        }
    }

    companion object Key : DependencyKey<SshAgentBridgeServer> {
        override val liveValue: SshAgentBridgeServer by lazy {
            SshAgentBridgeServer(
                filesDir = File(dependency(AppContext).filesDir, "openvibe"),
                catalogStore = dependency(CredentialVaultCatalogStore),
                credentialHelperServer = dependency(HostCredentialHelperServer),
            )
        }
        override val testValue: SshAgentBridgeServer by lazy {
            SshAgentBridgeServer(
                filesDir = File(System.getProperty("java.io.tmpdir"), "openvibe-test-ssh"),
                catalogStore = dependency(CredentialVaultCatalogStore),
                credentialHelperServer = dependency(HostCredentialHelperServer),
            )
        }

        const val SSH_AGENT_FAILURE: Byte = 5
        const val SSH_AGENT_SUCCESS: Byte = 6
        const val SSH_AGENTC_REQUEST_IDENTITIES: Byte = 11
        const val SSH_AGENT_IDENTITIES_ANSWER: Byte = 12
        const val SSH_AGENTC_SIGN_REQUEST: Byte = 13
        const val SSH_AGENT_SIGN_RESPONSE: Byte = 14
        const val SSH_AGENTC_EXTENSION: Byte = 27
        const val EXTENSION_SESSION_BIND = "session-bind@openssh.com"
        const val MAX_SSH_AGENT_PACKET_BYTES: Int = 256 * 1024
        const val SSH_SOCKET_READ_TIMEOUT_MS: Int = 30_000
        const val SSH_SIGN_APPROVAL_TIMEOUT_MS: Long = 30_000L

        fun readPacket(input: InputStream): ByteArray? {
            val lenBuf = ByteArray(4)
            var total = 0
            while (total < 4) {
                val r = input.read(lenBuf, total, 4 - total)
                if (r < 0) {
                    return if (total == 0) null else throw EOFException("Truncated SSH agent packet length")
                }
                total += r
            }
            val length = ByteBuffer.wrap(lenBuf).int
            if (length <= 0 || length > MAX_SSH_AGENT_PACKET_BYTES) {
                throw IOException("Invalid SSH agent packet length: $length")
            }
            val payload = ByteArray(length)
            var offset = 0
            while (offset < length) {
                val r = input.read(payload, offset, length - offset)
                if (r < 0) throw EOFException("Truncated SSH agent packet payload")
                offset += r
            }
            return payload
        }

        fun writePacket(output: OutputStream, payload: ByteArray) {
            val lenBuf = ByteBuffer.allocate(4).putInt(payload.size).array()
            output.write(lenBuf)
            output.write(payload)
            output.flush()
        }

        internal fun readSshString(buf: ByteBuffer): ByteArray? {
            if (buf.remaining() < 4) return null
            val len = buf.int
            if (len < 0 || len > buf.remaining()) return null
            return ByteArray(len).also { buf.get(it) }
        }

        /**
         * Converts ASN.1 DER `SEQUENCE { INTEGER r, INTEGER s }` from `SHA256withECDSA`
         * into RFC 5656 `ssh-string("ecdsa-sha2-nistp256") + ssh-string(mpint(r) + mpint(s))`.
         */
        fun encodeDerEcdsaSignatureToSshBlob(derSignature: ByteArray): ByteArray? {
            val (r, s) = parseDerEcdsaPair(derSignature) ?: return null
            val rsOut = ByteArrayOutputStream()
            writeMpint(rsOut, r)
            writeMpint(rsOut, s)

            val out = ByteArrayOutputStream()
            CredentialVaultCatalogStore.writeSshString(
                out,
                SshP256CredentialRecord.SSH_ECDSA_P256_KEY_TYPE.toByteArray(Charsets.US_ASCII),
            )
            CredentialVaultCatalogStore.writeSshString(out, rsOut.toByteArray())
            return out.toByteArray()
        }

        internal fun parseDerEcdsaPair(der: ByteArray): Pair<BigInteger, BigInteger>? {
            if (der.size < 8 || der[0] != 0x30.toByte()) return null
            var idx = 1
            val seqLenByte = der[idx++].toInt() and 0xFF
            if ((seqLenByte and 0x80) != 0) {
                val lenBytes = seqLenByte and 0x7F
                if (lenBytes <= 0 || idx + lenBytes > der.size) return null
                idx += lenBytes
            }
            if (idx >= der.size || der[idx++] != 0x02.toByte()) return null
            val rLen = der[idx++].toInt() and 0xFF
            if (rLen <= 0 || idx + rLen > der.size) return null
            val r = BigInteger(1, der.copyOfRange(idx, idx + rLen))
            idx += rLen

            if (idx >= der.size || der[idx++] != 0x02.toByte()) return null
            val sLen = der[idx++].toInt() and 0xFF
            if (sLen <= 0 || idx + sLen > der.size) return null
            val s = BigInteger(1, der.copyOfRange(idx, idx + sLen))
            return r to s
        }

        private fun writeMpint(out: ByteArrayOutputStream, value: BigInteger) {
            if (value == BigInteger.ZERO) {
                CredentialVaultCatalogStore.writeUint32(out, 0)
            } else {
                CredentialVaultCatalogStore.writeSshString(out, value.toByteArray())
            }
        }
    }
}
