// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import ai.openvibe.android.core.net.AllowedOrigin
import android.content.Context
import android.content.MutableContextWrapper
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.compose.runtime.Stable

data class PooledWebSlot(
    val webView: OpenChamberWebView,
    val profileHandle: WebProfileHandle,
    var allowedOrigin: AllowedOrigin,
    var loadedUrl: String? = null,
    var sessionFingerprint: String? = null,
    var isPageReady: Boolean = false,
)

/**
 * Keeps warm, profile-isolated [OpenChamberWebView] instances (at most one local loopback slot and
 * one active remote slot) alive across Compose navigation between Home / WebScreen / Settings,
 * making switching tabs or opening Settings/Folder Picker instantaneous with zero session reload.
 *
 * Always backs WebViews with `MutableContextWrapper(context.applicationContext)` so the pool
 * never leaks an `Activity` reference across configuration changes or navigation.
 */
@Stable
class OpenChamberWebViewPool {
    private val slots = LinkedHashMap<String, PooledWebSlot>(2)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun acquireOrCreate(
        context: Context,
        targetId: String,
        baseUrl: String,
        onRequestFileChooser: (ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Unit,
        onPageReadyChanged: (Boolean) -> Unit,
        onLoadFailure: (String) -> Unit,
        onOpenControlRoom: () -> Unit,
        onNotice: (String) -> Unit = {},
        onProgressChanged: (Int) -> Unit = {},
        backgroundColor: Int? = null,
    ): PooledWebSlot {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "OpenChamberWebViewPool.acquireOrCreate must be called on the main thread"
        }
        val key = keyForTargetId(targetId)
        val parsedOrigin = AllowedOrigin.parse(baseUrl)
            ?: throw IllegalArgumentException("Invalid chamber base URL: ${AllowedOrigin.redactUrlForError(baseUrl)}")

        val existing = synchronized(slots) { slots[key] }
        if (existing != null) {
            existing.allowedOrigin = parsedOrigin
            existing.webView.updateAllowedOrigin(parsedOrigin)
            if (backgroundColor != null) existing.webView.updateThemeBackground(backgroundColor)
            existing.webView.onRequestFileChooser = onRequestFileChooser
            existing.webView.onPageReadyChanged = { ready ->
                existing.isPageReady = ready
                onPageReadyChanged(ready)
            }
            existing.webView.onLoadFailure = onLoadFailure
            existing.webView.onOpenControlRoom = onOpenControlRoom
            existing.webView.onNotice = onNotice
            existing.webView.onProgressChanged = onProgressChanged
            (existing.webView.parent as? ViewGroup)?.removeView(existing.webView)
            return existing
        }

        // Only keep 1 remote warm instance in memory at a time alongside local to protect RAM
        if (key != "local") {
            val evictedViews = synchronized(slots) {
                val staleKeys = slots.keys.filter { it != "local" && it != key }
                staleKeys.mapNotNull { slots.remove(it)?.webView }
            }
            for (wv in evictedViews) {
                wv.destroy()
            }
        }

        val appWrappedContext = MutableContextWrapper(context.applicationContext)
        lateinit var createdSlot: PooledWebSlot
        val configureProfile: (android.webkit.WebView) -> WebProfileHandle = { wv ->
            WebSessionProfiles.applyToWebView(wv, targetId)
        }
        val webView = if (backgroundColor != null) {
            OpenChamberWebView(
                context = appWrappedContext,
                targetKey = key,
                allowedOrigin = parsedOrigin,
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
                onNotice = onNotice,
                onProgressChanged = onProgressChanged,
                initialBackgroundColor = backgroundColor,
                onConfigureProfile = configureProfile,
            )
        } else {
            OpenChamberWebView(
                context = appWrappedContext,
                targetKey = key,
                allowedOrigin = parsedOrigin,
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
                onNotice = onNotice,
                onProgressChanged = onProgressChanged,
                onConfigureProfile = configureProfile,
            )
        }
        val profile = checkNotNull(webView.webProfileHandle) {
            "OpenChamberWebView did not initialize webProfileHandle before JS/listener registration"
        }
        createdSlot = PooledWebSlot(
            webView = webView,
            profileHandle = profile,
            allowedOrigin = parsedOrigin,
        )
        synchronized(slots) {
            slots[key] = createdSlot
        }
        return createdSlot
    }

    fun getSlot(targetId: String): PooledWebSlot? = synchronized(slots) {
        slots[keyForTargetId(targetId)]
    }

    fun evict(targetKeyOrId: String) {
        val key = if (targetKeyOrId.startsWith("remote:") || targetKeyOrId == "local") {
            targetKeyOrId
        } else {
            "remote:$targetKeyOrId"
        }
        runOnMain {
            val view = synchronized(slots) { slots.remove(key)?.webView }
            view?.destroy()
        }
    }

    fun evictInactive(keepTargetId: String? = null) {
        val keepKey = keepTargetId?.let(::keyForTargetId)
        runOnMain {
            val views = synchronized(slots) {
                val toEvict = slots.keys.filter { it != keepKey }
                toEvict.mapNotNull { slots.remove(it)?.webView }
            }
            for (wv in views) {
                wv.destroy()
            }
        }
    }

    fun pauseInactive(activeTargetId: String? = null) {
        val activeKey = activeTargetId?.let(::keyForTargetId)
        runOnMain {
            val snapshot = synchronized(slots) { slots.entries.map { it.key to it.value } }
            for ((k, slot) in snapshot) {
                if (k != activeKey) {
                    runCatching { slot.webView.onPause() }
                }
            }
        }
    }

    fun onPause() {
        runOnMain {
            val snapshot = synchronized(slots) { slots.values.toList() }
            for (slot in snapshot) {
                runCatching { slot.webView.onPause() }
            }
        }
    }

    fun onResume(activeTargetId: String? = null) {
        val activeKey = activeTargetId?.let(::keyForTargetId)
        runOnMain {
            val snapshot = synchronized(slots) { slots.entries.map { it.key to it.value } }
            for ((k, slot) in snapshot) {
                if (k == activeKey) {
                    runCatching { slot.webView.onResume() }
                } else {
                    runCatching { slot.webView.onPause() }
                }
            }
        }
    }

    fun destroyAll() {
        runOnMain {
            val all = synchronized(slots) {
                val copy = slots.values.toList()
                slots.clear()
                copy
            }
            for (slot in all) {
                slot.webView.destroy()
            }
        }
    }

    private fun keyForTargetId(targetId: String): String =
        if (targetId == "local") "local" else "remote:$targetId"

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
