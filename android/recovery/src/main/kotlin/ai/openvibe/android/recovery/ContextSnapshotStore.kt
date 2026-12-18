// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.recovery

import ai.openvibe.android.core.concurrency.LockLevel
import ai.openvibe.android.core.concurrency.LockOrderTracker
import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.security.VaultCipherBackend
import ai.openvibe.android.network.proxy.ParsedToolCall
import ai.openvibe.android.network.proxy.PreFlushRecordResult
import ai.openvibe.android.network.proxy.PreFlushToolWalRecorder
import ai.openvibe.android.network.proxy.SseToolCallParser
import ai.openvibe.android.network.proxy.ToolCallDispatchedWalPayload
import ai.openvibe.android.network.proxy.ToolIdempotencyClass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.CRC32

@Serializable
data class TurnInitiatedWalRecord(
    @SerialName("turn_uuid") val turnUuid: String,
    @SerialName("project_uuid") val projectUuid: String,
    @SerialName("opencode_session_id") val opencodeSessionId: String,
    @SerialName("user_prompt_text") val userPromptText: String,
    @SerialName("user_prompt_preview") val userPromptPreview: String,
    @SerialName("attached_files") val attachedFiles: List<String> = emptyList(),
    @SerialName("selected_model_id") val selectedModelId: String = "",
    @SerialName("api_profile") val apiProfile: String = "",
    @SerialName("cause_signature_sha256") val causeSignatureSha256: String,
    @SerialName("pre_turn_merkle_snapshot_path") val preTurnMerkleSnapshotPath: String = "",
    @SerialName("started_at_epoch_ms") val startedAtEpochMs: Long,
    @SerialName("boot_id") val bootId: String,
    @SerialName("recovery_attempt_counter") val recoveryAttemptCounter: Int = 0,
)

@Serializable
data class LlmStepStartedWalRecord(
    @SerialName("step_index") val stepIndex: Int,
    @SerialName("opencode_message_id") val opencodeMessageId: String? = null,
    @SerialName("started_at_epoch_ms") val startedAtEpochMs: Long,
)

@Serializable
data class ReasoningCheckpointWalRecord(
    @SerialName("step_index") val stepIndex: Int,
    @SerialName("accumulated_reasoning_summary") val accumulatedReasoningSummary: String,
)

@Serializable
data class ToolCallCompletedWalRecord(
    @SerialName("step_index") val stepIndex: Int,
    @SerialName("tool_call_id") val toolCallId: String,
    @SerialName("exit_status") val exitStatus: String,
    @SerialName("post_tool_file_hashes") val postToolFileHashes: Map<String, String> = emptyMap(),
    @SerialName("truncated_result_digest") val truncatedResultDigest: String,
)

@Serializable
data class SessionIdleReachedWalRecord(
    @SerialName("completed_at_epoch_ms") val completedAtEpochMs: Long,
    @SerialName("dirty_internal_paths_count") val dirtyInternalPathsCount: Int,
)

@Serializable
data class TurnCompletedCleanlyWalRecord(
    @SerialName("finished_at_epoch_ms") val finishedAtEpochMs: Long,
    @SerialName("saf_synced_files_count") val safSyncedFilesCount: Int,
)

data class ValidatedWalTranscript(
    val projectUuid: String,
    val turnUuid: String,
    val turnInitiated: TurnInitiatedWalRecord?,
    val steps: List<LlmStepStartedWalRecord>,
    val latestReasoning: ReasoningCheckpointWalRecord?,
    val dispatchedTools: List<ToolCallDispatchedWalPayload>,
    val completedTools: List<ToolCallCompletedWalRecord>,
    val sessionIdleReached: SessionIdleReachedWalRecord?,
    val turnCompletedCleanly: TurnCompletedCleanlyWalRecord?,
    val validatedRecordCount: Int,
    val truncatedCorruptTailFrames: Int,
) {
    val inFlightTools: List<ToolCallDispatchedWalPayload>
        get() {
            val completedIds = completedTools.mapTo(HashSet()) { it.toolCallId }
            return dispatchedTools.filter { it.toolCallId !in completedIds }
        }

    val completedMutatingToolCallIds: Set<String>
        get() {
            val completedIds = completedTools.mapTo(HashSet()) { it.toolCallId }
            return dispatchedTools.asSequence()
                .filter { it.toolCallId in completedIds }
                .filter {
                    val cls = ToolIdempotencyClass.entries.firstOrNull { e -> e.wireName == it.idempotencyClass }
                        ?: SseToolCallParser.classifyTool(it.toolName, it.sanitizedToolArgumentsJson)
                    cls != ToolIdempotencyClass.PURE_READ_IDEMPOTENT
                }
                .map { it.toolCallId }
                .toSet()
        }

    val postIdleFastPathEligible: Boolean
        get() = sessionIdleReached != null && turnCompletedCleanly == null
}

