// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.security.MessageDigest

data class WebProfileHandle(
    val profileName: String,
    val isIsolatedMultiProfile: Boolean,
    val cookieManager: CookieManager,
)

/**
 * Provides isolated per-chamber WebView profiles via `androidx.webkit` `MULTI_PROFILE`
 * so the local OpenChamber loopback engine never shares cookies, localStorage, or ServiceWorker
 * state with remote OpenChamber targets.
 */
object WebSessionProfiles {
    private const val TAG = "WebSessionProfiles"
    const val LOCAL_PROFILE_NAME = "openvibe-local"
    const val DEFAULT_PROFILE_NAME = "Default"
    private const val REMOTE_PROFILE_PREFIX = "openvibe-remote-"

    fun isMultiProfileSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    fun profileNameForTarget(targetId: String): String {
        require(targetId.isNotBlank()) { "Chamber targetId must not be blank" }
        if (targetId == "local") return LOCAL_PROFILE_NAME
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(targetId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "$REMOTE_PROFILE_PREFIX${digest.take(16)}"
    }

    fun applyToWebView(webView: WebView, targetId: String): WebProfileHandle {
        val name = profileNameForTarget(targetId)
        val isLocal = targetId == "local"
        if (isMultiProfileSupported()) {
            val profile = runCatching { ProfileStore.getInstance().getOrCreateProfile(name) }
                .onFailure { Log.w(TAG, "Failed to get/create WebView profile '$name': ${it.message}") }
                .getOrNull()
            if (profile != null) {
                val setProfileResult = runCatching { WebViewCompat.setProfile(webView, name) }
                if (setProfileResult.isSuccess) {
                    val cm = runCatching { profile.cookieManager }
                        .onFailure {
                            Log.w(
                                TAG,
                                "profile.cookieManager failed for '$name'; refusing to report isolated multi-profile: ${it.message}",
                            )
                        }
                        .getOrNull()
                    if (cm != null) {
                        cm.setAcceptCookie(true)
                        // Local loopback engine never needs third-party cookies; isolated remote profiles
                        // allow them so SSO / Cloudflare Access cross-subdomain flows can complete.
                        cm.setAcceptThirdPartyCookies(webView, !isLocal)
                        return WebProfileHandle(
                            profileName = name,
                            isIsolatedMultiProfile = true,
                            cookieManager = cm,
                        )
                    }
                } else {
                    Log.w(
                        TAG,
                        "WebViewCompat.setProfile('$name') failed; falling back to shared Default profile: " +
                            "${setProfileResult.exceptionOrNull()?.message}",
                    )
                }
            }
        } else {
            Log.w(TAG, "MULTI_PROFILE unsupported; using shared Default profile with third-party cookies disabled")
        }

        val fallbackCm = CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, false)
        }
        return WebProfileHandle(
            profileName = DEFAULT_PROFILE_NAME,
            isIsolatedMultiProfile = false,
            cookieManager = fallbackCm,
        )
    }

    /**
     * Removes a remote chamber's isolated profile. When `MULTI_PROFILE` is unavailable (or
     * deletion fails), expires cookies for [originUrl] on the default [CookieManager] if provided.
     *
     * @return `true` if an isolated profile was deleted or origin cookies were explicitly cleared.
     */
    fun deleteRemoteProfile(targetId: String, originUrl: String? = null): Boolean {
        if (targetId.isBlank() || targetId == "local") return false
        val profileName = profileNameForTarget(targetId)
        if (isMultiProfileSupported()) {
            val deleted = runCatching {
                ProfileStore.getInstance().deleteProfile(profileName)
            }.onFailure {
                Log.w(TAG, "Failed to delete WebView profile '$profileName': ${it.message}")
            }.getOrDefault(false)
            if (deleted) return true
        }
        val cleanOrigin = originUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return false
        return runCatching {
            val cm = CookieManager.getInstance()
            val rawCookies = cm.getCookie(cleanOrigin).orEmpty()
            if (rawCookies.isNotEmpty()) {
                val secureSuffix = if (cleanOrigin.startsWith("https://", ignoreCase = true)) "; Secure" else ""
                for (pair in rawCookies.split(';')) {
                    val name = pair.substringBefore('=').trim()
                    if (name.isNotEmpty()) {
                        cm.setCookie(cleanOrigin, "$name=; Max-Age=0; Path=/$secureSuffix")
                    }
                }
                cm.flush()
            }
            true
        }.getOrDefault(false)
    }
}
