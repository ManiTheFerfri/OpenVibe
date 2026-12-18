// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.network.proxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException

enum class UpstreamFaultCategory {
    RETRYABLE_TRANSIENT_FAULT,
    NON_RETRYABLE_TERMINAL_ERROR,
}

enum class UpstreamFaultCode {
    CAPTIVE_PORTAL_DETECTED,
    TERMINAL_QUOTA,
    CONTEXT_EXHAUSTED_DETECTED,
    UPSTREAM_BUFFER_LIMIT_REACHED,
    AUTH_REJECTED,
    TRANSIENT_HTTP_OR_IO,
    SSE_STREAM_STALL,
}

data class ClassifiedFault(
    val category: UpstreamFaultCategory,
    val code: UpstreamFaultCode,
    val httpStatus: Int,
    val message: String,
    val retryAfterSeconds: Long? = null,
)

object FaultClassifier {
    val TERMINAL_QUOTA_CODES: Set<String> = setOf(
        "insufficient_quota",
        "billing_hard_limit_reached",
        "credit_balance_too_low",
        "out_of_credits",
        "plan_limit_exceeded",
    )

    private val CONTEXT_OVERFLOW_PATTERNS = listOf(
        "context_length_exceeded",
        "maximum context length",
        "prompt is too long",
        "too many tokens",
        "exceeds the maximum number of tokens",
        "context window",
    )

    fun classifyHttpFailure(
        status: Int,
        contentType: String?,
        bodyText: String,
        retryAfterHeader: String? = null,
    ): ClassifiedFault {
        val lowerBody = bodyText.lowercase()
        val lowerType = contentType.orEmpty().lowercase()

        if ((status == 200 || status in 300..399) && lowerType.contains("text/html")) {
            return ClassifiedFault(
                category = UpstreamFaultCategory.RETRYABLE_TRANSIENT_FAULT,
                code = UpstreamFaultCode.CAPTIVE_PORTAL_DETECTED,
                httpStatus = status,
                message = "Captive portal HTML page intercepted upstream connection",
            )
        }

        if (status in listOf(402, 403, 429) && TERMINAL_QUOTA_CODES.any { lowerBody.contains(it) }) {
            return ClassifiedFault(
                category = UpstreamFaultCategory.NON_RETRYABLE_TERMINAL_ERROR,
                code = UpstreamFaultCode.TERMINAL_QUOTA,
                httpStatus = status,
                message = bodyText.ifBlank { "Terminal billing/quota exhausted (HTTP $status)" },
            )
        }

        if (status == 400 && CONTEXT_OVERFLOW_PATTERNS.any { lowerBody.contains(it) }) {
            return ClassifiedFault(
                category = UpstreamFaultCategory.NON_RETRYABLE_TERMINAL_ERROR,
                code = UpstreamFaultCode.CONTEXT_EXHAUSTED_DETECTED,
                httpStatus = status,
                message = bodyText.ifBlank { "Context window exhausted (HTTP 400)" },
            )
        }

        if (status == 401 || status == 403 || status == 404) {
            return ClassifiedFault(
                category = UpstreamFaultCategory.NON_RETRYABLE_TERMINAL_ERROR,
                code = UpstreamFaultCode.AUTH_REJECTED,
                httpStatus = status,
                message = bodyText.ifBlank { "Upstream rejected request with HTTP $status" },
            )
        }

        if (status == 408 || status == 425 || status == 429 || status in 500..504 || status in 520..524) {
            return ClassifiedFault(
                category = UpstreamFaultCategory.RETRYABLE_TRANSIENT_FAULT,
                code = UpstreamFaultCode.TRANSIENT_HTTP_OR_IO,
                httpStatus = status,
                message = bodyText.ifBlank { "Transient upstream HTTP $status" },
                retryAfterSeconds = retryAfterHeader?.trim()?.toLongOrNull(),
            )
        }

        return ClassifiedFault(
            category = UpstreamFaultCategory.NON_RETRYABLE_TERMINAL_ERROR,
            code = UpstreamFaultCode.AUTH_REJECTED,
            httpStatus = status,
            message = bodyText.ifBlank { "Upstream terminal error HTTP $status" },
        )
    }

