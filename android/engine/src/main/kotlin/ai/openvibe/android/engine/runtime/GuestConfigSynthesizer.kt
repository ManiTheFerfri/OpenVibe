// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.runtime

import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.preferences.ApiProfile
import android.system.Os
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.io.File

data class SynthesizedGuestConfig(
    val configDir: File,
    val opencodeJsonFile: File,
    val rulesFile: File,
    val opencodeJson: String,
    val rulesMarkdown: String,
)

/**
 * Synthesizes read-only Zone-1 `opencode.json` + `OPENVIBE_RUNTIME_RULES.md` mounted at
 * `/run/openvibe-config` (`-EROFS` enforced inside `libproot.so`, Section 1.6).
 */
class GuestConfigSynthesizer(
    private val runtimeRulesLoader: () -> String,
) {
    fun synthesizeOpenCodeV2Config(
        interceptorPort: Int,
        proxyToken: String,
        activeProfile: ApiProfile,
        activeModelId: String,
        enableExperimentalLsp: Boolean,
        totalRamBytes: Long = DEFAULT_ASSUMED_RAM_BYTES,
        guestConfigDir: File,
        projectWorkspaceDir: File? = null,
        includeWorkspaceAgentsMd: Boolean = false,
        customModelDisplayName: String? = null,
        enableOtherProviders: Boolean = false,
    ): SynthesizedGuestConfig {
        require(interceptorPort in 1..65535) { "Invalid interceptorPort: $interceptorPort" }
        require(proxyToken.isNotBlank()) { "proxyToken must not be blank" }

        guestConfigDir.mkdirs()
        runCatching { Os.chmod(guestConfigDir.absolutePath, 493) } // 0755

        val rulesMarkdown = runtimeRulesLoader()
        val rulesFile = File(guestConfigDir, RUNTIME_RULES_FILENAME)
        if (rulesFile.exists()) {
            runCatching { Os.chmod(rulesFile.absolutePath, 420) } // 0644 before atomic rename
        }
        AtomicFilePersistence.writeBytesBlocking(rulesFile, rulesMarkdown.toByteArray(Charsets.UTF_8))
        runCatching { Os.chmod(rulesFile.absolutePath, 292) } // 0444

        val resolvedModel = activeModelId.trim().ifEmpty { defaultModelFor(activeProfile) }
        val allowExperimentalLsp = enableExperimentalLsp && totalRamBytes > HIGH_RAM_THRESHOLD_BYTES

        val instructionsList = buildList {
            add("$GUEST_CONFIG_CONTAINER_PATH/$RUNTIME_RULES_FILENAME")
            if (includeWorkspaceAgentsMd && projectWorkspaceDir != null) {
                val agentsMd = File(projectWorkspaceDir, "AGENTS.md")
                if (agentsMd.isFile) {
                    add("/workspace/${projectWorkspaceDir.name}/AGENTS.md")
                }
            }
        }

        val configElement: JsonObject = buildJsonObject {
            put("\$schema", JsonPrimitive("https://opencode.ai/config.json"))
            put("update", JsonPrimitive("disable"))
            if (allowExperimentalLsp) {
                put("lsp", buildJsonObject {})
            } else {
                put("lsp", JsonPrimitive(false))
            }
            put("share", JsonPrimitive("disabled"))
            put("automations", JsonPrimitive(false))
            put("warming", JsonPrimitive(false))
            put("plugins", buildJsonArray {})
            put("mcp", buildJsonObject {})
            put("instructions", buildJsonArray { instructionsList.forEach { add(JsonPrimitive(it)) } })
            put("model", JsonPrimitive(resolvedModel))
            val activeProviderId = providerIdFor(activeProfile)
            if (!enableOtherProviders) {
                val allowedProviders = linkedSetOf("opencode").apply {
                    if (activeProviderId != null) add(activeProviderId)
                }
                put(
                    "enabled_providers",
                    buildJsonArray {
                        allowedProviders.forEach { add(JsonPrimitive(it)) }
                    },
                )
            }
            put(
                "providers",
                buildJsonObject {
                    val zenApiKey = if (activeProfile == ApiProfile.ZEN_FREE_TIER) "public" else VAULT_MANAGED_KEY
                    put(
                        "opencode",
                        providerConfig(
                            baseUrl = "http://127.0.0.1:$interceptorPort/v1/proxy/zen-openai",
                            apiKey = zenApiKey,
                            proxyToken = proxyToken,
                        ),
                    )
                    if (enableOtherProviders) {
                        put(
                            "zen-anthropic",
                            providerConfig(
                                baseUrl = "http://127.0.0.1:$interceptorPort/v1/proxy/zen-anthropic",
                                apiKey = zenApiKey,
                                proxyToken = proxyToken,
                            ),
                        )
                        put(
                            "zen-google",
                            providerConfig(
                                baseUrl = "http://127.0.0.1:$interceptorPort/v1/proxy/zen-google",
                                apiKey = zenApiKey,
                                proxyToken = proxyToken,
                            ),
                        )
                    }
                    if (enableOtherProviders || activeProfile == ApiProfile.ANTHROPIC_BYOK) {
                        put(
                            "anthropic",
                            providerConfig(
                                baseUrl = "http://127.0.0.1:$interceptorPort/v1/proxy/anthropic",
                                apiKey = VAULT_MANAGED_KEY,
                                proxyToken = proxyToken,
                            ),
                        )
                    }
                    if (enableOtherProviders || activeProfile == ApiProfile.OPENAI_BYOK) {
                        put(
                            "openai",
                            providerConfig(
                                baseUrl = "http://127.0.0.1:$interceptorPort/v1/proxy/openai",
                                apiKey = VAULT_MANAGED_KEY,
                                proxyToken = proxyToken,
                            ),
                        )
                    }
                    if (enableOtherProviders || activeProfile == ApiProfile.GEMINI_BYOK) {
                        put(
                            "google",
                            providerConfig(
                                baseUrl = "http://127.0.0.1:$interceptorPort/v1/proxy/gemini",
                                apiKey = VAULT_MANAGED_KEY,
                                proxyToken = proxyToken,
                            ),
                        )
                    }
                    if (enableOtherProviders || activeProfile == ApiProfile.OPENROUTER_BYOK) {
                        put(
                            "openrouter",
                            providerConfig(
                                baseUrl = "http://127.0.0.1:$interceptorPort/v1/proxy/openrouter",
                                apiKey = VAULT_MANAGED_KEY,
                                proxyToken = proxyToken,
                            ),
                        )
                    }
                    if (activeProfile == ApiProfile.CUSTOM_OPENAI_BYOK) {
                        val customModelKey = resolvedModel.substringAfter('/', missingDelimiterValue = resolvedModel)
                            .ifBlank { "custom-model" }
                        val customDisplay = customModelDisplayName?.takeIf { it.isNotBlank() } ?: customModelKey
                        put(
                            "custom",
                            buildJsonObject {
                                put("package", JsonPrimitive("@ai-sdk/openai-compatible"))
                                put(
                                    "settings",
                                    buildJsonObject {
                                        put("baseURL", JsonPrimitive("http://127.0.0.1:$interceptorPort/v1/proxy/custom"))
                                        put("apiKey", JsonPrimitive(VAULT_MANAGED_KEY))
                                    },
                                )
                                put(
                                    "headers",
                                    buildJsonObject {
                                        put("x-openvibe-proxy-token", JsonPrimitive(proxyToken))
                                    },
                                )
                                put(
                                    "models",
                                    buildJsonObject {
                                        put(
                                            customModelKey,
                                            buildJsonObject {
                                                put("name", JsonPrimitive(customDisplay))
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    }
                },
            )
        }

        val jsonText = compactJson.encodeToString(JsonObject.serializer(), configElement)
        val opencodeJsonFile = File(guestConfigDir, OPENCODE_JSON_FILENAME)
        if (opencodeJsonFile.exists()) {
            runCatching { Os.chmod(opencodeJsonFile.absolutePath, 420) } // 0644
        }
        AtomicFilePersistence.writeBytesBlocking(opencodeJsonFile, jsonText.toByteArray(Charsets.UTF_8))
        runCatching { Os.chmod(opencodeJsonFile.absolutePath, 292) } // 0444

        return SynthesizedGuestConfig(
            configDir = guestConfigDir,
            opencodeJsonFile = opencodeJsonFile,
            rulesFile = rulesFile,
            opencodeJson = jsonText,
            rulesMarkdown = rulesMarkdown,
        )
    }

    private fun providerConfig(
        baseUrl: String,
        apiKey: String,
        proxyToken: String,
    ): JsonObject = buildJsonObject {
        put(
            "settings",
            buildJsonObject {
                put("baseURL", JsonPrimitive(baseUrl))
                put("apiKey", JsonPrimitive(apiKey))
            },
        )
        put(
            "headers",
            buildJsonObject {
                put("x-openvibe-proxy-token", JsonPrimitive(proxyToken))
            },
        )
    }

    companion object {
        const val GUEST_CONFIG_CONTAINER_PATH = "/run/openvibe-config"
        const val OPENCODE_JSON_FILENAME = "opencode.json"
        const val RUNTIME_RULES_FILENAME = "OPENVIBE_RUNTIME_RULES.md"
        const val VAULT_MANAGED_KEY = "openvibe-vault-managed"
        const val HIGH_RAM_THRESHOLD_BYTES = 8L * 1024L * 1024L * 1024L
        const val DEFAULT_ASSUMED_RAM_BYTES = 6L * 1024L * 1024L * 1024L

        private val compactJson = Json {
            prettyPrint = false
        }

        fun providerIdFor(profile: ApiProfile): String? = when (profile) {
            ApiProfile.ZEN_FREE_TIER, ApiProfile.ZEN_PRO_BYOK -> "opencode"
            ApiProfile.ANTHROPIC_BYOK -> "anthropic"
            ApiProfile.OPENAI_BYOK -> "openai"
            ApiProfile.GEMINI_BYOK -> "google"
            ApiProfile.OPENROUTER_BYOK -> "openrouter"
            ApiProfile.CUSTOM_OPENAI_BYOK -> "custom"
        }

        fun defaultModelFor(profile: ApiProfile): String = when (profile) {
            ApiProfile.ZEN_FREE_TIER -> "opencode/big-pickle"
            ApiProfile.ZEN_PRO_BYOK -> "opencode/claude-sonnet-4-5"
            ApiProfile.ANTHROPIC_BYOK -> "anthropic/claude-sonnet-4-5"
            ApiProfile.OPENAI_BYOK -> "openai/gpt-5"
            ApiProfile.GEMINI_BYOK -> "google/gemini-2.5-pro"
            ApiProfile.OPENROUTER_BYOK -> "openrouter/anthropic/claude-sonnet-4-5"
            ApiProfile.CUSTOM_OPENAI_BYOK -> "custom/default"
        }
    }
}
