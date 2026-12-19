// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import ai.openvibe.android.core.net.AllowedOrigin
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Synchronizes OpenCode Zen free-model visibility into OpenChamber's writable
 * `settings.json` (`hiddenModels`) via OpenChamber's own local HTTP endpoints:
 * - `GET /api/openchamber/settings/catalog/model?directory=<dir>`
 * - `PUT /api/config/model-visibility`
 *
 * Because this writes into OpenChamber's native `hiddenModels` preference (and only
 * seeds once unless the user toggles the OpenVibe switch), users can re-enable any
 * individual paid model directly inside OpenChamber Settings → Providers → OpenCode.
 */
object OpenChamberModelVisibilitySync {
    const val OPENCODE_PROVIDER_ID = "opencode"
    const val HIDDEN_MODELS_MAX = 1024
    private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
    private const val MAX_SETTINGS_BYTES = 1 * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 8_000

    private val json = Json { ignoreUnknownKeys = true }
    private val knownFreeModelIds = setOf("big-pickle", "grok-code")
    internal val EMPTY_HIDDEN_MODELS_HASH: String = sha256Hex("")

    private val cancelExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "OpenVibeModelVisCancel").apply { isDaemon = true }
    }

    /**
     * Parses OpenChamber's `{ "location": ..., "data": [ ... ] }` catalog response
     * (or raw `{ "data": [...] }` / `[...]`) and returns the `modelID`/`id` of every
     * **paid** `opencode` Zen model.
     */
    fun extractPaidOpencodeModelIds(catalogJson: String): Pair<Int, List<String>> {
        val root = json.parseToJsonElement(catalogJson)
        val modelsArray: JsonArray = when {
            root is JsonArray -> root
            root is JsonObject && root["data"] is JsonArray -> root["data"] as JsonArray
            else -> return 0 to emptyList()
        }

        var opencodeTotal = 0
        val paidIds = LinkedHashSet<String>()
        for (item in modelsArray) {
            val obj = item as? JsonObject ?: continue
            val providerId = obj["providerID"]?.jsonPrimitive?.content ?: continue
            if (providerId != OPENCODE_PROVIDER_ID) continue
            val modelId = (obj["modelID"] ?: obj["id"])?.jsonPrimitive?.content?.trim().orEmpty()
            if (modelId.isEmpty()) continue
            opencodeTotal++
            if (!isFreeZenModel(modelId, obj["cost"])) {
                paidIds.add(modelId)
            }
        }
        return opencodeTotal to paidIds.toList().take(HIDDEN_MODELS_MAX)
    }

    /**
     * Matches OpenCode v2's free-model check: zero cost across all tiers when cost
     * metadata is present; falls back to known free IDs / `-free` suffix otherwise.
     */
    fun isFreeZenModel(modelId: String, costElement: kotlinx.serialization.json.JsonElement?): Boolean {
        val tiers: List<JsonObject> = when (costElement) {
            is JsonArray -> costElement.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(costElement)
            else -> emptyList()
        }
        if (tiers.isNotEmpty()) {
            val sawAnyNumericCost = tiers.any { tier ->
                tier["input"]?.jsonPrimitive?.doubleOrNull != null ||
                    tier["output"]?.jsonPrimitive?.doubleOrNull != null
            }
            if (sawAnyNumericCost) {
                return tiers.none { tier ->
                    val inputCost = tier["input"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                    val outputCost = tier["output"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                    inputCost > 0.0 || outputCost > 0.0
                }
            }
        }
        val lower = modelId.lowercase()
        return lower in knownFreeModelIds || lower.endsWith("-free")
    }

    internal fun computeOpencodeHiddenModelsHash(hiddenModelsElement: kotlinx.serialization.json.JsonElement?): String? {
        if (hiddenModelsElement == null) return EMPTY_HIDDEN_MODELS_HASH
        val array = hiddenModelsElement as? JsonArray ?: return null
        val sortedIds = sortedSetOf<String>()
        for (item in array) {
            val obj = item as? JsonObject ?: continue
            val providerId = obj["providerID"]?.jsonPrimitive?.content ?: continue
            if (providerId != OPENCODE_PROVIDER_ID) continue
            val modelId = obj["modelID"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (modelId.isNotEmpty()) sortedIds.add(modelId)
        }
        return sha256Hex(sortedIds.joinToString("\n"))
    }

    internal fun readOpencodeHiddenModelsHash(settingsFile: File): String? = runCatching {
        if (Files.isSymbolicLink(settingsFile.toPath())) return null
        if (!settingsFile.exists()) return EMPTY_HIDDEN_MODELS_HASH
        if (!settingsFile.isFile) return null
        val text = settingsFile.inputStream().use { readBoundedUtf8(it, MAX_SETTINGS_BYTES) }
        val root = json.parseToJsonElement(text) as? JsonObject ?: return null
        computeOpencodeHiddenModelsHash(root["hiddenModels"])
    }.getOrNull()

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    internal suspend fun applyPendingZenModelVisibility(
        prefsRepo: OpenVibePreferencesRepository,
        baseUrl: String,
        uiPassword: String,
        guestWorkDir: String,
        settingsFile: File? = null,
    ): Result<Int> = try {
        val prefs = prefsRepo.current()
        if (!prefs.zenModelVisibilityPending) {
            Result.success(0)
        } else if (prefs.showPaidZenModels && settingsFile != null) {
            val currentHash = withContext(Dispatchers.IO) { readOpencodeHiddenModelsHash(settingsFile) }
            val alreadyCleared = currentHash == EMPTY_HIDDEN_MODELS_HASH
            val editedInOpenChamber = prefs.zenHiddenBaselineHash != null &&
                currentHash != null &&
                currentHash != prefs.zenHiddenBaselineHash
            if (alreadyCleared || editedInOpenChamber) {
                prefsRepo.markZenModelVisibilitySynced(showPaid = true)
                Result.success(0)
            } else {
                applyZenModelVisibility(baseUrl, uiPassword, guestWorkDir, true).also { res ->
                    if (res.isSuccess) {
                        prefsRepo.markZenModelVisibilitySynced(showPaid = true)
                    }
                }
            }
        } else {
            applyZenModelVisibility(baseUrl, uiPassword, guestWorkDir, prefs.showPaidZenModels).also { res ->
                if (res.isSuccess) {
                    prefsRepo.markZenModelVisibilitySynced(prefs.showPaidZenModels)
                }
            }
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

    /**
     * Applies OpenCode Zen model visibility on a running local OpenChamber server.
     *
     * When [showPaidModels] is `false`, fetches the live catalog and hides every paid
     * `opencode` model (leaving free models visible). Returns `Result.success(hiddenCount)`.
     * When [showPaidModels] is `true`, clears all `opencode` entries from `hiddenModels`.
     *
     * Fails if the catalog contained zero `opencode` models while hiding, so callers do
     * not prematurely mark initial seeding complete before OpenCode's catalog finishes loading.
     */
    suspend fun applyZenModelVisibility(
        baseUrl: String,
        uiPassword: String,
        guestWorkDir: String,
        showPaidModels: Boolean,
        cookieOverride: String? = null,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanBase = baseUrl.trimEnd('/')
            val origin = AllowedOrigin.parse(cleanBase)
                ?: throw IllegalArgumentException("Invalid local OpenChamber URL")
            require(AllowedOrigin.isLoopbackHost(origin.normalizedHost)) {
                "Model visibility sync is restricted to local loopback OpenChamber"
            }
            val originHeader = origin.toOriginRule()

            val cookieHeader = cookieOverride?.takeIf { it.isNotBlank() } ?: run {
                val collected = mutableListOf<String>()
                val authRes = WebSessionAuthenticator.authenticateSessionWithCookies(
                    baseUrl = cleanBase,
                    password = uiPassword,
                    allowInsecureHttp = true,
                    onSetCookies = { cookies ->
                        cookies.forEach { raw ->
                            val pair = raw.substringBefore(';').trim()
                            if (pair.contains('=')) collected.add(pair)
                        }
                    },
                )
                if (authRes !is WebAuthOutcome.Authenticated) {
                    throw IllegalStateException("Failed to authenticate for model visibility sync: $authRes")
                }
                collected.joinToString("; ")
            }

            val modelIdsToHide: List<String> = if (showPaidModels) {
                emptyList()
            } else {
                val encodedDir = URLEncoder.encode(guestWorkDir, Charsets.UTF_8.name())
                val catalogUrl = "$cleanBase/api/openchamber/settings/catalog/model?directory=$encodedDir"
                val (code, body) = executeRequest(
                    url = catalogUrl,
                    method = "GET",
                    originHeader = originHeader,
                    cookieHeader = cookieHeader,
                    jsonBody = null,
                )
                if (code !in 200..299) {
                    throw IllegalStateException("Catalog request returned HTTP $code")
                }
                val (opencodeTotal, paidIds) = extractPaidOpencodeModelIds(body)
                if (opencodeTotal == 0) {
                    throw IllegalStateException("OpenCode model catalog is not ready yet (0 opencode models)")
                }
                paidIds
            }

            val payload = buildJsonObject {
                put("providerID", JsonPrimitive(OPENCODE_PROVIDER_ID))
                put("modelIDs", buildJsonArray { modelIdsToHide.forEach { add(JsonPrimitive(it)) } })
                put("action", JsonPrimitive("replace"))
            }.toString()

            val (putCode, _) = executeRequest(
                url = "$cleanBase/api/config/model-visibility",
                method = "PUT",
                originHeader = originHeader,
                cookieHeader = cookieHeader,
                jsonBody = payload,
            )
            if (putCode !in 200..299) {
                throw IllegalStateException("Model visibility update returned HTTP $putCode")
            }
            modelIdsToHide.size
        }.onFailure { if (it is CancellationException) throw it }
    }

    private suspend fun executeRequest(
        url: String,
        method: String,
        originHeader: String,
        cookieHeader: String,
        jsonBody: String?,
    ): Pair<Int, String> = suspendCancellableCoroutine { cont ->
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Origin", originHeader)
            setRequestProperty("Accept", "application/json")
            if (cookieHeader.isNotBlank()) {
                setRequestProperty("Cookie", cookieHeader)
            }
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        cont.invokeOnCancellation {
            cancelExecutor.execute { runCatching { conn.disconnect() } }
        }
        try {
            if (jsonBody != null) {
                val bytes = jsonBody.toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream: InputStream? = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { readBoundedUtf8(it, MAX_RESPONSE_BYTES) }.orEmpty()
            if (cont.isActive) {
                cont.resume(code to body)
            }
        } catch (t: Throwable) {
            if (cont.isActive) {
                cont.resumeWith(Result.failure(t))
            }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun readBoundedUtf8(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalStateException("Response exceeded $maxBytes bytes")
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