    fun classifyIoFailure(err: IOException, isStall: Boolean = false): ClassifiedFault =
        ClassifiedFault(
            category = UpstreamFaultCategory.RETRYABLE_TRANSIENT_FAULT,
            code = if (isStall) UpstreamFaultCode.SSE_STREAM_STALL else UpstreamFaultCode.TRANSIENT_HTTP_OR_IO,
            httpStatus = 502,
            message = err.message ?: "Upstream network I/O error",
        )
}

enum class ToolIdempotencyClass(val wireName: String) {
    PURE_READ_IDEMPOTENT("PURE_READ_IDEMPOTENT"),
    DETERMINISTIC_FILE_MUTATION("DETERMINISTIC_FILE_MUTATION"),
    SIDE_EFFECTING_SHELL_OR_NET("SIDE_EFFECTING_SHELL_OR_NET");

    val isMutating: Boolean
        get() = this != PURE_READ_IDEMPOTENT
}

data class ParsedToolCall(
    val toolCallId: String,
    val toolName: String,
    val idempotencyClass: ToolIdempotencyClass,
    val targetRelativePaths: List<String>,
    val sanitizedArgumentsJson: String,
    val recognizedSchema: Boolean = true,
)

data class SseFrame(
    val eventName: String? = null,
    val data: String,
)

object SseToolCallParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun classifyTool(toolName: String, argsJson: String): ToolIdempotencyClass =
        when (toolName.lowercase()) {
            "read", "glob", "grep", "websearch" -> ToolIdempotencyClass.PURE_READ_IDEMPOTENT
            "webfetch" -> {
                val method = runCatching {
                    json.parseToJsonElement(argsJson).jsonObject["method"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                if (method == null || method.equals("GET", ignoreCase = true)) {
                    ToolIdempotencyClass.PURE_READ_IDEMPOTENT
                } else {
                    ToolIdempotencyClass.SIDE_EFFECTING_SHELL_OR_NET
                }
            }
            "write", "edit", "patch" -> ToolIdempotencyClass.DETERMINISTIC_FILE_MUTATION
            // `shell`, `subagent`, and ANY unknown tool fail-closed to SIDE_EFFECTING_SHELL_OR_NET (SRV-07 Fix)
            else -> ToolIdempotencyClass.SIDE_EFFECTING_SHELL_OR_NET
        }

    fun hasTerminalCondition(
        frames: List<SseFrame>,
        cleanEof: Boolean,
        isGeminiRoute: Boolean,
    ): Boolean {
        for (frame in frames) {
            if (frame.data.trim() == "[DONE]") return true
            if (frame.eventName == "message_stop" || frame.eventName == "response.completed") return true
            if (frame.data.contains("\"type\":\"message_stop\"") ||
                frame.data.contains("\"type\":\"response.completed\"") ||
                frame.data.contains("\"finish_reason\":\"tool_calls\"") ||
                frame.data.contains("\"finish_reason\":\"stop\"")
            ) {
                return true
            }
        }
        // SRV-09 / RT-18 Fix: Gemini SSE ends on clean EOF after emitting a final frame / finishReason
        if (cleanEof && frames.isNotEmpty() && isGeminiRoute) {
            return frames.any { it.data.contains("\"finishReason\"") || it.data.contains("\"candidates\"") }
        }
        return false
    }

    fun extractToolCalls(frames: List<SseFrame>, isCustomRoute: Boolean): List<ParsedToolCall> {
        val openAiCalls = LinkedHashMap<Int, OpenAiAcc>()
        val anthropicCalls = LinkedHashMap<Int, AnthropicAcc>()
        val geminiCalls = ArrayList<ParsedToolCall>()
        var anyParsedJson = false

        for (frame in frames) {
            val payload = frame.data.trim()
            if (payload.isEmpty() || payload == "[DONE]") continue
            val root = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: continue
            anyParsedJson = true

            // 1. OpenAI Chat Completions `choices[].delta.tool_calls[]` or `choices[].message.tool_calls[]`
            val choices = root["choices"] as? JsonArray
            if (choices != null) {
                for (choiceEl in choices) {
                    val choiceObj = choiceEl as? JsonObject ?: continue
                    val deltaObj = (choiceObj["delta"] as? JsonObject) ?: (choiceObj["message"] as? JsonObject)
                    val tcArray = deltaObj?.get("tool_calls") as? JsonArray
                    if (tcArray != null) {
                        for (tcEl in tcArray) {
                            val tc = tcEl as? JsonObject ?: continue
                            val idx = tc["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                            val acc = openAiCalls.getOrPut(idx) { OpenAiAcc() }
                            tc["id"]?.jsonPrimitive?.contentOrNull?.let { acc.id = it }
                            val fn = tc["function"] as? JsonObject
                            fn?.get("name")?.jsonPrimitive?.contentOrNull?.let { acc.name = it }
                            fn?.get("arguments")?.jsonPrimitive?.contentOrNull?.let { acc.args.append(it) }
                        }
                    }
                    // Legacy OpenAI `function_call`
                    val fcObj = deltaObj?.get("function_call") as? JsonObject
                    if (fcObj != null) {
                        val acc = openAiCalls.getOrPut(-1) { OpenAiAcc(id = "fc_0") }
                        fcObj["name"]?.jsonPrimitive?.contentOrNull?.let { acc.name = it }
                        fcObj["arguments"]?.jsonPrimitive?.contentOrNull?.let { acc.args.append(it) }
                    }
                }
            }

            // 2. OpenAI Responses API `response.output_item.done` / `item.type == "function_call"`
            val itemObj = root["item"] as? JsonObject
            if (itemObj != null && itemObj["type"]?.jsonPrimitive?.contentOrNull == "function_call") {
                val id = itemObj["call_id"]?.jsonPrimitive?.contentOrNull
                    ?: itemObj["id"]?.jsonPrimitive?.contentOrNull
                    ?: "resp_${geminiCalls.size}"
                val name = itemObj["name"]?.jsonPrimitive?.contentOrNull
                val args = itemObj["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}"
                if (!name.isNullOrBlank()) {
                    geminiCalls += buildToolCall(id, name, args)
                }
            }

            // 3. Anthropic `content_block_start` (`tool_use`) + `content_block_delta` (`input_json_delta`) + `message.content`
            val evtType = frame.eventName ?: root["type"]?.jsonPrimitive?.contentOrNull
            if (evtType == "content_block_start") {
                val idx = root["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                val block = root["content_block"] as? JsonObject
                if (block != null && block["type"]?.jsonPrimitive?.contentOrNull == "tool_use") {
                    val acc = anthropicCalls.getOrPut(idx) { AnthropicAcc() }
                    block["id"]?.jsonPrimitive?.contentOrNull?.let { acc.id = it }
                    block["name"]?.jsonPrimitive?.contentOrNull?.let { acc.name = it }
                    val inlineInput = block["input"] as? JsonObject
                    if (inlineInput != null && inlineInput.isNotEmpty()) {
                        acc.args.append(inlineInput.toString())
                    }
                }
            } else if (evtType == "content_block_delta") {
                val idx = root["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                val delta = root["delta"] as? JsonObject
                if (delta != null && delta["type"]?.jsonPrimitive?.contentOrNull == "input_json_delta") {
                    val partial = delta["partial_json"]?.jsonPrimitive?.contentOrNull
                    if (partial != null) {
                        anthropicCalls[idx]?.args?.append(partial)
                    }
                }
            }

            // 4. Gemini `candidates[].content.parts[].functionCall`
            val candidates = root["candidates"] as? JsonArray
            if (candidates != null) {
                for (cand in candidates) {
                    val parts = ((cand as? JsonObject)?.get("content") as? JsonObject)?.get("parts") as? JsonArray ?: continue
                    for (partEl in parts) {
                        val fc = (partEl as? JsonObject)?.get("functionCall") as? JsonObject ?: continue
                        val name = fc["name"]?.jsonPrimitive?.contentOrNull ?: continue
                        val id = fc["id"]?.jsonPrimitive?.contentOrNull ?: "gem_${geminiCalls.size}"
                        val argsStr = (fc["args"] as? JsonObject)?.toString() ?: "{}"
                        geminiCalls += buildToolCall(id, name, argsStr)
                    }
                }
            }
        }

        val combined = ArrayList<ParsedToolCall>()
        openAiCalls.values.forEach { acc ->
            val name = acc.name
            if (!name.isNullOrBlank()) {
                combined += buildToolCall(
                    id = acc.id ?: "oa_${combined.size}",
                    name = name,
                    rawArgs = acc.args.toString().ifBlank { "{}" },
                )
            }
        }
        anthropicCalls.values.forEach { acc ->
            val name = acc.name
            if (!name.isNullOrBlank()) {
                combined += buildToolCall(
                    id = acc.id ?: "ant_${combined.size}",
                    name = name,
                    rawArgs = acc.args.toString().ifBlank { "{}" },
                )
            }
        }
        combined += geminiCalls

        if (combined.isEmpty() && isCustomRoute && !anyParsedJson && frames.isNotEmpty()) {
            // Unrecognized custom provider SSE schema: fail safely with undo_backup_created = false
            return listOf(
                ParsedToolCall(
                    toolCallId = "unknown_custom_schema",
                    toolName = "unknown_custom_tool",
                    idempotencyClass = ToolIdempotencyClass.SIDE_EFFECTING_SHELL_OR_NET,
                    targetRelativePaths = emptyList(),
                    sanitizedArgumentsJson = "{}",
                    recognizedSchema = false,
                ),
            )
        }
        return combined
    }

    private fun buildToolCall(id: String, name: String, rawArgs: String): ParsedToolCall {
        val idemp = classifyTool(name, rawArgs)
        val targetPaths = extractRelativeTargetPaths(rawArgs)
        return ParsedToolCall(
            toolCallId = id,
            toolName = name,
            idempotencyClass = idemp,
            targetRelativePaths = targetPaths,
            sanitizedArgumentsJson = redactSecrets(rawArgs),
            recognizedSchema = true,
        )
    }

    private fun extractRelativeTargetPaths(rawArgs: String): List<String> {
        val obj = runCatching { json.parseToJsonElement(rawArgs).jsonObject }.getOrNull() ?: return emptyList()
        val candidates = ArrayList<String>()
        for (key in listOf("filePath", "file_path", "path", "targetFile", "target_file", "file")) {
            obj[key]?.jsonPrimitive?.contentOrNull?.let { if (it.isNotBlank()) candidates += it }
        }
        val filesArr = obj["files"] as? JsonArray
        filesArr?.forEach { el ->
            el.jsonPrimitive.contentOrNull?.let { if (it.isNotBlank()) candidates += it }
        }
        return candidates.distinct()
    }

    fun redactSecrets(input: String): String =
        input
            .replace(Regex("""(sk-[A-Za-z0-9_-]{10,}|ghp_[A-Za-z0-9]{10,}|ovgit_[A-Za-z0-9]{10,})"""), "[REDACTED]")
            .replace(Regex("""("?(?:apiKey|api_key|token|password|authorization|secret)"?\s*[:=]\s*"?)[^"\s,}]+""", RegexOption.IGNORE_CASE), "$1[REDACTED]")

    private data class OpenAiAcc(var id: String? = null, var name: String? = null, val args: StringBuilder = StringBuilder())
    private data class AnthropicAcc(var id: String? = null, var name: String? = null, val args: StringBuilder = StringBuilder())
}
