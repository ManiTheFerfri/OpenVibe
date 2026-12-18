// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.direct

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.Settings
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class RecentPhoneWorkspace(
    val path: String,
    val label: String,
    val lastUsedEpochMs: Long = 0L,
    val isPrivateGuest: Boolean = false,
)

data class ProotBindSpec(
    val hostPath: String,
    val guestPath: String,
)

data class ResolvedPhoneWorkspace(
    val requestedPath: String,
    val hostPath: String,
    val guestWorkDir: String,
    val displayLabel: String,
    val isPrivateGuest: Boolean,
    val extraBindSpecs: List<ProotBindSpec>,
    val missingAllFilesPermission: Boolean = false,
)

/**
 * Combination 1 + 2 Direct Phone Storage Manager:
 * - Requires All Files Access (`MANAGE_EXTERNAL_STORAGE`) for direct `/storage/emulated/0/...` PRoot binds.
 * - Defaults active workspace to `/storage/emulated/0/OpenVibe/projects`.
 * - Resolves any phone folder chosen via `OpenDocumentTree` to its real POSIX path on device storage
 *   with zero SAF mirror-copy delay.
 * - Preserves `~/projects-private` inside guest `/root/projects-private` for symlink/POSIX-heavy repos.
 */
class DirectPhoneStorageManager(
    private val context: Context? = null,
    private val allFilesAccessChecker: () -> Boolean = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    },
    private val primaryExternalRootPath: String = DEFAULT_PRIMARY_EXTERNAL_ROOT,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun hasAllFilesAccess(): Boolean = runCatching { allFilesAccessChecker() }.getOrDefault(false)

    fun buildAllFilesAccessIntent(packageName: String): Intent =
        Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName"),
        )

    fun buildAllFilesAccessFallbackIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)

    fun defaultWorkspacePath(): String = "$primaryExternalRootPath/$DEFAULT_RELATIVE_PROJECTS_DIR"

    fun ensureDefaultWorkspaceExists(): Result<File> {
        if (!hasAllFilesAccess()) {
            return Result.failure(SecurityException("MANAGE_EXTERNAL_STORAGE is required before creating ${defaultWorkspacePath()}"))
        }
        return runCatching {
            val dir = File(defaultWorkspacePath())
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                error("Unable to create default workspace folder: ${dir.absolutePath}")
            }
            dir
        }
    }

    /**
     * Converts a local DocumentsProvider tree URI (selected with `OpenDocumentTree`) into its
     * real host POSIX directory path, or returns `null` if it points to a cloud/virtual provider
     * or fails path-traversal checks.
     */
    fun resolveDocumentTreeUriToPosixPath(treeUri: Uri): String? {
        if (treeUri.authority != EXTERNAL_STORAGE_AUTHORITY) {
            return null
        }
        val docId = extractTreeDocumentId(treeUri)?.trim() ?: return null
        if (docId.isEmpty() || docId.indexOf('\u0000') >= 0) return null

        val colonIdx = docId.indexOf(':')
        val volumeId = if (colonIdx >= 0) docId.substring(0, colonIdx) else docId
        val rawRel = if (colonIdx >= 0) docId.substring(colonIdx + 1) else ""
        val cleanSegments = sanitizeRelativeSegments(rawRel) ?: return null

        val volumeBase = when (volumeId) {
            "primary" -> primaryExternalRootPath
            "home" -> "$primaryExternalRootPath/Documents"
            else -> resolveSecondaryVolumeRoot(volumeId) ?: return null
        }
        if (cleanSegments.isEmpty()) return volumeBase
        return "$volumeBase/${cleanSegments.joinToString("/")}"
    }

    fun resolveWorkspaceBinding(
        selectedPath: String?,
        guestHomeDir: File,
    ): ResolvedPhoneWorkspace {
        val privateHostDir = File(guestHomeDir, PRIVATE_GUEST_DIR_NAME).apply { mkdirs() }
        val normalized = selectedPath?.trim().orEmpty().ifEmpty { defaultWorkspacePath() }

        if (normalized == GUEST_PRIVATE_SENTINEL || normalized == GUEST_PRIVATE_PATH) {
            return ResolvedPhoneWorkspace(
                requestedPath = GUEST_PRIVATE_PATH,
                hostPath = privateHostDir.absolutePath,
                guestWorkDir = GUEST_PRIVATE_PATH,
                displayLabel = "~/projects-private",
                isPrivateGuest = true,
                extraBindSpecs = emptyList(),
                missingAllFilesPermission = false,
            )
        }

        val canonicalSelected = normalizePosixPath(normalized) ?: defaultWorkspacePath()
        val isOnPrimaryExternal =
            canonicalSelected == primaryExternalRootPath ||
                canonicalSelected.startsWith("$primaryExternalRootPath/")
        val secondaryVolumeRoot = extractSecondaryStorageRoot(canonicalSelected)

        if (!isOnPrimaryExternal && secondaryVolumeRoot == null) {
            // App-internal test directory or guest subpath
            val internalDir = File(canonicalSelected)
            if (internalDir.exists() || internalDir.mkdirs()) {
                return ResolvedPhoneWorkspace(
                    requestedPath = canonicalSelected,
                    hostPath = internalDir.absolutePath,
                    guestWorkDir = canonicalSelected,
                    displayLabel = deriveLabel(canonicalSelected),
                    isPrivateGuest = false,
                    extraBindSpecs = listOf(ProotBindSpec(internalDir.absolutePath, canonicalSelected)),
                    missingAllFilesPermission = false,
                )
            }
            return ResolvedPhoneWorkspace(
                requestedPath = GUEST_PRIVATE_PATH,
                hostPath = privateHostDir.absolutePath,
                guestWorkDir = GUEST_PRIVATE_PATH,
                displayLabel = "~/projects-private",
                isPrivateGuest = true,
                extraBindSpecs = emptyList(),
                missingAllFilesPermission = false,
            )
        }

        if (!hasAllFilesAccess()) {
            // Fail safe back to guest private home until All Files Access is granted.
            return ResolvedPhoneWorkspace(
                requestedPath = canonicalSelected,
                hostPath = privateHostDir.absolutePath,
                guestWorkDir = GUEST_PRIVATE_PATH,
                displayLabel = "~/projects-private (Grant All Files Access for phone folders)",
                isPrivateGuest = true,
                extraBindSpecs = emptyList(),
                missingAllFilesPermission = true,
            )
        }

        val targetHostDir = File(canonicalSelected)
        if (!targetHostDir.exists()) {
            runCatching { targetHostDir.mkdirs() }
        }

        val binds = buildList {
            if (isOnPrimaryExternal) {
                add(ProotBindSpec(primaryExternalRootPath, primaryExternalRootPath))
                add(ProotBindSpec(primaryExternalRootPath, "/sdcard"))
            }
            if (secondaryVolumeRoot != null) {
                add(ProotBindSpec(secondaryVolumeRoot, secondaryVolumeRoot))
            }
        }

        return ResolvedPhoneWorkspace(
            requestedPath = canonicalSelected,
            hostPath = canonicalSelected,
            guestWorkDir = canonicalSelected,
            displayLabel = deriveLabel(canonicalSelected),
            isPrivateGuest = false,
            extraBindSpecs = binds,
            missingAllFilesPermission = false,
        )
    }

    fun recordRecentWorkspace(
        currentJson: String,
        path: String,
        isPrivateGuest: Boolean = path == GUEST_PRIVATE_PATH || path == GUEST_PRIVATE_SENTINEL,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): String {
        val current = parseRecentWorkspaces(currentJson)
        val canonicalPath = if (isPrivateGuest) GUEST_PRIVATE_PATH else (normalizePosixPath(path) ?: defaultWorkspacePath())
        val updatedEntry = RecentPhoneWorkspace(
            path = canonicalPath,
            label = if (isPrivateGuest) "~/projects-private" else deriveLabel(canonicalPath),
            lastUsedEpochMs = nowEpochMs,
            isPrivateGuest = isPrivateGuest,
        )
        val merged = (listOf(updatedEntry) + current.filterNot { it.path == canonicalPath })
            .take(MAX_RECENT_WORKSPACES)
        return json.encodeToString(merged)
    }

    fun parseRecentWorkspaces(rawJson: String): List<RecentPhoneWorkspace> {
        val parsed = runCatching {
            if (rawJson.isBlank()) emptyList() else json.decodeFromString<List<RecentPhoneWorkspace>>(rawJson)
        }.getOrDefault(emptyList())
        return parsed.distinctBy { it.path }
    }

    private fun extractTreeDocumentId(treeUri: Uri): String? {
        val sdkId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (!sdkId.isNullOrBlank()) return sdkId
        val segments = treeUri.pathSegments
        val treeIdx = segments.indexOf("tree")
        if (treeIdx >= 0 && treeIdx + 1 < segments.size) {
            return segments[treeIdx + 1]
        }
        return null
    }

    private fun sanitizeRelativeSegments(rawRel: String): List<String>? {
        val normalized = rawRel.replace('\\', '/').trim('/')
        if (normalized.isEmpty()) return emptyList()
        val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." || it.indexOf('\u0000') >= 0 }) {
            return null
        }
        return segments
    }

    private fun resolveSecondaryVolumeRoot(volumeId: String): String? {
        if (!VOLUME_ID_REGEX.matches(volumeId)) return null
        if (context != null) {
            val sm = context.getSystemService(StorageManager::class.java)
            val fromStorageManager = sm?.storageVolumes?.firstOrNull { vol ->
                vol.uuid.equals(volumeId, ignoreCase = true)
            }?.let { vol ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) vol.directory?.absolutePath else null
            }
            if (!fromStorageManager.isNullOrBlank()) {
                return fromStorageManager
            }
            val externalDirs = context.getExternalFilesDirs(null)
            for (dir in externalDirs) {
                val p = dir?.absolutePath ?: continue
                if (p.contains("/storage/$volumeId/")) {
                    return "/storage/$volumeId"
                }
            }
        }
        return "/storage/$volumeId"
    }

    private fun extractSecondaryStorageRoot(path: String): String? {
        if (!path.startsWith("/storage/")) return null
        val rest = path.removePrefix("/storage/")
        val vol = rest.substringBefore('/')
        if (vol.isEmpty() || vol == "emulated" || vol == "self" || !VOLUME_ID_REGEX.matches(vol)) {
            return null
        }
        return "/storage/$vol"
    }

    private fun normalizePosixPath(raw: String): String? {
        val trimmed = raw.trim().replace('\\', '/')
        if (!trimmed.startsWith("/") || trimmed.indexOf('\u0000') >= 0) return null
        val parts = trimmed.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) return null
        if (parts.isEmpty()) return "/"
        return "/" + parts.joinToString("/")
    }

    fun deriveLabel(posixPath: String): String {
        if (posixPath == GUEST_PRIVATE_PATH || posixPath == GUEST_PRIVATE_SENTINEL) {
            return "~/projects-private"
        }
        if (posixPath == primaryExternalRootPath || posixPath == "/sdcard") {
            return "Phone Storage"
        }
        val clean = posixPath.trimEnd('/')
        val name = clean.substringAfterLast('/')
        return name.ifEmpty { clean }
    }

    companion object {
        const val DEFAULT_PRIMARY_EXTERNAL_ROOT = "/storage/emulated/0"
        const val DEFAULT_RELATIVE_PROJECTS_DIR = "OpenVibe/projects"
        const val GUEST_PRIVATE_PATH = "/root/projects-private"
        const val GUEST_PRIVATE_SENTINEL = "guest-private://projects-private"
        const val PRIVATE_GUEST_DIR_NAME = "projects-private"
        private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
        private const val MAX_RECENT_WORKSPACES = 12
        private val VOLUME_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    }
}
