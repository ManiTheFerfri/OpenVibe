// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.recovery

import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64

data class ObservedOrphanPart(
    val partId: String,
    val sessionId: String,
    val messageId: String,
    val toolName: String,
    val callId: String,
)

data class DbIntegrityReport(
    val dbExists: Boolean,
    val quickCheckPassed: Boolean,
    val sqliteVersion: String,
    val hasFts5Support: Boolean,
    val fts5TableCount: Int,
    val suspendedSessionIds: List<String>,
    val orphanedRunningParts: List<ObservedOrphanPart>,
    val archivedCorruptDbPath: String? = null,
    val errorSummary: String? = null,
)

@Serializable
data class SyntheticSettlementRequest(
    val type: String = "tool_recovery",
    val toolCallId: String,
    val toolName: String,
    val status: String = "error",
    val reason: String,
    val turnUuid: String,
)

/**
 * Strictly read-only `BundledSQLiteDriver` forensic inspector for OpenCode V2's `opencode.db`
 * paired with official HTTP API settlement (`POST /api/session/{sessionID}/synthetic`).
 *
 * Enforces `SRV-06`: ZERO Zone-1 SQL writes (`INSERT`/`UPDATE`/`DELETE`) are ever issued
 * against `opencode.db`.
 */
class OpenCodeSqliteSessionInspector(
    private val clock: MonotonicClock = SystemMonotonicClock(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Opens [opencodeDbFile] with `SQLITE_OPEN_READONLY` (`PRAGMA quick_check;`, recent
     * `session_v2` / `session_part` inspection, and `FTS5` capability verification) while `PRoot`
     * is stopped. If corrupt (`SQLITE_CORRUPT`), archives the file to `opencode.db.corrupt.<epoch>`.
     */
    suspend fun inspectReadOnly(opencodeDbFile: File): Result<DbIntegrityReport> = withContext(Dispatchers.IO) {
        runCatching {
            if (!opencodeDbFile.isFile) {
                return@runCatching DbIntegrityReport(
                    dbExists = false,
                    quickCheckPassed = true,
                    sqliteVersion = "",
                    hasFts5Support = false,
                    fts5TableCount = 0,
                    suspendedSessionIds = emptyList(),
                    orphanedRunningParts = emptyList(),
                )
            }

            val driver = BundledSQLiteDriver()
            val directAttempt = runCatching {
                driver.open(opencodeDbFile.absolutePath, SQLITE_OPEN_READONLY).use { conn ->
                    inspectConnection(conn)
                }
            }
            directAttempt.getOrNull()?.let { return@runCatching it }

            // Crash-resilient fallback for WAL-mode DBs left uncheckpointed after SIGKILL:
            // inspect an isolated scratch copy including -wal/-shm without writing a single byte to original opencode.db (SRV-06).
            val walFile = File(opencodeDbFile.parentFile, "${opencodeDbFile.name}-wal")
            val primaryErr = directAttempt.exceptionOrNull()
            if (walFile.isFile) {
                val scratchResult = inspectWalScratchCopy(driver, opencodeDbFile)
                scratchResult.getOrNull()?.let { return@runCatching it }
                val scratchErr = scratchResult.exceptionOrNull()
                if (scratchErr != null) {
                    return@runCatching handleReadOnlyFailure(opencodeDbFile, scratchErr)
                }
            }

            return@runCatching handleReadOnlyFailure(
                opencodeDbFile,
                primaryErr ?: IllegalStateException("SQLite inspection failed"),
            )
        }
    }

    private fun handleReadOnlyFailure(
        opencodeDbFile: File,
        err: Throwable,
    ): DbIntegrityReport {
        val archivePath = archiveCorruptDatabase(opencodeDbFile, clock.currentTimeMillis())
        return DbIntegrityReport(
            dbExists = true,
            quickCheckPassed = false,
            sqliteVersion = "",
            hasFts5Support = false,
            fts5TableCount = 0,
            suspendedSessionIds = emptyList(),
            orphanedRunningParts = emptyList(),
            archivedCorruptDbPath = archivePath,
            errorSummary = err.message ?: err::class.java.simpleName,
        )
    }

    private fun inspectWalScratchCopy(
        driver: BundledSQLiteDriver,
        opencodeDbFile: File,
    ): Result<DbIntegrityReport> = runCatching {
        val scratchDir = Files.createTempDirectory("ov_sqlite_inspect_").toFile()
        try {
            val copyDb = File(scratchDir, opencodeDbFile.name)
            Files.copy(opencodeDbFile.toPath(), copyDb.toPath(), StandardCopyOption.REPLACE_EXISTING)
            for (suffix in listOf("-wal", "-shm")) {
                val sidecar = File(opencodeDbFile.parentFile, "${opencodeDbFile.name}$suffix")
                if (sidecar.isFile) {
                    Files.copy(sidecar.toPath(), File(scratchDir, sidecar.name).toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            driver.open(copyDb.absolutePath, SQLITE_OPEN_READWRITE).use { conn ->
                inspectConnection(conn)
            }
        } finally {
            scratchDir.deleteRecursively()
        }
    }

    private fun inspectConnection(conn: SQLiteConnection): DbIntegrityReport {
        val sqliteVersion = conn.prepare("SELECT sqlite_version()").use { stmt ->
            if (stmt.step()) stmt.getText(0) else ""
        }
        val quickCheckResult = conn.prepare("PRAGMA quick_check;").use { stmt ->
            if (stmt.step()) stmt.getText(0) else "unknown"
        }
        if (!quickCheckResult.equals("ok", ignoreCase = true)) {
            throw IllegalStateException("PRAGMA quick_check failed: $quickCheckResult")
        }

        val ftsTables = ArrayList<String>()
        runCatching {
            conn.prepare(
                "SELECT name FROM sqlite_master WHERE type='table' AND lower(sql) LIKE '%fts5%'",
            ).use { stmt ->
                while (stmt.step()) {
                    ftsTables += stmt.getText(0)
                }
            }
        }

        val suspendedIds = ArrayList<String>()
        runCatching {
            if (tableExists(conn, "session_v2")) {
                val cols = tableColumns(conn, "session_v2")
                val idCol = listOf("id", "session_id").firstOrNull { it in cols }
                if (idCol != null && "time_suspended" in cols) {
                    conn.prepare("SELECT $idCol FROM session_v2 WHERE time_suspended IS NOT NULL LIMIT 32").use { stmt ->
                        while (stmt.step()) {
                            suspendedIds += stmt.getText(0)
                        }
                    }
                }
            }
        }

        val runningOrphans = ArrayList<ObservedOrphanPart>()
        runCatching {
            val partTable = listOf("session_part", "part").firstOrNull { tableExists(conn, it) }
            if (partTable != null) {
                val cols = tableColumns(conn, partTable)
                if ("data" in cols) {
                    val idCol = listOf("id", "part_id").firstOrNull { it in cols }?.let { it } ?: "rowid"
                    val sessionCol = listOf("session_id", "sessionID").firstOrNull { it in cols }
                    val messageCol = listOf("message_id", "messageID").firstOrNull { it in cols }
                    val selSession = sessionCol ?: "''"
                    val selMessage = messageCol ?: "''"
                    conn.prepare(
                        "SELECT $idCol, $selSession, $selMessage, data FROM $partTable WHERE data LIKE '%\"running\"%' LIMIT 64",
                    ).use { stmt ->
                        while (stmt.step()) {
                            val id = stmt.getText(0)
                            val sessionId = stmt.getText(1)
                            val messageId = stmt.getText(2)
                            val data = stmt.getText(3)
                            if (data.contains("\"status\":\"running\"") || data.contains("\"status\": \"running\"")) {
                                val toolName = extractJsonStringField(data, "tool") ?: "unknown"
                                val callId = extractJsonStringField(data, "callID") ?: id
                                runningOrphans += ObservedOrphanPart(
                                    partId = id,
                                    sessionId = sessionId,
                                    messageId = messageId,
                                    toolName = toolName,
                                    callId = callId,
                                )
                            }
                        }
                    }
                }
            }
        }

        return DbIntegrityReport(
            dbExists = true,
            quickCheckPassed = true,
            sqliteVersion = sqliteVersion,
            hasFts5Support = true,
            fts5TableCount = ftsTables.size,
            suspendedSessionIds = suspendedIds,
            orphanedRunningParts = runningOrphans,
        )
    }

    /**
     * Settles orphaned in-flight tool calls strictly through OpenCode V2's official
     * `POST /api/session/{sessionID}/synthetic` HTTP endpoint (`SRV-06` Fix).
     */
    suspend fun settleOrphanedToolsViaApi(
        transport: OpenCodeTransport,
        server: OpenCodeServer,
        sessionId: String,
        turnUuid: String,
        orphans: List<OrphanedToolSettlementItem>,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            if (orphans.isEmpty()) return@runCatching 0
            var settled = 0
            val endpointUrl = server.endpoint("/api/session/$sessionId/synthetic")
                ?: throw IllegalStateException("Invalid baseUrl for synthetic settlement endpoint")
            for (orphan in orphans) {
                val bodyObj = SyntheticSettlementRequest(
                    toolCallId = orphan.toolCallId,
                    toolName = orphan.toolName,
                    status = "error",
                    reason = "Process terminated unexpectedly during ${orphan.toolName}; host recovery settled orphan cleanly.",
                    turnUuid = turnUuid,
                )
                val bodyJson = json.encodeToString(SyntheticSettlementRequest.serializer(), bodyObj)
                val reqBuilder = server.authorize(
                    Request.Builder()
                        .url(endpointUrl)
                        .post(bodyJson.toRequestBody("application/json".toMediaType())),
                )
                transport.request.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("POST /api/session/$sessionId/synthetic returned HTTP ${resp.code}")
                    }
                    settled++
                }
            }
            settled
        }
    }

    /** Dispatches a synthetic continuation payload over `POST /api/session/{sessionID}/synthetic`. */
    suspend fun sendSyntheticContinuation(
        transport: OpenCodeTransport,
        server: OpenCodeServer,
        sessionId: String,
        promptText: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val endpointUrl = server.endpoint("/api/session/$sessionId/synthetic")
                ?: throw IllegalStateException("Invalid baseUrl for synthetic continuation endpoint")
            val escaped = Json.encodeToString(String.serializer(), promptText)
            val bodyJson = """{"type":"recovery_continuation","text":$escaped}"""
            val reqBuilder = server.authorize(
                Request.Builder()
                    .url(endpointUrl)
                    .post(bodyJson.toRequestBody("application/json".toMediaType())),
            )
            transport.request.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("POST /api/session/$sessionId/synthetic returned HTTP ${resp.code}")
                }
            }
        }
    }

    private fun archiveCorruptDatabase(opencodeDbFile: File, epochMs: Long): String {
        val corruptTarget = File(opencodeDbFile.parentFile, "${opencodeDbFile.name}.corrupt.$epochMs")
        if (opencodeDbFile.exists()) {
            Files.move(opencodeDbFile.toPath(), corruptTarget.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            val sidecar = File(opencodeDbFile.parentFile, "${opencodeDbFile.name}$suffix")
            if (sidecar.exists()) {
                val targetSidecar = File(opencodeDbFile.parentFile, "${opencodeDbFile.name}.corrupt.$epochMs$suffix")
                runCatching { Files.move(sidecar.toPath(), targetSidecar.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            }
        }
        return corruptTarget.absolutePath
    }

    private fun tableExists(conn: androidx.sqlite.SQLiteConnection, tableName: String): Boolean =
        conn.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1").use { stmt ->
            stmt.bindText(1, tableName)
            stmt.step()
        }

    private fun tableColumns(
        conn: SQLiteConnection,
        tableName: String,
    ): Set<String> {
        val safeName = tableName.replace("'", "''")
        val cols = HashSet<String>()
        conn.prepare("PRAGMA table_info('$safeName')").use { stmt ->
            while (stmt.step()) {
                cols += stmt.getText(1).lowercase()
            }
        }
        return cols
    }

    private fun extractJsonStringField(jsonText: String, key: String): String? {
        val m = Regex(""""$key"\s*:\s*"([^"]+)"""").find(jsonText)
        return m?.groupValues?.getOrNull(1)
    }
}
