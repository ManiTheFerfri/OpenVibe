// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.compose.runtime.Stable
import java.net.URI

data class PooledWebSlot(
    val webView: OpenChamberWebView,
    val profileHandle: WebProfileHandle,
    var loadedUrl: String? = null,
    var sessionFingerprint: String? = null,
    var isPageReady: Boolean = false,
)

/**
 * Keeps warm, profile-isolated [OpenChamberWebView] instances (at most one local loopback slot and
 * one active remote slot) alive across Compose navigation between Home / WebScreen / Settings,
 * making switching tabs or opening Settings/Folder Picker instantaneous with zero session reload.
 */
@Stable
class OpenChamberWebViewPool {
    private val slots = LinkedHashMap<String, PooledWebSlot>(2)

    fun acquireOrCreate(
        context: Context,
        targetId: String,
        baseUrl: String,
        onRequestFileChooser: (ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Unit,
        onPageReadyChanged: (Boolean) -> Unit,
        onLoadFailure: (String) -> Unit,
        onOpenControlRoom: () -> Unit,
    ): PooledWebSlot {
        val key = if (targetId == "local") "local" else "remote:$targetId"
        val existing = slots[key]
        if (existing != null) {
            existing.webView.updateAllowedOrigin(baseUrl)
            existing.webView.onRequestFileChooser = onRequestFileChooser
            existing.webView.onPageReadyChanged = { ready ->
                existing.isPageReady = ready
                onPageReadyChanged(ready)
            }
            existing.webView.onLoadFailure = onLoadFailure
            existing.webView.onOpenControlRoom = onOpenControlRoom
            (existing.webView.parent as? ViewGroup)?.removeView(existing.webView)
            return existing
        }

        // Only keep 1 remote warm instance in memory at a time alongside local to protect RAM
        if (key != "local") {
            val staleKeys = slots.keys.filter { it != "local" && it != key }
            for (stale in staleKeys) {
                slots.remove(stale)?.webView?.destroy()
            }
        }

        val originHost = runCatching { URI(baseUrl).host?.lowercase().orEmpty() }.getOrDefault("127.0.0.1")
        lateinit var createdSlot: PooledWebSlot
        val webView = OpenChamberWebView(
            context = context,
            targetKey = key,
            allowedOriginHost = originHost,
            onRequestFileChooser = onRequestFileChooser,
            onPageReadyChanged = { ready ->
                createdSlot.isPageReady = ready
                onPageReadyChanged(ready)
            },
            onLoadFailure = onLoadFailure,
            onRenderGone = { deadKey ->
                evict(deadKey)
                onLoadFailure("WebView renderer restarted. Reloading session...")
            },
            onOpenControlRoom = onOpenControlRoom,
        )
        val profile = WebSessionProfiles.applyToWebView(webView, targetId)
        createdSlot = PooledWebSlot(webView = webView, profileHandle = profile)
        slots[key] = createdSlot
        return createdSlot
    }

    fun getSlot(targetId: String): PooledWebSlot? {
        val key = if (targetId == "local") "local" else "remote:$targetId"
        return slots[key]
    }

    fun evict(targetKeyOrId: String) {
        val key = if (targetKeyOrId.startsWith("remote:") || targetKeyOrId == "local") {
            targetKeyOrId
        } else {
            "remote:$targetKeyOrId"
        }
        slots.remove(key)?.webView?.destroy()
    }

    fun evictInactive(keepTargetId: String? = null) {
        val keepKey = when {
            keepTargetId == null -> null
            keepTargetId == "local" -> "local"
            else -> "remote:$keepTargetId"
        }
        val toEvict = slots.keys.filter { it != keepKey }
        for (k in toEvict) {
            slots.remove(k)?.webView?.destroy()
        }
    }

    fun destroyAll() {
        val all = slots.values.toList()
        slots.clear()
        for (slot in all) {
            slot.webView.destroy()
        }
    }
}