/**
 * Zone-1 persistent encrypted 7-record CRC32 WAL (`active_turn.wal`) and pre-flush `undo_staging/`
 * store (Section 5.3.1). Never stored inside `PRoot`, never leaks plaintext prompts or keys (`TC-37`).
 */
class ContextSnapshotStore(
    private val filesDir: File,
    private val workspaceRootResolver: (projectUuid: String) -> File = { projectUuid ->
        File(File(filesDir, "workspace"), projectUuid)
    },
    private val cipherBackend: VaultCipherBackend = AndroidKeyStoreCipherBackend(),
    private val keyAlias: String = EncryptedCredentialsVault.MASTER_KEY_ALIAS,
) {
    private val walWriteMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val preFlushRecorder = PreFlushToolWalRecorder(
        filesDir = filesDir,
        workspaceRootResolver = workspaceRootResolver,
        cipherBackend = cipherBackend,
        keyAlias = keyAlias,
    )

    fun snapshotDir(projectUuid: String): File =
        File(File(filesDir, "snapshots"), projectUuid)

    fun activeWalFile(projectUuid: String): File =
        File(snapshotDir(projectUuid), "active_turn.wal")

    fun undoStagingDir(projectUuid: String): File =
        File(snapshotDir(projectUuid), "undo_staging")

    /** Initializes a fresh encrypted `active_turn.wal` with `0x01 TURN_INITIATED` before dispatch. */
    suspend fun initializeTurnWal(header: TurnInitiatedWalRecord): File = withContext(Dispatchers.IO) {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_4_SERIAL_IO_LANE, walWriteMutex) {
            val dir = snapshotDir(header.projectUuid).apply { mkdirs() }
            val walFile = File(dir, "active_turn.wal")
            if (walFile.exists()) walFile.delete()
            undoStagingDir(header.projectUuid).deleteRecursively()

            val scrubbed = header.copy(
                userPromptText = SseToolCallParser.redactSecrets(header.userPromptText),
                userPromptPreview = SseToolCallParser.redactSecrets(header.userPromptPreview).take(280),
            )
            AtomicFilePersistence.writeBytesBlocking(
                File(dir, "active_turn.id"),
                scrubbed.turnUuid.toByteArray(Charsets.UTF_8),
            )
            appendRecordLocked(
                walFile = walFile,
                projectUuid = scrubbed.projectUuid,
                turnUuid = scrubbed.turnUuid,
                recordType = WAL_RECORD_TURN_INITIATED,
                plainJson = json.encodeToString(TurnInitiatedWalRecord.serializer(), scrubbed),
            )
            walFile
        }
    }

    suspend fun recordLlmStepStarted(
        projectUuid: String,
        turnUuid: String,
        record: LlmStepStartedWalRecord,
    ) = appendTypedRecord(
        projectUuid = projectUuid,
        turnUuid = turnUuid,
        recordType = WAL_RECORD_LLM_STEP_STARTED,
        plainJson = json.encodeToString(LlmStepStartedWalRecord.serializer(), record),
    )

    suspend fun recordReasoningCheckpoint(
        projectUuid: String,
        turnUuid: String,
        stepIndex: Int,
        accumulatedReasoning: String,
    ) {
        val scrubbed = SseToolCallParser.redactSecrets(accumulatedReasoning)
            .let { if (it.length > MAX_REASONING_CHARS) it.takeLast(MAX_REASONING_CHARS) else it }
        val payload = ReasoningCheckpointWalRecord(
            stepIndex = stepIndex,
            accumulatedReasoningSummary = scrubbed,
        )
        appendTypedRecord(
            projectUuid = projectUuid,
            turnUuid = turnUuid,
            recordType = WAL_RECORD_REASONING_CHECKPOINT,
            plainJson = json.encodeToString(ReasoningCheckpointWalRecord.serializer(), payload),
        )
    }

    /** Records `0x04 TOOL_CALL_DISPATCHED` and Zone-1 `undo_staging/` backup atomically before flush. */
    suspend fun recordPreFlushToolCallAndBackup(
        projectUuid: String,
        turnUuid: String,
        stepIndex: Int,
        toolCall: ParsedToolCall,
    ): Result<PreFlushRecordResult> = withContext(Dispatchers.IO) {
        runCatching {
            LockOrderTracker.withOrderedLock(LockLevel.LEVEL_4_SERIAL_IO_LANE, walWriteMutex) {
                preFlushRecorder.recordPreFlushToolCallAndBackup(
                    projectUuid = projectUuid,
                    turnUuid = turnUuid,
                    stepIndex = stepIndex,
                    toolCall = toolCall,
                )
            }
        }
    }

    suspend fun recordToolCallCompleted(
        projectUuid: String,
        turnUuid: String,
        stepIndex: Int,
        toolCallId: String,
        exitStatus: String,
        postToolFileHashes: Map<String, String>,
        rawResultText: String,
    ) {
        val scrubbed = SseToolCallParser.redactSecrets(rawResultText)
        val digest = if (scrubbed.length <= TOOL_RESULT_HALF_CAP * 2) {
            scrubbed
        } else {
            scrubbed.take(TOOL_RESULT_HALF_CAP) + "\n...[truncated]...\n" + scrubbed.takeLast(TOOL_RESULT_HALF_CAP)
        }
        val payload = ToolCallCompletedWalRecord(
            stepIndex = stepIndex,
            toolCallId = toolCallId,
            exitStatus = exitStatus,
            postToolFileHashes = postToolFileHashes,
            truncatedResultDigest = digest,
        )
        appendTypedRecord(
            projectUuid = projectUuid,
            turnUuid = turnUuid,
            recordType = WAL_RECORD_TOOL_CALL_COMPLETED,
            plainJson = json.encodeToString(ToolCallCompletedWalRecord.serializer(), payload),
        )
    }

    suspend fun recordSessionIdleReached(
        projectUuid: String,
        turnUuid: String,
        completedAtEpochMs: Long,
        dirtyInternalPathsCount: Int,
    ) {
        val payload = SessionIdleReachedWalRecord(
            completedAtEpochMs = completedAtEpochMs,
            dirtyInternalPathsCount = dirtyInternalPathsCount,
        )
        appendTypedRecord(
            projectUuid = projectUuid,
            turnUuid = turnUuid,
            recordType = WAL_RECORD_SESSION_IDLE_REACHED,
            plainJson = json.encodeToString(SessionIdleReachedWalRecord.serializer(), payload),
        )
    }

    suspend fun recordTurnCompletedCleanly(
        projectUuid: String,
        turnUuid: String,
        finishedAtEpochMs: Long,
        safSyncedFilesCount: Int,
    ) = withContext(Dispatchers.IO) {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_4_SERIAL_IO_LANE, walWriteMutex) {
            val walFile = activeWalFile(projectUuid)
            val payload = TurnCompletedCleanlyWalRecord(
                finishedAtEpochMs = finishedAtEpochMs,
                safSyncedFilesCount = safSyncedFilesCount,
            )
            if (walFile.isFile) {
                appendRecordLocked(
                    walFile = walFile,
                    projectUuid = projectUuid,
                    turnUuid = turnUuid,
                    recordType = WAL_RECORD_TURN_COMPLETED_CLEANLY,
                    plainJson = json.encodeToString(TurnCompletedCleanlyWalRecord.serializer(), payload),
                )
            }
            undoStagingDir(projectUuid).deleteRecursively()
        }
    }

    suspend fun clearActiveWal(projectUuid: String) = withContext(Dispatchers.IO) {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_4_SERIAL_IO_LANE, walWriteMutex) {
            activeWalFile(projectUuid).delete()
            File(snapshotDir(projectUuid), "active_turn.id").delete()
            undoStagingDir(projectUuid).deleteRecursively()
        }
    }

    /**
     * Reads, CRC32-verifies, and decrypts all complete WAL frames in [activeWalFile].
     * Gracefully discards any partial/corrupt trailing crash frame without failing prior records.
     */
    suspend fun readAndSanitizeActiveWal(
        projectUuid: String,
        expectedTurnUuid: String? = null,
    ): ValidatedWalTranscript? = withContext(Dispatchers.IO) {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_4_SERIAL_IO_LANE, walWriteMutex) {
            val walFile = activeWalFile(projectUuid)
            if (!walFile.isFile || walFile.length() == 0L) return@withOrderedLock null

            val turnUuid = expectedTurnUuid
                ?: AtomicFilePersistence.readBytesOrNull(File(snapshotDir(projectUuid), "active_turn.id"))
                    ?.toString(Charsets.UTF_8)
                    ?.trim()
                ?: return@withOrderedLock null

            var turnInitiated: TurnInitiatedWalRecord? = null
            val steps = ArrayList<LlmStepStartedWalRecord>()
            var latestReasoning: ReasoningCheckpointWalRecord? = null
            val dispatched = ArrayList<ToolCallDispatchedWalPayload>()
            val completed = ArrayList<ToolCallCompletedWalRecord>()
            var idleReached: SessionIdleReachedWalRecord? = null
            var completedCleanly: TurnCompletedCleanlyWalRecord? = null
            var seq = 1
            var truncatedFrames = 0

            DataInputStream(FileInputStream(walFile).buffered()).use { dis ->
                val fileLen = walFile.length()
                var offset = 0L
                while (offset + 8L <= fileLen) {
                    val recordLen = try {
                        dis.readInt()
                    } catch (_: EOFException) {
                        truncatedFrames++
                        break
                    }
                    val expectedCrc = dis.readInt()
                    offset += 8L
                    if (recordLen <= 1 + AndroidKeyStoreCipherBackend.IV_BYTES + 16 ||
                        recordLen > MAX_WAL_FRAME_BYTES ||
                        offset + recordLen > fileLen
                    ) {
                        truncatedFrames++
                        break
                    }
                    val frameBody = ByteArray(recordLen)
                    try {
                        dis.readFully(frameBody)
                    } catch (_: EOFException) {
                        truncatedFrames++
                        break
                    }
                    offset += recordLen

                    val recordType = frameBody[0]
                    val ivAndCipher = frameBody.copyOfRange(1, frameBody.size)
                    val actualCrc = CRC32().apply {
                        update(recordType.toInt())
                        update(ivAndCipher)
                    }.value.toInt()
                    if (actualCrc != expectedCrc) {
                        truncatedFrames++
                        break
                    }

                    val iv = ivAndCipher.copyOfRange(0, AndroidKeyStoreCipherBackend.IV_BYTES)
                    val cipherWithTag = ivAndCipher.copyOfRange(AndroidKeyStoreCipherBackend.IV_BYTES, ivAndCipher.size)
                    val aad = "$projectUuid||$turnUuid||$seq".toByteArray(Charsets.UTF_8)
                    val plainText = runCatching {
                        cipherBackend.decrypt(keyAlias, aad, iv, cipherWithTag).toString(Charsets.UTF_8)
                    }.getOrNull()
                    if (plainText == null) {
                        truncatedFrames++
                        break
                    }
                    val scrubbedJson = SseToolCallParser.redactSecrets(plainText)
                    when (recordType) {
                        WAL_RECORD_TURN_INITIATED -> {
                            turnInitiated = runCatching {
                                json.decodeFromString(TurnInitiatedWalRecord.serializer(), scrubbedJson)
                            }.getOrNull()
                        }
                        WAL_RECORD_LLM_STEP_STARTED -> {
                            runCatching {
                                json.decodeFromString(LlmStepStartedWalRecord.serializer(), scrubbedJson)
                            }.getOrNull()?.let { steps += it }
                        }
                        WAL_RECORD_REASONING_CHECKPOINT -> {
                            latestReasoning = runCatching {
                                json.decodeFromString(ReasoningCheckpointWalRecord.serializer(), scrubbedJson)
                            }.getOrNull() ?: latestReasoning
                        }
                        WAL_RECORD_TOOL_CALL_DISPATCHED -> {
                            runCatching {
                                json.decodeFromString(ToolCallDispatchedWalPayload.serializer(), scrubbedJson)
                            }.getOrNull()?.let { dispatched += it }
                        }
                        WAL_RECORD_TOOL_CALL_COMPLETED -> {
                            runCatching {
                                json.decodeFromString(ToolCallCompletedWalRecord.serializer(), scrubbedJson)
                            }.getOrNull()?.let { completed += it }
                        }
                        WAL_RECORD_SESSION_IDLE_REACHED -> {
                            idleReached = runCatching {
                                json.decodeFromString(SessionIdleReachedWalRecord.serializer(), scrubbedJson)
                            }.getOrNull() ?: idleReached
                        }
                        WAL_RECORD_TURN_COMPLETED_CLEANLY -> {
                            completedCleanly = runCatching {
                                json.decodeFromString(TurnCompletedCleanlyWalRecord.serializer(), scrubbedJson)
                            }.getOrNull() ?: completedCleanly
                        }
                    }
                    seq++
                }
            }

            if (seq == 1 && truncatedFrames > 0) return@withOrderedLock null

            ValidatedWalTranscript(
                projectUuid = projectUuid,
                turnUuid = turnUuid,
                turnInitiated = turnInitiated,
                steps = steps,
                latestReasoning = latestReasoning,
                dispatchedTools = dispatched,
                completedTools = completed,
                sessionIdleReached = idleReached,
                turnCompletedCleanly = completedCleanly,
                validatedRecordCount = seq - 1,
                truncatedCorruptTailFrames = truncatedFrames,
            )
        }
    }

    private suspend fun appendTypedRecord(
        projectUuid: String,
        turnUuid: String,
        recordType: Byte,
        plainJson: String,
    ) = withContext(Dispatchers.IO) {
        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_4_SERIAL_IO_LANE, walWriteMutex) {
            val dir = snapshotDir(projectUuid).apply { mkdirs() }
            val walFile = File(dir, "active_turn.wal")
            val turnIdFile = File(dir, "active_turn.id")
            if (AtomicFilePersistence.readBytesOrNull(turnIdFile)?.toString(Charsets.UTF_8) != turnUuid) {
                AtomicFilePersistence.writeBytesBlocking(turnIdFile, turnUuid.toByteArray(Charsets.UTF_8))
            }
            appendRecordLocked(walFile, projectUuid, turnUuid, recordType, plainJson)
        }
    }

    private fun appendRecordLocked(
        walFile: File,
        projectUuid: String,
        turnUuid: String,
        recordType: Byte,
        plainJson: String,
    ) {
        val seq = countExistingFrames(walFile) + 1
        val aad = "$projectUuid||$turnUuid||$seq".toByteArray(Charsets.UTF_8)
        val envelope = cipherBackend.encrypt(
            alias = keyAlias,
            aad = aad,
            plaintext = plainJson.toByteArray(Charsets.UTF_8),
            requireUserAuth = false,
        )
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
        DataInputStream(FileInputStream(walFile).buffered()).use { dis ->
            var remaining = walFile.length()
            while (remaining >= 8L) {
                val len = dis.readInt()
                dis.readInt()
                remaining -= 8L
                if (len <= 0 || len > MAX_WAL_FRAME_BYTES || len.toLong() > remaining) break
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
        const val WAL_RECORD_TURN_INITIATED: Byte = 0x01
        const val WAL_RECORD_LLM_STEP_STARTED: Byte = 0x02
        const val WAL_RECORD_REASONING_CHECKPOINT: Byte = 0x03
        const val WAL_RECORD_TOOL_CALL_DISPATCHED: Byte = 0x04
        const val WAL_RECORD_TOOL_CALL_COMPLETED: Byte = 0x05
        const val WAL_RECORD_SESSION_IDLE_REACHED: Byte = 0x06
        const val WAL_RECORD_TURN_COMPLETED_CLEANLY: Byte = 0x07

        private const val MAX_REASONING_CHARS = 4_000
        private const val TOOL_RESULT_HALF_CAP = 2_000
        private const val MAX_WAL_FRAME_BYTES = 16 * 1024 * 1024
    }
}
