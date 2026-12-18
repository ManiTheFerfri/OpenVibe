// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.network.proxy

import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.security.VaultCipherBackend
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.CRC32

@Serializable
data class FrozenRequestSnapshotPayload(
    @SerialName("schema_version")
    val schemaVersion: Int = 3,
    @SerialName("turn_uuid")
    val turnUuid: String,
    @SerialName("project_uuid")
    val projectUuid: String,
    @SerialName("provider_proxy_slug")
    val providerProxySlug: String,
    @SerialName("method")
    val method: String,
    @SerialName("relative_path")
    val relativePath: String,
    @SerialName("canonical_request_body_sha256")
    val canonicalRequestBodySha256: String,
    @SerialName("redacted_headers")
    val redactedHeaders: Map<String, String>,
    @SerialName("canonical_body_b64")
    val canonicalBodyBase64: String,
)

@Serializable
data class ToolCallDispatchedWalPayload(
    @SerialName("step_index")
    val stepIndex: Int,
    @SerialName("tool_call_id")
    val toolCallId: String,
    @SerialName("tool_name")
    val toolName: String,
    @SerialName("idempotency_class")
    val idempotencyClass: String,
    @SerialName("target_relative_paths")
    val targetRelativePaths: List<String>,
    @SerialName("pre_tool_file_hashes")
    val preToolFileHashes: Map<String, String>,
    @SerialName("undo_backup_created")
    val undoBackupCreated: Boolean,
    @SerialName("sanitized_tool_arguments_json")
    val sanitizedToolArgumentsJson: String,
)

data class PreFlushRecordResult(
    val undoBackupCreated: Boolean,
    val backedUpFiles: List<File>,
    val walFile: File,
    val skippedReason: String? = null,
)

/**
 * Seals encrypted `frozen_request.snapshot` payloads (`[0x03][12B IV][AES-256-GCM Ciphertext + 16B Tag]`)
 * with zero plaintext API keys or prompts on disk (`TC-37`).
 */
