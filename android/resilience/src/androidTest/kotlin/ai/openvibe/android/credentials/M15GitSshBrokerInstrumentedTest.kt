// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.credentials

import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.network.proxy.HostGitHttpProxy
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class M15GitSshBrokerInstrumentedTest {

    @Test
    fun androidKeystoreBrokerProxyAndConscryptEcdsaP256SshAgentWorkOverRealAfUnixSockets() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m15").apply {
            deleteRecursively()
            mkdirs()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val vault = EncryptedCredentialsVault(
            vaultFile = File(testRoot, "security/openvibe_secrets.bin"),
            cipherBackend = AndroidKeyStoreCipherBackend(),
        )
        val catalog = CredentialVaultCatalogStore(
            catalogFile = File(testRoot, "security/cred_catalog.json"),
            vault = vault,
        )
        catalog.saveGitHttpsCredential(
            label = "AVD GitHub",
            username = "x-access-token",
            rawPat = "ghp_avdKeystorePat_Secret123".toCharArray(),
            allowedHosts = setOf("github.com"),
        )
        val sshRecord = catalog.generateSshP256Credential(
            label = "avd-p256",
            allowedHosts = setOf("github.com"),
        )

        val observedUpstreamAuth = AtomicReference<String?>()
        val fakeUpstream = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val upstreamAcceptThread = Thread {
            while (!fakeUpstream.isClosed) {
                try {
                    fakeUpstream.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            if (line!!.isEmpty()) break
                            if (line!!.startsWith("Authorization:", ignoreCase = true)) {
                                observedUpstreamAuth.set(line!!.substringAfter(':').trim())
                            }
                        }
                        val resp = "HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: close\r\n\r\nGIT-200"
                        sock.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                        sock.getOutputStream().flush()
                    }
                } catch (_: Throwable) {
                    if (fakeUpstream.isClosed) break
                }
            }
        }.apply { isDaemon = true; start() }

        val broker = HostCredentialHelperServer(
            filesDir = testRoot,
            catalogStore = catalog,
        )
        val sshAgent = SshAgentBridgeServer(
            filesDir = testRoot,
            catalogStore = catalog,
            credentialHelperServer = broker,
        )
        val gitProxy = HostGitHttpProxy(
            credentialHelperServer = broker,
            catalogStore = catalog,
            credentialsVault = vault,
            routeBaseOverrides = mapOf("github.com" to "http://127.0.0.1:${fakeUpstream.localPort}"),
            allowCleartextForTests = true,
            bypassSsrfForTests = true,
        )

        try {
            val brokerSock = broker.start()
            val sshSock = sshAgent.start()
            val gitPort = gitProxy.startListening(preferredPort = 0)

            assertTrue(brokerSock.exists())
            assertTrue(sshSock.exists())
            // Verify 0600 permissions
            assertEquals(384, Os.stat(brokerSock.absolutePath).st_mode and 511)
            assertEquals(384, Os.stat(sshSock.absolutePath).st_mode and 511)

            // 1. Connect real AF_UNIX LocalSocket to broker.sock and acquire 10-min ovgit_... token
            val brokerRespDeferred = CompletableDeferred<String>()
            scope.launch {
                LocalSocket(LocalSocket.SOCKET_STREAM).use { client ->
                    client.connect(LocalSocketAddress(brokerSock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                    client.outputStream.write(
                        """{"v":1,"op":"ACQUIRE_GIT_PROXY_GRANT","target_https_host":"github.com","repo_path":"ManiTheFerfri/OpenVibe.git"}"""
                            .plus("\n").toByteArray(Charsets.UTF_8),
                    )
                    client.outputStream.flush()
                    val respLine = BufferedReader(InputStreamReader(client.inputStream)).readLine()
                    brokerRespDeferred.complete(respLine ?: "")
                }
            }
            val gitApproval = awaitPending(broker)
            broker.resolveApproval(gitApproval.requestId, true)
            val brokerJson = brokerRespDeferred.await()
            assertTrue("Expected ovgit_ token in $brokerJson", brokerJson.contains("ovgit_"))
            assertFalse(brokerJson.contains("ghp_avdKeystorePat_Secret123"))

            val token = Regex("""ovgit_[0-9a-f]{64}""").find(brokerJson)!!.value
            val client = OkHttpClient()
            val basicHeader = "Basic " + Base64.getEncoder().encodeToString("x-openvibe-git:$token".toByteArray())
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$gitPort/https/github.com/ManiTheFerfri/OpenVibe.git/info/refs?service=git-upload-pack")
                    .header("Authorization", basicHeader)
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("GIT-200", resp.body?.string())
            }
            val expectedPatAuth = "Basic " + Base64.getEncoder().encodeToString("x-access-token:ghp_avdKeystorePat_Secret123".toByteArray())
            assertEquals(expectedPatAuth, observedUpstreamAuth.get())

            // 2. Connect real AF_UNIX LocalSocket to ssh-agent.sock on Conscrypt (API 33 + 35)
            val sshSignVerified = CompletableDeferred<Boolean>()
            scope.launch {
                LocalSocket(LocalSocket.SOCKET_STREAM).use { sshClient ->
                    sshClient.connect(LocalSocketAddress(sshSock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                    // Identities
                    SshAgentBridgeServer.writePacket(sshClient.outputStream, byteArrayOf(SshAgentBridgeServer.SSH_AGENTC_REQUEST_IDENTITIES))
                    val idAns = SshAgentBridgeServer.readPacket(sshClient.inputStream)!!
                    assertEquals(SshAgentBridgeServer.SSH_AGENT_IDENTITIES_ANSWER, idAns[0])

                    // Sign request
                    val keyBlob = Base64.getDecoder().decode(sshRecord.publicKeySshWireBase64)
                    val challenge = "android-conscrypt-p256-challenge".toByteArray()
                    val signReq = ByteArrayOutputStream().apply {
                        write(SshAgentBridgeServer.SSH_AGENTC_SIGN_REQUEST.toInt())
                        CredentialVaultCatalogStore.writeSshString(this, keyBlob)
                        CredentialVaultCatalogStore.writeSshString(this, challenge)
                        CredentialVaultCatalogStore.writeUint32(this, 0)
                    }.toByteArray()
                    SshAgentBridgeServer.writePacket(sshClient.outputStream, signReq)
                    val signResp = SshAgentBridgeServer.readPacket(sshClient.inputStream)!!
                    assertEquals(SshAgentBridgeServer.SSH_AGENT_SIGN_RESPONSE, signResp[0])

                    val outer = ByteBuffer.wrap(signResp, 1, signResp.size - 1)
                    val sigBlob = SshAgentBridgeServer.readSshString(outer)!!
                    val inner = ByteBuffer.wrap(sigBlob)
                    assertEquals("ecdsa-sha2-nistp256", String(SshAgentBridgeServer.readSshString(inner)!!))
                    val rsBuf = ByteBuffer.wrap(SshAgentBridgeServer.readSshString(inner)!!)
                    val r = java.math.BigInteger(1, SshAgentBridgeServer.readSshString(rsBuf)!!)
                    val s = java.math.BigInteger(1, SshAgentBridgeServer.readSshString(rsBuf)!!)

                    val rb = r.toByteArray()
                    val sb = s.toByteArray()
                    val der = ByteArrayOutputStream().apply {
                        write(0x30)
                        write(2 + rb.size + 2 + sb.size)
                        write(0x02)
                        write(rb.size)
                        write(rb)
                        write(0x02)
                        write(sb.size)
                        write(sb)
                    }.toByteArray()

                    val kbBuf = ByteBuffer.wrap(keyBlob)
                    SshAgentBridgeServer.readSshString(kbBuf)!!
                    SshAgentBridgeServer.readSshString(kbBuf)!!
                    val q = SshAgentBridgeServer.readSshString(kbBuf)!!
                    val x = java.math.BigInteger(1, q.copyOfRange(1, 33))
                    val y = java.math.BigInteger(1, q.copyOfRange(33, 65))
                    val params = (KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().public as ECPublicKey).params
                    val pub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
                    val ok = Signature.getInstance("SHA256withECDSA").run {
                        initVerify(pub)
                        update(challenge)
                        verify(der)
                    }
                    sshSignVerified.complete(ok)
                }
            }
            val sshApproval = awaitPending(broker)
            broker.resolveApproval(sshApproval.requestId, true)
            assertTrue("Native Conscrypt ECDSA P-256 SSH signing must verify", sshSignVerified.await())

            // 3. Revoke All immediately returns 401
            broker.revokeAllGrants()
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$gitPort/https/github.com/ManiTheFerfri/OpenVibe.git/info/refs?service=git-upload-pack")
                    .header("Authorization", basicHeader)
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(401, resp.code)
            }
        } finally {
            gitProxy.stop()
            sshAgent.stop()
            broker.stop()
            runCatching { fakeUpstream.close() }
            upstreamAcceptThread.interrupt()
            scope.cancel()
        }
    }

    private suspend fun awaitPending(broker: HostCredentialHelperServer): CredentialGrantApprovalRequest {
        repeat(100) {
            val list = broker.pendingApprovals.value
            if (list.isNotEmpty()) return list.first()
            delay(20)
        }
        throw AssertionError("Timed out waiting for pending approval on AVD")
    }
}
