// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.guardrails

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest

data class GuardrailInjectionResult(
    val canonicalBodyBytes: ByteArray,
    val canonicalRequestBodySha256: String,
    val sentinelInjected: Boolean,
)

class SystemPromptGuardrailInjector(
    private val rulesTextProvider: () -> String,
    private val expectedRulesSha256Hex: String? = null,
) {
    constructor(context: Context, expectedRulesSha256Hex: String? = null) : this(
        rulesTextProvider = {
            context.assets.open(RULES_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
        },
        expectedRulesSha256Hex = expectedRulesSha256Hex,
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun loadVerifiedRules(): String {
        val text = rulesTextProvider()
        require(text.contains(CONSTITUTION_SENTINEL)) {
            "OPENVIBE_RUNTIME_RULES missing mandatory sentinel $CONSTITUTION_SENTINEL"
        }
        expectedRulesSha256Hex?.let { expected ->
            val actual = sha256Hex(text.toByteArray(Charsets.UTF_8))
            require(actual.equals(expected, ignoreCase = true)) {
                "OPENVIBE_RUNTIME_RULES SHA-256 mismatch: expected=$expected actual=$actual"
            }
        }
        return text
    }

    /**
     * Prepends the shared constitution into outgoing LLM requests **before**
     * computing `canonicalRequestBodySha256` or sealing `frozen_request.snapshot`.
     */
    fun injectPreHash(rawBodyBytes: ByteArray, routeSlug: String): GuardrailInjectionResult {
        if (rawBodyBytes.isEmpty()) {
            return GuardrailInjectionResult(rawBodyBytes, sha256Hex(rawBodyBytes), sentinelInjected = false)
        }
        val rules = loadVerifiedRules()
        val rawStr = rawBodyBytes.toString(Charsets.UTF_8)
        val parsedObj = runCatching { json.parseToJsonElement(rawStr).jsonObject }.getOrNull()
        if (parsedObj == null) {
            return GuardrailInjectionResult(rawBodyBytes, sha256Hex(rawBodyBytes), sentinelInjected = false)
        }

        if (hasSystemConstitutionSentinel(parsedObj, routeSlug)) {
            return GuardrailInjectionResult(rawBodyBytes, sha256Hex(rawBodyBytes), sentinelInjected = true)
        }

        val transformed = when {
            routeSlug.endsWith("anthropic") -> injectAnthropic(parsedObj, rules)
            routeSlug.endsWith("google") || routeSlug == "gemini" -> injectGemini(parsedObj, rules)
            else -> injectOpenAi(parsedObj, rules)
        }
        val canonicalBytes = json.encodeToString(JsonObject.serializer(), transformed).toByteArray(Charsets.UTF_8)
        return GuardrailInjectionResult(
            canonicalBodyBytes = canonicalBytes,
            canonicalRequestBodySha256 = sha256Hex(canonicalBytes),
            sentinelInjected = true,
        )
    }

    private fun hasSystemConstitutionSentinel(obj: JsonObject, routeSlug: String): Boolean = when {
        routeSlug.endsWith("anthropic") -> {
            when (val sys = obj["system"]) {
                is JsonPrimitive -> sys.contentOrNull?.contains(CONSTITUTION_SENTINEL) == true
                is JsonArray -> sys.any { el ->
                    ((el as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull?.contains(CONSTITUTION_SENTINEL) == true
                }
                else -> false
            }
        }
        routeSlug.endsWith("google") || routeSlug == "gemini" -> {
            val sysObj = (obj["systemInstruction"] as? JsonObject) ?: (obj["system_instruction"] as? JsonObject)
            val parts = sysObj?.get("parts") as? JsonArray
            parts?.any { part ->
                ((part as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull?.contains(CONSTITUTION_SENTINEL) == true
            } == true
        }
        else -> {
            val messages = obj["messages"] as? JsonArray
            val hasInMessages = messages?.any { msg ->
                val msgObj = msg as? JsonObject ?: return@any false
                val role = (msgObj["role"] as? JsonPrimitive)?.contentOrNull
                val content = (msgObj["content"] as? JsonPrimitive)?.contentOrNull
                (role == "system" || role == "developer") && content?.contains(CONSTITUTION_SENTINEL) == true
            } == true
            val instr = (obj["instructions"] as? JsonPrimitive)?.contentOrNull
            hasInMessages || (instr?.contains(CONSTITUTION_SENTINEL) == true)
        }
    }

    private fun injectOpenAi(obj: JsonObject, rules: String): JsonObject {
        val map = obj.toMutableMap()
        val messages = obj["messages"] as? JsonArray
        if (messages != null) {
            val sysMsg = buildJsonObject {
                put("role", JsonPrimitive("system"))
                put("content", JsonPrimitive(rules))
            }
            map["messages"] = JsonArray(listOf(sysMsg) + messages)
            return JsonObject(map)
        }
        // OpenAI Responses API uses top-level `instructions` + `input`
        val existingInstr = (obj["instructions"] as? JsonPrimitive)?.contentOrNull
        map["instructions"] = if (existingInstr.isNullOrBlank()) {
            JsonPrimitive(rules)
        } else {
            JsonPrimitive("$rules\n\n$existingInstr")
        }
        return JsonObject(map)
    }

    private fun injectAnthropic(obj: JsonObject, rules: String): JsonObject {
        val map = obj.toMutableMap()
        val currentSystem: JsonElement? = obj["system"]
        map["system"] = when (currentSystem) {
            null -> JsonPrimitive(rules)
            is JsonPrimitive -> JsonPrimitive("$rules\n\n${currentSystem.content}")
            is JsonArray -> JsonArray(
                listOf(
                    buildJsonObject {
                        put("type", JsonPrimitive("text"))
                        put("text", JsonPrimitive(rules))
                    },
                ) + currentSystem,
            )
            else -> JsonPrimitive(rules)
        }
        return JsonObject(map)
    }

    private fun injectGemini(obj: JsonObject, rules: String): JsonObject {
        val map = obj.toMutableMap()
        val keyName = if (obj.containsKey("system_instruction") && !obj.containsKey("systemInstruction")) {
            "system_instruction"
        } else {
            "systemInstruction"
        }
        val existingSys = obj[keyName] as? JsonObject
        val existingParts = (existingSys?.get("parts") as? JsonArray)?.toList().orEmpty()
        val injectedPart = buildJsonObject {
            put("text", JsonPrimitive(rules))
        }
        map[keyName] = buildJsonObject {
            put("role", JsonPrimitive("user"))
            put("parts", JsonArray(listOf(injectedPart) + existingParts))
        }
        return JsonObject(map)
    }

    companion object {
        const val RULES_ASSET_PATH = "guardrails/OPENVIBE_RUNTIME_RULES.md"
        const val CONSTITUTION_SENTINEL = "[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]"

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