class FrozenRequestSnapshotSealer(
    private val filesDir: File,
    private val cipherBackend: VaultCipherBackend = AndroidKeyStoreCipherBackend(),
    private val keyAlias: String = EncryptedCredentialsVault.MASTER_KEY_ALIAS,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun snapshotFile(projectUuid: String): File =
        File(File(File(filesDir, "snapshots"), projectUuid), "frozen_request.snapshot")

    fun sealSnapshot(payload: FrozenRequestSnapshotPayload): File {
        val redacted = payload.redactedHeaders.mapValues { (k, v) ->
            if (SENSITIVE_HEADER_KEYS.any { k.equals(it, ignoreCase = true) }) "[REDACTED]"
            else SseToolCallParser.redactSecrets(v)
        }
        val cleanPayload = payload.copy(redactedHeaders = redacted)
        val plainBytes = json.encodeToString(FrozenRequestSnapshotPayload.serializer(), cleanPayload)
            .toByteArray(Charsets.UTF_8)
        val aad = "${payload.projectUuid}|${payload.turnUuid}|frozen_request_v3".toByteArray(Charsets.UTF_8)
        val sealedEnvelope = cipherBackend.encrypt(keyAlias, aad, plainBytes, requireUserAuth = false)
        val target = snapshotFile(payload.projectUuid)
        AtomicFilePersistence.writeBytesBlocking(target, sealedEnvelope)
        return target
    }

    fun unsealSnapshot(projectUuid: String, turnUuid: String): FrozenRequestSnapshotPayload? {
        val raw = AtomicFilePersistence.readBytesOrNull(snapshotFile(projectUuid)) ?: return null
        val minLen = 1 + AndroidKeyStoreCipherBackend.IV_BYTES + 16
        if (raw.size < minLen || raw[0] != AndroidKeyStoreCipherBackend.FORMAT_VERSION) return null
        val iv = raw.copyOfRange(1, 1 + AndroidKeyStoreCipherBackend.IV_BYTES)
        val cipherWithTag = raw.copyOfRange(1 + AndroidKeyStoreCipherBackend.IV_BYTES, raw.size)
        val aad = "$projectUuid|$turnUuid|frozen_request_v3".toByteArray(Charsets.UTF_8)
        val plain = cipherBackend.decrypt(keyAlias, aad, iv, cipherWithTag)
        return json.decodeFromString(FrozenRequestSnapshotPayload.serializer(), plain.toString(Charsets.UTF_8))
    }

    fun totalSnapshotsBytes(): Long {
        val snapRoot = File(filesDir, "snapshots")
        if (!snapRoot.isDirectory) return 0L
        return snapRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun isCumulativeStorageOverWarnThreshold(): Boolean =
        totalSnapshotsBytes() > CUMULATIVE_WARN_BYTES

    companion object {
        const val CUMULATIVE_WARN_BYTES = 500L * 1024L * 1024L
        private val SENSITIVE_HEADER_KEYS = listOf(
            "authorization", "x-api-key", "x-goog-api-key", "x-openvibe-proxy-token", "cookie",
        )
    }
}

/**
 * Synchronous pre-flush tool capture hook executed inside `HostResilienceInterceptor` BEFORE writing byte 0
 * of SSE tool_use responses downstream (eliminating race window against Bun tool execution).
 */
class PreFlushToolWalRecorder(
    private val filesDir: File,
    private val workspaceRootResolver: (projectUuid: String) -> File = { projectUuid ->
        File(File(filesDir, "workspace"), projectUuid)
    },
    private val cipherBackend: VaultCipherBackend = AndroidKeyStoreCipherBackend(),
    private val keyAlias: String = EncryptedCredentialsVault.MASTER_KEY_ALIAS,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var nextSeq = 1

    fun recordPreFlushToolCallAndBackup(
        projectUuid: String,
        turnUuid: String,
        stepIndex: Int,
        toolCall: ParsedToolCall,
    ): PreFlushRecordResult {
        val snapshotDir = File(File(filesDir, "snapshots"), projectUuid).apply { mkdirs() }
        val walFile = File(snapshotDir, "active_turn.wal")
        val turnIdFile = File(snapshotDir, "active_turn.id")
        if (AtomicFilePersistence.readBytesOrNull(turnIdFile)?.toString(Charsets.UTF_8) != turnUuid) {
            AtomicFilePersistence.writeBytesBlocking(turnIdFile, turnUuid.toByteArray(Charsets.UTF_8))
        }
        val undoDir = File(File(snapshotDir, "undo_staging"), sanitizePathToken(toolCall.toolCallId))
        val workspaceRoot = workspaceRootResolver(projectUuid).canonicalFile
        val workspacePrefix = workspaceRoot.path + File.separator

        val hashes = LinkedHashMap<String, String>()
        val backedUp = ArrayList<File>()
        var backupCreated = toolCall.recognizedSchema && toolCall.idempotencyClass.isMutating
        var skipReason: String? = if (!toolCall.recognizedSchema) "unrecognized_schema" else null

        if (toolCall.idempotencyClass.isMutating) {
            for (rawPath in toolCall.targetRelativePaths) {
                val relNormalized = normalizeWorkspaceRelativePath(rawPath, projectUuid) ?: continue
                if (matchesSecretPattern(relNormalized)) {
                    backupCreated = false
                    skipReason = "secret_file_excluded"
                    continue
                }
                val rawCandidate = File(workspaceRoot, relNormalized)
                if (java.nio.file.Files.isSymbolicLink(rawCandidate.toPath())) {
                    backupCreated = false
                    skipReason = "symlink_excluded"
                    continue
                }
                val source = rawCandidate.canonicalFile
                if (!source.path.startsWith(workspacePrefix) || !source.isFile) {
                    continue
                }
                if (source.length() >= MAX_UNDO_BACKUP_FILE_BYTES) {
                    hashes[relNormalized] = sha256File(source)
                    backupCreated = false
                    skipReason = "oversized_file"
                    continue
                }
                hashes[relNormalized] = sha256File(source)
                if (backupCreated) {
                    val dest = File(undoDir, relNormalized)
                    dest.parentFile?.mkdirs()
                    AtomicFilePersistence.writeBytesBlocking(dest, source.readBytes())
                    backedUp += dest
                }
            }
        }

        val payload = ToolCallDispatchedWalPayload(
            stepIndex = stepIndex,
            toolCallId = toolCall.toolCallId,
            toolName = toolCall.toolName,
            idempotencyClass = toolCall.idempotencyClass.wireName,
            targetRelativePaths = toolCall.targetRelativePaths,
            preToolFileHashes = hashes,
            undoBackupCreated = backupCreated,
            sanitizedToolArgumentsJson = SseToolCallParser.redactSecrets(toolCall.sanitizedArgumentsJson),
        )
        appendEncryptedWalRecord(
            walFile = walFile,
            projectUuid = projectUuid,
            turnUuid = turnUuid,
            recordType = WAL_RECORD_TOOL_CALL_DISPATCHED,
            plainJson = json.encodeToString(ToolCallDispatchedWalPayload.serializer(), payload),
        )
        return PreFlushRecordResult(
            undoBackupCreated = backupCreated,
            backedUpFiles = backedUp,
            walFile = walFile,
            skippedReason = skipReason,
        )
    }

    @Synchronized
    private fun appendEncryptedWalRecord(
        walFile: File,
        projectUuid: String,
        turnUuid: String,
        recordType: Byte,
        plainJson: String,
    ) {
        val seq = countExistingFrames(walFile) + 1
        nextSeq = seq + 1
        val aad = "$projectUuid||$turnUuid||$seq".toByteArray(Charsets.UTF_8)
        val envelope = cipherBackend.encrypt(
            alias = keyAlias,
            aad = aad,
            plaintext = plainJson.toByteArray(Charsets.UTF_8),
            requireUserAuth = false,
        )
        // envelope format is [0x03][12B IV][ciphertext + 16B tag]; frame keeps [4B BE len][4B CRC32][1B type][12B IV][ct+tag]
        val ivAndCipher = envelope.copyOfRange(1, envelope.size)
        val recordLen = 1 + ivAndCipher.size
        val crc = CRC32().apply {
            update(recordType.toInt())
            update(ivAndCipher)
        }.value.toInt()

        val frameBytes = ByteArrayOutputStream(8 + recordLen).apply {
            DataOutputStream(this).apply {
                writeInt(recordLen)
                writeInt(crc)
                writeByte(recordType.toInt())
                write(ivAndCipher)
                flush()
            }
        }.toByteArray()

        FileOutputStream(walFile, true).use { fos ->
            fos.write(frameBytes)
            fos.flush()
            fos.fd.sync()
        }
    }

    private fun countExistingFrames(walFile: File): Int {
        if (!walFile.isFile || walFile.length() < 8L) return 0
        var count = 0
        java.io.DataInputStream(FileInputStream(walFile).buffered()).use { dis ->
            var remaining = walFile.length()
            while (remaining >= 8L) {
                val len = dis.readInt()
                dis.readInt() // crc
                remaining -= 8L
                if (len <= 0 || len.toLong() > remaining) break
                var skipped = 0L
                while (skipped < len) {
                    val s = dis.skip(len - skipped)
                    if (s <= 0) break
                    skipped += s
                }
                if (skipped < len) break
                remaining -= len
                count++
            }
        }
        return count
    }

    companion object {
        const val MAX_UNDO_BACKUP_FILE_BYTES = 4_194_304L
        const val WAL_RECORD_TOOL_CALL_DISPATCHED: Byte = 0x04

        fun matchesSecretPattern(relativePath: String): Boolean {
            val fileName = relativePath.substringAfterLast('/').lowercase()
            return fileName == ".env" ||
                fileName.startsWith(".env.") ||
                fileName.endsWith(".pem") ||
                fileName.endsWith(".key") ||
                fileName.endsWith(".p12") ||
                fileName.endsWith(".keystore") ||
                fileName.endsWith(".jks") ||
                fileName == ".git-credentials" ||
                fileName == ".npmrc" ||
                fileName == ".pypirc" ||
                fileName.startsWith("id_rsa") ||
                fileName.startsWith("id_ed25519") ||
                fileName.contains("secret") ||
                fileName.contains("credentials")
        }

        private fun normalizeWorkspaceRelativePath(rawPath: String, projectUuid: String): String? {
            val clean = rawPath.replace('\\', '/').trim()
            val virtualPrefix = "/workspace/$projectUuid/"
            val rel = when {
                clean.startsWith(virtualPrefix) -> clean.removePrefix(virtualPrefix)
                clean.startsWith("/") -> return null
                else -> clean.removePrefix("./")
            }
            if (rel.isEmpty() || rel.split('/').any { it == ".." || it.isEmpty() }) return null
            return rel
        }

        private fun sanitizePathToken(token: String): String =
            token.replace(Regex("""[^A-Za-z0-9._-]"""), "_").ifBlank { "tool" }

        private fun sha256File(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(16_384)
                while (true) {
                    val n = fis.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
