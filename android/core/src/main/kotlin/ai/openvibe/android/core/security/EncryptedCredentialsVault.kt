// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.security

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.system.Os
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class VaultHealthState {
    HEALTHY,
    KEY_INVALIDATED_REENTRY_NEEDED,
}

/**
 * Abstraction over AES-256-GCM encryption/decryption so live builds use hardware-backed
 * `AndroidKeyStore` directly while JVM unit tests can inject deterministic key invalidation.
 */
interface VaultCipherBackend {
    fun encrypt(alias: String, aad: ByteArray, plaintext: ByteArray, requireUserAuth: Boolean = false): ByteArray
    fun decrypt(alias: String, aad: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray
    fun deleteKey(alias: String)
}

class AndroidKeyStoreCipherBackend : VaultCipherBackend {
    override fun encrypt(
        alias: String,
        aad: ByteArray,
        plaintext: ByteArray,
        requireUserAuth: Boolean,
    ): ByteArray {
        val key = getOrCreateKey(alias, requireUserAuth)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad)
        val iv = cipher.iv
        require(iv.size == IV_BYTES) { "Expected 12-byte GCM IV, got ${iv.size}" }
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(1 + IV_BYTES + ciphertext.size).apply {
            this[0] = FORMAT_VERSION
            System.arraycopy(iv, 0, this, 1, IV_BYTES)
            System.arraycopy(ciphertext, 0, this, 1 + IV_BYTES, ciphertext.size)
        }
    }

    override fun decrypt(
        alias: String,
        aad: ByteArray,
        iv: ByteArray,
        ciphertextWithTag: ByteArray,
    ): ByteArray {
        val key = getExistingKey(alias) ?: throw AEADBadTagException("Missing Keystore key for alias=$alias")
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextWithTag)
    }

    override fun deleteKey(alias: String) {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
    }

    private fun getExistingKey(alias: String): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.getKey(alias, null) as? SecretKey
    }

    private fun getOrCreateKey(alias: String, requireUserAuth: Boolean): SecretKey {
        getExistingKey(alias)?.let { return it }
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
        if (requireUserAuth) {
            builder.setUserAuthenticationRequired(true)
            builder.setUserAuthenticationParameters(
                300,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            )
        }
        keyGen.init(builder.build())
        return keyGen.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        const val FORMAT_VERSION: Byte = 0x03
        const val IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}

/**
 * Software AES-256-GCM backend strictly for pure JVM unit tests (with optional fault hooks).
 * Production builds always use [AndroidKeyStoreCipherBackend].
 */
