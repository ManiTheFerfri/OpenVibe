// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.credentials

import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.security.InMemoryTestCipherBackend
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.network.proxy.HostGitHttpProxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.BufferedSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

class M15GitSshBrokerTests {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun brokerNdjsonGrantsEnforceAllowedHosts30MinAutoDeny10MinTtlAndSoPeercred() = runBlocking {
        withTimeout(15_000) {
        val root = tempDir.newFolder("m15_broker")
        val clock = TestMonotonicClock()
        val vault = EncryptedCredentialsVault(File(root, "security/secrets.bin"), InMemoryTestCipherBackend())
        val catalog = CredentialVaultCatalogStore(File(root, "security/catalog.json"), vault, clock)

        val rawPat = "ghp_superSecretPatValueForM15Tests123456".toCharArray()
        catalog.saveGitHttpsCredential(
            label = "GitHub Work",
            username = "x-access-token",
            rawPat = rawPat,
            allowedHosts = setOf("github.com"),
        )
        // Input CharArray must be zeroed immediately after save
        assertTrue(rawPat.all { it == '\u0000' })

        val fakeServer = InMemoryUnixSocketServerFactory()
        val server = HostCredentialHelperServer(
            filesDir = root,
            catalogStore = catalog,
            clock = clock,
            socketFactory = fakeServer,
            expectedUidProvider = { 10042 },
            activeProjectUuidProvider = { "proj-m15" },
            validateUpstreamHostWithDns = false,
        )
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            // 1. Foreign UID rejected before reading NDJSON
            val foreignResp = fakeServer.sendRawRequest(
                uid = 10999,
                payload = """{"v":1,"op":"ACQUIRE_GIT_PROXY_GRANT","target_https_host":"github.com"}""" + "\n",
            )
            assertEquals("", foreignResp)

            // 2. Non-allowlisted host denied immediately without prompting
            val deniedHostResp = fakeServer.sendRawRequest(
                uid = 10042,
                payload = """{"v":1,"op":"ACQUIRE_GIT_PROXY_GRANT","target_https_host":"gitlab.com"}""" + "\n",
            )
            assertTrue(deniedHostResp.contains("\"status\":\"DENIED\""))
            assertTrue(server.pendingApprovals.value.isEmpty())

            // 3. Ungranted allowlisted host queues pending approval (Deny default, 30m timeout)
            val asyncResp = CompletableDeferred<String>()
            scope.launch {
                asyncResp.complete(
                    fakeServer.sendRawRequest(
                        uid = 10042,
                        payload = """{"v":1,"op":"ACQUIRE_GIT_PROXY_GRANT","project_uuid":"proj-m15","target_https_host":"github.com","repo_path":"org/repo.git","git_action":"get"}""" + "\n",
                    ),
                )
            }
            val pending1 = awaitPendingApproval(server)
            assertTrue(pending1.defaultDeny)
            assertEquals(1_800_000L, pending1.deadlineElapsedMs - pending1.createdAtElapsedMs)

            // Advance 30 minutes -> auto-Deny
            clock.advanceBy(1_800_000L)
            assertEquals(1, server.expireTimedOutApprovals())
            val timedOutJson = asyncResp.await()
            assertTrue(timedOutJson.contains("\"status\":\"DENIED\""))

            // 4. User approval mints 10-minute ovgit_<64Hex> local token (NEVER raw PAT)
            val asyncApproved = CompletableDeferred<String>()
            scope.launch {
                asyncApproved.complete(
                    fakeServer.sendRawRequest(
                        uid = 10042,
                        payload = """{"op":"ACQUIRE_GIT_PROXY_GRANT","host":"github.com","path":"org/repo.git"}""" + "\n",
                    ),
                )
            }
            val pending2 = awaitPendingApproval(server)
            assertTrue(server.resolveApproval(pending2.requestId, approved = true))
            val approvedJson = asyncApproved.await()
            assertTrue(approvedJson.contains("\"status\":\"APPROVED\""))
            assertTrue(approvedJson.contains("ovgit_"))
            assertFalse(approvedJson.contains("ghp_superSecretPatValueForM15Tests123456"))

            val token = Regex("""ovgit_[0-9a-f]{64}""").find(approvedJson)?.value
            assertNotNull(token)
            assertNotNull(server.validateProxyToken(token!!, "github.com"))
            assertNull(server.validateProxyToken(token, "bitbucket.org"))

            // 5. 10-min TTL boundary check
            clock.advanceBy(599_999L)
            assertNotNull(server.validateProxyToken(token, "github.com"))
            clock.advanceBy(1L)
            assertNull(server.validateProxyToken(token, "github.com"))
        } finally {
            server.stop()
            scope.cancel()
        }
        }
    }

    @Test
    fun gitHttpProxyStreamsChunkedPackfilesInjectsPatInZone1AndEnforcesInstantRevokeAll() = runBlocking {
        withTimeout(15_000) {
        val root = tempDir.newFolder("m15_git_proxy")
        val clock = TestMonotonicClock()
        val vault = EncryptedCredentialsVault(File(root, "security/secrets.bin"), InMemoryTestCipherBackend())
        val catalog = CredentialVaultCatalogStore(File(root, "security/catalog.json"), vault, clock)
        catalog.saveGitHttpsCredential(
            label = "GitHub PAT",
            username = "x-access-token",
            rawPat = "ghp_realUpstreamPat999".toCharArray(),
            allowedHosts = setOf("github.com"),
        )

        val mockUpstream = MockWebServer()
        mockUpstream.start()
        val upstreamBase = mockUpstream.url("/").toString().trimEnd('/')

        val broker = HostCredentialHelperServer(
            filesDir = root,
            catalogStore = catalog,
            clock = clock,
            socketFactory = InMemoryUnixSocketServerFactory(),
            expectedUidProvider = { 10042 },
            validateUpstreamHostWithDns = false,
        )
        val gitProxy = HostGitHttpProxy(
            credentialHelperServer = broker,
            catalogStore = catalog,
            credentialsVault = vault,
            routeBaseOverrides = mapOf("github.com" to upstreamBase),
            allowCleartextForTests = true,
            bypassSsrfForTests = true,
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val port = gitProxy.startListening(preferredPort = 0)
            val tokenDeferred = CompletableDeferred<String>()
            scope.launch {
                try {
                    val res = broker.acquireGitProxyGrant("proj-1", "github.com", "org/repo.git")
                    tokenDeferred.complete(res["local_proxy_token"]!!.jsonPrimitive.content)
                } catch (t: Throwable) {
                    tokenDeferred.completeExceptionally(t)
                }
            }
            val req = awaitPendingApproval(broker)
            broker.resolveApproval(req.requestId, true)
            val localToken = tokenDeferred.await()

            mockUpstream.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/x-git-receive-pack-result")
                    .setBody("PACK-OK"),
            )

            val client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val packPayload = ByteArray(192 * 1024) { (it % 251).toByte() }
            val chunkedBody = object : RequestBody() {
                override fun contentType() = "application/x-git-receive-pack-request".toMediaType()
                override fun writeTo(sink: BufferedSink) {
                    sink.write(packPayload)
                }
            }
            val basicAuth = "Basic " + Base64.getEncoder().encodeToString("x-openvibe-git:$localToken".toByteArray())
            val httpReq = Request.Builder()
                .url("http://127.0.0.1:$port/https/github.com/org/repo.git/git-receive-pack")
                .header("Authorization", basicAuth)
                .post(chunkedBody)
                .build()

            client.newCall(httpReq).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body.string()
                assertEquals("PACK-OK", body)
                assertFalse(body.contains("ghp_realUpstreamPat999"))
            }

            val recorded = mockUpstream.takeRequest(2, TimeUnit.SECONDS)!!
            val expectedUpstreamAuth = "Basic " + Base64.getEncoder().encodeToString("x-access-token:ghp_realUpstreamPat999".toByteArray())
            assertEquals(expectedUpstreamAuth, recorded.getHeader("Authorization"))
            assertEquals("/org/repo.git/git-receive-pack", recorded.path)
            assertEquals(packPayload.size.toLong(), recorded.bodySize)

            // Instant Revoke All Grants -> immediate 401 Unauthorized on next call
            broker.revokeAllGrants()
            assertEquals(0, broker.activeGrantsCount.value)
            val afterRevokeReq = Request.Builder()
                .url("http://127.0.0.1:$port/https/github.com/org/repo.git/info/refs?service=git-upload-pack")
                .header("Authorization", basicAuth)
                .get()
                .build()
            client.newCall(afterRevokeReq).execute().use { resp ->
                assertEquals(401, resp.code)
            }
            gitProxy.stop()
            val restartedPort = gitProxy.startListening(preferredPort = 0)
            assertTrue(restartedPort > 0)
        } finally {
            gitProxy.stop()
            broker.stop()
            mockUpstream.shutdown()
            scope.cancel()
        }
        }
    }

    @Test
    fun sshAgentBridgePerformsEcdsaP256SigningSessionBindAndRevokeAll() = runBlocking {
        withTimeout(15_000) {
        val root = tempDir.newFolder("m15_ssh")
        val clock = TestMonotonicClock()
        val vault = EncryptedCredentialsVault(File(root, "security/secrets.bin"), InMemoryTestCipherBackend())
        val catalog = CredentialVaultCatalogStore(File(root, "security/catalog.json"), vault, clock)
        val record = catalog.generateSshP256Credential(
            label = "device-p256",
            allowedHosts = setOf("github.com"),
        )
        assertTrue(record.openSshAuthorizedKeyLine().startsWith("ecdsa-sha2-nistp256 "))
        assertTrue(record.publicKeyFingerprintSha256.startsWith("SHA256:"))

        val broker = HostCredentialHelperServer(
            filesDir = root,
            catalogStore = catalog,
            clock = clock,
            socketFactory = InMemoryUnixSocketServerFactory(),
            expectedUidProvider = { 10042 },
            activeProjectUuidProvider = { "proj-ssh" },
        )
        val agent = SshAgentBridgeServer(
            filesDir = root,
            catalogStore = catalog,
            credentialHelperServer = broker,
            socketFactory = InMemoryUnixSocketServerFactory(),
            expectedUidProvider = { 10042 },
            activeProjectUuidProvider = { "proj-ssh" },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            val session = SshAgentBridgeServer.SessionState()

            // 1. SSH_AGENTC_REQUEST_IDENTITIES (11) -> SSH_AGENT_IDENTITIES_ANSWER (12) public key only
            val idResp = agent.processPacket(byteArrayOf(SshAgentBridgeServer.SSH_AGENTC_REQUEST_IDENTITIES), session)
            assertEquals(SshAgentBridgeServer.SSH_AGENT_IDENTITIES_ANSWER, idResp[0])
            val idBuf = ByteBuffer.wrap(idResp, 1, idResp.size - 1)
            assertEquals(1, idBuf.int)
            val returnedKeyBlob = SshAgentBridgeServer.readSshString(idBuf)!!
            assertEquals(record.publicKeySshWireBase64, Base64.getEncoder().encodeToString(returnedKeyBlob))

            // 2. SSH_AGENTC_EXTENSION (27) session-bind@openssh.com -> SSH_AGENT_SUCCESS (6)
            val hostKeyA = "ssh-hostkey-A".toByteArray()
            val bindExtOut = ByteArrayOutputStream().apply {
                write(SshAgentBridgeServer.SSH_AGENTC_EXTENSION.toInt())
                CredentialVaultCatalogStore.writeSshString(this, SshAgentBridgeServer.EXTENSION_SESSION_BIND.toByteArray())
                CredentialVaultCatalogStore.writeSshString(this, hostKeyA)
                CredentialVaultCatalogStore.writeSshString(this, "sess-1".toByteArray())
                CredentialVaultCatalogStore.writeSshString(this, "sig".toByteArray())
                write(0)
            }
            val bindResp = agent.processPacket(bindExtOut.toByteArray(), session)
            assertEquals(SshAgentBridgeServer.SSH_AGENT_SUCCESS, bindResp[0])
            assertEquals(CredentialVaultCatalogStore.computeOpenSshSha256Fingerprint(hostKeyA), session.boundHostkeySha256)

            // 3. SSH_AGENTC_SIGN_REQUEST (13) triggers approval and returns valid RFC 5656 ECDSA P-256 signature
            val challenge = "openssh-auth-challenge-bytes-m15".toByteArray()
            val signReqBytes = ByteArrayOutputStream().apply {
                write(SshAgentBridgeServer.SSH_AGENTC_SIGN_REQUEST.toInt())
                CredentialVaultCatalogStore.writeSshString(this, returnedKeyBlob)
                CredentialVaultCatalogStore.writeSshString(this, challenge)
                CredentialVaultCatalogStore.writeUint32(this, 0)
            }.toByteArray()

            val signRespDeferred = CompletableDeferred<ByteArray>()
            scope.launch {
                signRespDeferred.complete(agent.processPacket(signReqBytes, session))
            }
            val sshApproval = awaitPendingApproval(broker)
            assertEquals(CredentialGrantKind.SSH_SIGNING, sshApproval.kind)
            assertEquals(session.boundHostkeySha256, sshApproval.hostkeySha256)
            broker.resolveApproval(sshApproval.requestId, true)

            val signResp = signRespDeferred.await()
            assertEquals(SshAgentBridgeServer.SSH_AGENT_SIGN_RESPONSE, signResp[0])
            val sigBuf = ByteBuffer.wrap(signResp, 1, signResp.size - 1)
            val fullSigBlob = SshAgentBridgeServer.readSshString(sigBuf)!!
            val parsedSigBuf = ByteBuffer.wrap(fullSigBlob)
            assertEquals("ecdsa-sha2-nistp256", String(SshAgentBridgeServer.readSshString(parsedSigBuf)!!))
            val rsBlob = ByteBuffer.wrap(SshAgentBridgeServer.readSshString(parsedSigBuf)!!)
            val r = BigInteger(1, SshAgentBridgeServer.readSshString(rsBlob)!!)
            val s = BigInteger(1, SshAgentBridgeServer.readSshString(rsBlob)!!)

            // Verify cryptographic signature using the public key only
            val pubKey = decodeSshP256PublicKey(returnedKeyBlob)
            val derSig = encodeDerEcdsaSignature(r, s)
            val verifier = Signature.getInstance("SHA256withECDSA").apply {
                initVerify(pubKey)
                update(challenge)
            }
            assertTrue("RFC 5656 SSH P-256 signature must verify", verifier.verify(derSig))

            // 4. Mismatched bound hostkey triggers re-approval -> deny returns SSH_AGENT_FAILURE (5)
            val sessionB = SshAgentBridgeServer.SessionState().apply {
                boundHostkeySha256 = "SHA256:different-hostkey"
            }
            val deniedSignDeferred = CompletableDeferred<ByteArray>()
            scope.launch {
                deniedSignDeferred.complete(agent.processPacket(signReqBytes, sessionB))
            }
            val rePrompt = awaitPendingApproval(broker)
            broker.resolveApproval(rePrompt.requestId, false)
            assertEquals(SshAgentBridgeServer.SSH_AGENT_FAILURE, deniedSignDeferred.await()[0])

            // 5. Revoke All clears active SSH grant -> subsequent sign request fails when denied
            broker.revokeAllGrants()
            val revokedSignDeferred = CompletableDeferred<ByteArray>()
            scope.launch {
                revokedSignDeferred.complete(agent.processPacket(signReqBytes, session))
            }
            val afterRevokePrompt = awaitPendingApproval(broker)
            broker.resolveApproval(afterRevokePrompt.requestId, false)
            assertEquals(SshAgentBridgeServer.SSH_AGENT_FAILURE, revokedSignDeferred.await()[0])
        } finally {
            agent.stop()
            broker.stop()
            scope.cancel()
        }
        }
    }

    private suspend fun awaitPendingApproval(server: HostCredentialHelperServer): CredentialGrantApprovalRequest {
        repeat(100) {
            val list = server.pendingApprovals.value
            if (list.isNotEmpty()) return list.first()
            kotlinx.coroutines.delay(15)
        }
        throw AssertionError("Timed out waiting for pending credential approval")
    }

    private fun decodeSshP256PublicKey(blob: ByteArray): ECPublicKey {
        val buf = ByteBuffer.wrap(blob)
        SshAgentBridgeServer.readSshString(buf)!! // algo
        SshAgentBridgeServer.readSshString(buf)!! // curve
        val q = SshAgentBridgeServer.readSshString(buf)!!
        require(q.size == 65 && q[0] == 0x04.toByte())
        val x = BigInteger(1, q.copyOfRange(1, 33))
        val y = BigInteger(1, q.copyOfRange(33, 65))
        val kpg = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val params = (kpg.generateKeyPair().public as ECPublicKey).params
        val kf = KeyFactory.getInstance("EC")
        return kf.generatePublic(java.security.spec.ECPublicKeySpec(java.security.spec.ECPoint(x, y), params)) as ECPublicKey
    }

    private fun encodeDerEcdsaSignature(r: BigInteger, s: BigInteger): ByteArray {
        val rb = r.toByteArray()
        val sb = s.toByteArray()
        val bodyLen = 2 + rb.size + 2 + sb.size
        val out = ByteArrayOutputStream()
        out.write(0x30)
        out.write(bodyLen)
        out.write(0x02)
        out.write(rb.size)
        out.write(rb)
        out.write(0x02)
        out.write(sb.size)
        out.write(sb)
        return out.toByteArray()
    }

    private class InMemoryUnixSocketServerFactory : UnixSocketServerFactory {
        private val queue = ArrayBlockingQueue<UnixAcceptedPeer>(16)

        override fun bind(socketFile: File, expectedUid: Int): UnixSocketServerBinding {
            socketFile.parentFile?.mkdirs()
            socketFile.writeText("mock-unix-sock")
            return object : UnixSocketServerBinding {
                override fun accept(): UnixAcceptedPeer = queue.take()
                override fun close() {
                    socketFile.delete()
                }
            }
        }

        fun sendRawRequest(uid: Int, payload: String): String {
            val clientIn = ByteArrayInputStream(payload.toByteArray(Charsets.UTF_8))
            val clientOut = ByteArrayOutputStream()
            val done = java.util.concurrent.CountDownLatch(1)
            queue.put(
                object : UnixAcceptedPeer {
                    override val peerUid: Int = uid
                    override val inputStream: InputStream = clientIn
                    override val outputStream: OutputStream = clientOut
                    override fun setSoTimeout(timeoutMs: Int) {}
                    override fun close() {
                        done.countDown()
                    }
                },
            )
            assertTrue("Timed out waiting for mock unix peer handling", done.await(5, TimeUnit.SECONDS))
            return clientOut.toString(Charsets.UTF_8.name())
        }
    }
}
