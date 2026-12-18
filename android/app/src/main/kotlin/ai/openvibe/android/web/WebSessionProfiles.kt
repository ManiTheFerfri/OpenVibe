// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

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
    const val LOCAL_PROFILE_NAME = "openvibe-local"

    fun profileNameForTarget(targetId: String): String {
        if (targetId == "local" || targetId.isBlank()) return LOCAL_PROFILE_NAME
        val sanitized = targetId.lowercase().replace(Regex("[^a-z0-9._-]"), "-")
        return "openvibe-remote-$sanitized"
    }

    fun applyToWebView(webView: WebView, targetId: String): WebProfileHandle {
        val name = profileNameForTarget(targetId)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            val profile = runCatching { ProfileStore.getInstance().getOrCreateProfile(name) }.getOrNull()
            if (profile != null) {
                runCatching { WebViewCompat.setProfile(webView, name) }
                val cm = runCatching { profile.cookieManager }.getOrElse { CookieManager.getInstance() }
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(webView, true)
                return WebProfileHandle(profileName = name, isIsolatedMultiProfile = true, cookieManager = cm)
            }
        }
        val fallbackCm = CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
        return WebProfileHandle(profileName = "Default", isIsolatedMultiProfile = false, cookieManager = fallbackCm)
    }

    fun deleteRemoteProfile(targetId: String) {
        if (targetId == "local" || targetId.isBlank()) return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching { ProfileStore.getInstance().deleteProfile(profileNameForTarget(targetId)) }
        }
    }
}