class InMemoryTestCipherBackend(
    private val random: SecureRandom = SecureRandom(),
) : VaultCipherBackend {
    private val keys = HashMap<String, SecretKey>()
    var failNextDecryptWithInvalidation: Boolean = false
    var failNextEncryptWithInvalidation: Boolean = false

    override fun encrypt(
        alias: String,
        aad: ByteArray,
        plaintext: ByteArray,
        requireUserAuth: Boolean,
    ): ByteArray {
        if (failNextEncryptWithInvalidation) {
            failNextEncryptWithInvalidation = false
            throw KeyPermanentlyInvalidatedException("Simulated key invalidation")
        }
        val key = keys.getOrPut(alias) {
            val kg = KeyGenerator.getInstance("AES")
            kg.init(256, random)
            kg.generateKey()
        }
        val iv = ByteArray(AndroidKeyStoreCipherBackend.IV_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(AndroidKeyStoreCipherBackend.GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(1 + iv.size + ciphertext.size).apply {
            this[0] = AndroidKeyStoreCipherBackend.FORMAT_VERSION
            System.arraycopy(iv, 0, this, 1, iv.size)
            System.arraycopy(ciphertext, 0, this, 1 + iv.size, ciphertext.size)
        }
    }

    override fun decrypt(
        alias: String,
        aad: ByteArray,
        iv: ByteArray,
        ciphertextWithTag: ByteArray,
    ): ByteArray {
        if (failNextDecryptWithInvalidation) {
            failNextDecryptWithInvalidation = false
            throw KeyPermanentlyInvalidatedException("Simulated key invalidation")
        }
        val key = keys[alias] ?: throw AEADBadTagException("Missing key")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(AndroidKeyStoreCipherBackend.GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextWithTag)
    }

    override fun deleteKey(alias: String) {
        keys.remove(alias)
    }
}

@Serializable
private data class VaultEnvelope(
    val version: Int = 3,
    val slots: Map<String, String> = emptyMap(),
)

/**
 * Hardware-backed AES-256-GCM secret vault (`<filesDir>/security/openvibe_secrets.bin`, Section 8.3.2).
 *
 * Envelope format per slot: `Base64([0x03][12-byte IV][Ciphertext][16-byte GCM Tag])` with
 * `slot_id` bound as GCM AAD.
 *
 * Fails closed on [KeyPermanentlyInvalidatedException] or [AEADBadTagException]: deletes unreadable
 * `openvibe_secrets.bin`, reverts `pref_api_profile` to `ZEN_FREE_TIER`, and transitions
 * [healthState] to [VaultHealthState.KEY_INVALIDATED_REENTRY_NEEDED].
 */
class EncryptedCredentialsVault(
    private val vaultFile: File,
    private val cipherBackend: VaultCipherBackend,
    private val onKeyInvalidated: suspend () -> Unit = {},
) {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val _healthState = MutableStateFlow(VaultHealthState.HEALTHY)
    val healthState: StateFlow<VaultHealthState> = _healthState.asStateFlow()

    suspend fun putSecret(slotId: String, secretUtf8: String, requireUserAuth: Boolean = false) {
        val plainBytes = secretUtf8.toByteArray(Charsets.UTF_8)
        try {
            putSecretBytes(slotId, plainBytes, requireUserAuth)
        } finally {
            plainBytes.fill(0)
        }
    }

    suspend fun putSecretBytes(slotId: String, secretBytes: ByteArray, requireUserAuth: Boolean = false) {
        mutex.withLock {
            val existing = loadEnvelopeOrRecoverLocked()
            val alias = if (requireUserAuth) USER_AUTH_KEY_ALIAS else MASTER_KEY_ALIAS
            val payload = try {
                cipherBackend.encrypt(
                    alias = alias,
                    aad = slotId.toByteArray(Charsets.UTF_8),
                    plaintext = secretBytes,
                    requireUserAuth = requireUserAuth,
                )
            } catch (e: KeyPermanentlyInvalidatedException) {
                handleInvalidationLocked(e)
                throw e
            } catch (e: Exception) {
                if (e.cause is KeyPermanentlyInvalidatedException) {
                    handleInvalidationLocked(e)
                }
                throw e
            }
            val encoded = Base64.getEncoder().encodeToString(payload)
            val next = existing.copy(slots = existing.slots + (slotId to encoded))
            persistEnvelopeLocked(next)
            _healthState.value = VaultHealthState.HEALTHY
        }
    }

    suspend fun getSecret(slotId: String, requireUserAuth: Boolean = false): String? {
        val bytes = getSecretBytes(slotId, requireUserAuth) ?: return null
        return try {
            bytes.toString(Charsets.UTF_8)
        } finally {
            bytes.fill(0)
        }
    }

    suspend fun getSecretBytes(slotId: String, requireUserAuth: Boolean = false): ByteArray? =
        mutex.withLock {
            val envelope = loadEnvelopeOrRecoverLocked()
            val encoded = envelope.slots[slotId] ?: return null
            val raw = runCatching { Base64.getDecoder().decode(encoded) }.getOrElse {
                handleInvalidationLocked(AEADBadTagException("Corrupted base64 in slot $slotId"))
                return null
            }
            val minLen = 1 + AndroidKeyStoreCipherBackend.IV_BYTES + 16
            if (raw.size < minLen || raw[0] != AndroidKeyStoreCipherBackend.FORMAT_VERSION) {
                handleInvalidationLocked(AEADBadTagException("Unsupported envelope version for slot $slotId"))
                return null
            }
            val iv = raw.copyOfRange(1, 1 + AndroidKeyStoreCipherBackend.IV_BYTES)
            val cipherWithTag = raw.copyOfRange(1 + AndroidKeyStoreCipherBackend.IV_BYTES, raw.size)
            val alias = if (requireUserAuth) USER_AUTH_KEY_ALIAS else MASTER_KEY_ALIAS
            return try {
                cipherBackend.decrypt(
                    alias = alias,
                    aad = slotId.toByteArray(Charsets.UTF_8),
                    iv = iv,
                    ciphertextWithTag = cipherWithTag,
                )
            } catch (e: KeyPermanentlyInvalidatedException) {
                handleInvalidationLocked(e)
                null
            } catch (e: AEADBadTagException) {
                handleInvalidationLocked(e)
                null
            } catch (e: Exception) {
                if (e.cause is KeyPermanentlyInvalidatedException || e.cause is AEADBadTagException) {
                    handleInvalidationLocked(e)
                    null
                } else {
                    throw e
                }
            }
        }

    suspend fun removeSecret(slotId: String) {
        mutex.withLock {
            val envelope = loadEnvelopeOrRecoverLocked()
            if (!envelope.slots.containsKey(slotId)) return
            persistEnvelopeLocked(envelope.copy(slots = envelope.slots - slotId))
        }
    }

    suspend fun listSlots(): Set<String> = mutex.withLock {
        loadEnvelopeOrRecoverLocked().slots.keys
    }

    suspend fun clearAll() {
        mutex.withLock {
            if (vaultFile.exists()) vaultFile.delete()
            runCatching { cipherBackend.deleteKey(MASTER_KEY_ALIAS) }
            runCatching { cipherBackend.deleteKey(USER_AUTH_KEY_ALIAS) }
            _healthState.value = VaultHealthState.HEALTHY
        }
    }

    private suspend fun loadEnvelopeOrRecoverLocked(): VaultEnvelope {
        val raw = AtomicFilePersistence.readUtf8OrNull(vaultFile) ?: return VaultEnvelope()
        return try {
            json.decodeFromString<VaultEnvelope>(raw)
        } catch (e: Exception) {
            handleInvalidationLocked(e)
            VaultEnvelope()
        }
    }

    private suspend fun persistEnvelopeLocked(envelope: VaultEnvelope) {
        vaultFile.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
            runCatching { Os.chmod(parent.absolutePath, 448) } // 0700
        }
        AtomicFilePersistence.writeUtf8(vaultFile, json.encodeToString(envelope))
        runCatching { Os.chmod(vaultFile.absolutePath, 384) } // 0600
    }

    private suspend fun handleInvalidationLocked(@Suppress("UNUSED_PARAMETER") cause: Throwable) {
        if (vaultFile.exists()) vaultFile.delete()
        runCatching { cipherBackend.deleteKey(MASTER_KEY_ALIAS) }
        runCatching { cipherBackend.deleteKey(USER_AUTH_KEY_ALIAS) }
        _healthState.value = VaultHealthState.KEY_INVALIDATED_REENTRY_NEEDED
        onKeyInvalidated()
    }

    companion object Key : DependencyKey<EncryptedCredentialsVault> {
        const val MASTER_KEY_ALIAS = "ai.openvibe.android.master_aes256_gcm_v3"
        const val USER_AUTH_KEY_ALIAS = "ai.openvibe.android.user_auth_aes256_gcm_v3"
        const val VAULT_FILENAME = "openvibe_secrets.bin"

        const val SLOT_ZEN_PRO_KEY = "secret_zen_pro_key"
        const val SLOT_ANTHROPIC_KEY = "secret_anthropic_key"
        const val SLOT_OPENAI_KEY = "secret_openai_key"
        const val SLOT_GEMINI_KEY = "secret_gemini_key"
        const val SLOT_OPENROUTER_KEY = "secret_openrouter_key"
        const val SLOT_CUSTOM_OPENAI_KEY = "secret_custom_openai_key"

        fun credGitHttpsSlot(id: String): String = "cred_git_https_$id"
        fun credSshPrivkeySlot(id: String): String = "cred_ssh_privkey_$id"

        fun live(context: Context, prefsRepo: OpenVibePreferencesRepository): EncryptedCredentialsVault =
            EncryptedCredentialsVault(
                vaultFile = File(File(context.filesDir, "security"), VAULT_FILENAME),
                cipherBackend = AndroidKeyStoreCipherBackend(),
                onKeyInvalidated = { prefsRepo.setApiProfile(ApiProfile.ZEN_FREE_TIER) },
            )

        override val liveValue: EncryptedCredentialsVault by lazy {
            val ctx = dependency(AppContext).applicationContext
            live(ctx, dependency(OpenVibePreferencesRepository))
        }
    }
}
