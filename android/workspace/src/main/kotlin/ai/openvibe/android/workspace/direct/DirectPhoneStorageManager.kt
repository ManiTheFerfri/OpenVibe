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
import java.util.Locale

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
    val rejectedUnsafePath: Boolean = false,
)

/**
 * Combination 1 + 2 Direct Phone Storage Manager:
 * - Requires All Files Access (`MANAGE_EXTERNAL_STORAGE`) for direct `/storage/emulated/0/...` PRoot binds.
 * - Defaults active workspace to `/storage/emulated/0/OpenVibe/projects`.
 * - Resolves any phone folder chosen via `OpenDocumentTree` to its real POSIX path on device storage
 *   with zero SAF mirror-copy delay.
 * - Narrowly bind-mounts only the selected workspace directory (unless the user explicitly selects the
 *   storage root itself), rejects restricted OS/app-private paths and symlink escapes, and preserves
 *   `~/projects-private` inside guest `/root/projects-private` for symlink/POSIX-heavy repos.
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
    private val allowedInternalRoots: List<File> = emptyList(),
    private val secondaryVolumeAccessibleChecker: (File) -> Boolean = { dir ->
        dir.exists() && dir.isDirectory && dir.canRead()
    },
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
            val allowedRoot = File(primaryExternalRootPath)
            val dir = File(defaultWorkspacePath())
            val canonical = canonicalizeWithinRoot(dir, allowedRoot)
                ?: throw SecurityException("Default workspace escapes primary external storage root: ${dir.path}")
            if (isRestrictedAndroidSubpath(canonical, allowedRoot.canonicalFile)) {
                throw SecurityException("Default workspace points to restricted Android directory: ${canonical.path}")
            }
            if (!canonical.exists() && !canonical.mkdirs() && !canonical.isDirectory) {
                error("Unable to create default workspace folder: ${canonical.absolutePath}")
            }
            canonical
        }
    }

    /**
     * Converts a local DocumentsProvider tree URI (selected with `OpenDocumentTree`) into its
     * real host POSIX directory path, or returns `null` if it points to a cloud/virtual provider,
     * a restricted Android subdirectory (`Android/data`, `Android/obb`), an unmounted volume,
     * or fails path-traversal checks.
     */
    fun resolveDocumentTreeUriToPosixPath(treeUri: Uri): String? {
        val docId = extractTreeDocumentId(treeUri)?.trim() ?: return null
        if (docId.isEmpty() || hasDisallowedControlChars(docId)) return null

        val candidatePath = when (treeUri.authority) {
            EXTERNAL_STORAGE_AUTHORITY -> {
                val colonIdx = docId.indexOf(':')
                val volumeId = if (colonIdx >= 0) docId.substring(0, colonIdx) else docId
                val rawRel = if (colonIdx >= 0) docId.substring(colonIdx + 1) else ""
                val cleanSegments = sanitizeRelativeSegments(rawRel) ?: return null

                val volumeBase = when (volumeId.lowercase(Locale.ROOT)) {
                    "primary" -> primaryExternalRootPath
                    "home" -> "$primaryExternalRootPath/Documents"
                    else -> resolveSecondaryVolumeRoot(volumeId) ?: return null
                }
                if (cleanSegments.isEmpty()) volumeBase else "$volumeBase/${cleanSegments.joinToString("/")}"
            }

            DOWNLOADS_AUTHORITY -> {
                if (!docId.startsWith("raw:", ignoreCase = true)) return null
                val rawPath = docId.substring(4)
                if (rawPath.indexOf('\\') >= 0) return null
                normalizePosixPath(rawPath) ?: return null
            }

            else -> return null
        }

        val normalized = normalizePosixPath(candidatePath) ?: return null
        val allowedVolumeRoot = resolveAllowedExternalVolumeRoot(normalized) ?: return null
        if (isForbiddenSystemPath(normalized)) return null
        if (isRestrictedAndroidSubpathLexical(normalized, allowedVolumeRoot)) return null
        if (File(allowedVolumeRoot).exists()) {
            val canonical = canonicalizeWithinRoot(File(normalized), File(allowedVolumeRoot)) ?: return null
            if (isRestrictedAndroidSubpath(canonical, File(allowedVolumeRoot).canonicalFile)) return null
            if (hasDisallowedBindPathChars(canonical.path)) return null
        }
        return normalized
    }

    fun resolveWorkspaceBinding(
        selectedPath: String?,
        guestHomeDir: File,
    ): ResolvedPhoneWorkspace {
        val privateHostDir = File(guestHomeDir, PRIVATE_GUEST_DIR_NAME).apply { mkdirs() }
        val normalizedInput = selectedPath?.trim().orEmpty().ifEmpty { defaultWorkspacePath() }

        if (normalizedInput == GUEST_PRIVATE_SENTINEL || normalizedInput == GUEST_PRIVATE_PATH) {
            return privateFallback(privateHostDir, rejectedUnsafePath = false)
        }

        val canonicalSelected = normalizePosixPath(normalizedInput)
            ?: return privateFallback(privateHostDir, rejectedUnsafePath = true)

        if (isForbiddenSystemPath(canonicalSelected)) {
            return privateFallback(privateHostDir, rejectedUnsafePath = true)
        }

        val primaryRootNormalized = normalizePosixPath(primaryExternalRootPath)
            ?: return privateFallback(privateHostDir, rejectedUnsafePath = true)
        val isOnPrimaryExternal =
            canonicalSelected == primaryRootNormalized ||
                canonicalSelected.startsWith("$primaryRootNormalized/")
        val secondaryVolumeRoot = extractSecondaryStorageRoot(canonicalSelected)

        if (!isOnPrimaryExternal && secondaryVolumeRoot == null) {
            val matchedInternalRoot = findAllowedInternalRoot(canonicalSelected)
                ?: return privateFallback(privateHostDir, rejectedUnsafePath = true)
            val canonicalTarget = canonicalizeWithinRoot(File(canonicalSelected), matchedInternalRoot)
                ?: return privateFallback(privateHostDir, rejectedUnsafePath = true)
            val canonicalPath = canonicalTarget.path
            if (isForbiddenSystemPath(canonicalPath) || hasDisallowedBindPathChars(canonicalPath)) {
                return privateFallback(privateHostDir, rejectedUnsafePath = true)
            }
            if (!canonicalTarget.exists() && !canonicalTarget.mkdirs() && !canonicalTarget.isDirectory) {
                return privateFallback(privateHostDir, rejectedUnsafePath = false)
            }
            return ResolvedPhoneWorkspace(
                requestedPath = canonicalPath,
                hostPath = canonicalPath,
                guestWorkDir = canonicalPath,
                displayLabel = deriveLabel(canonicalPath),
                isPrivateGuest = false,
                extraBindSpecs = listOf(ProotBindSpec(canonicalPath, canonicalPath)),
                missingAllFilesPermission = false,
                rejectedUnsafePath = false,
            )
        }

        val volumeRootPath = if (isOnPrimaryExternal) primaryRootNormalized else secondaryVolumeRoot!!
        if (isRestrictedAndroidSubpathLexical(canonicalSelected, volumeRootPath)) {
            return privateFallback(privateHostDir, rejectedUnsafePath = true)
        }

        if (secondaryVolumeRoot != null && !secondaryVolumeAccessibleChecker(File(secondaryVolumeRoot))) {
            return privateFallback(privateHostDir, rejectedUnsafePath = true)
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
                rejectedUnsafePath = false,
            )
        }

        val allowedRootFile = File(volumeRootPath)
        val canonicalTarget = canonicalizeWithinRoot(File(canonicalSelected), allowedRootFile)
            ?: return privateFallback(privateHostDir, rejectedUnsafePath = true)
        val canonicalVolumeRoot = canonicalizeSafely(allowedRootFile)
            ?: return privateFallback(privateHostDir, rejectedUnsafePath = true)

        if (isForbiddenSystemPath(canonicalTarget.path) ||
            hasDisallowedBindPathChars(canonicalTarget.path) ||
            isRestrictedAndroidSubpath(canonicalTarget, canonicalVolumeRoot)
        ) {
            return privateFallback(privateHostDir, rejectedUnsafePath = true)
        }

        if (!canonicalTarget.exists()) {
            val created = runCatching { canonicalTarget.mkdirs() }.getOrDefault(false)
            if (!created && !canonicalTarget.exists()) {
                // Keep resolved path safe only if parent doesn't escape; if mkdirs fails on read-only/unmounted target, fall back cleanly.
                if (secondaryVolumeRoot != null) {
                    return privateFallback(privateHostDir, rejectedUnsafePath = true)
                }
            }
        }

        val targetPath = canonicalTarget.path
        val volumePath = canonicalVolumeRoot.path
        val binds = if (isOnPrimaryExternal && targetPath == volumePath) {
            listOf(
                ProotBindSpec(volumePath, volumePath),
                ProotBindSpec(volumePath, "/sdcard"),
            )
        } else {
            listOf(ProotBindSpec(targetPath, targetPath))
        }

        return ResolvedPhoneWorkspace(
            requestedPath = targetPath,
            hostPath = targetPath,
            guestWorkDir = targetPath,
            displayLabel = deriveLabel(targetPath),
            isPrivateGuest = false,
            extraBindSpecs = binds,
            missingAllFilesPermission = false,
            rejectedUnsafePath = false,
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

    private fun privateFallback(privateHostDir: File, rejectedUnsafePath: Boolean): ResolvedPhoneWorkspace =
        ResolvedPhoneWorkspace(
            requestedPath = GUEST_PRIVATE_PATH,
            hostPath = privateHostDir.absolutePath,
            guestWorkDir = GUEST_PRIVATE_PATH,
            displayLabel = "~/projects-private",
            isPrivateGuest = true,
            extraBindSpecs = emptyList(),
            missingAllFilesPermission = false,
            rejectedUnsafePath = rejectedUnsafePath,
        )

    private fun findAllowedInternalRoot(candidatePath: String): File? {
        for (root in allowedInternalRoots) {
            val canonicalRoot = canonicalizeSafely(root) ?: continue
            val rootPath = canonicalRoot.path.trimEnd('/')
            if (rootPath.isEmpty() || rootPath == "/") continue
            if (candidatePath == rootPath || candidatePath.startsWith("$rootPath/")) {
                return canonicalRoot
            }
        }
        return null
    }

    private fun resolveAllowedExternalVolumeRoot(normalizedPath: String): String? {
        val primaryRootNormalized = normalizePosixPath(primaryExternalRootPath) ?: return null
        if (normalizedPath == primaryRootNormalized || normalizedPath.startsWith("$primaryRootNormalized/")) {
            return primaryRootNormalized
        }
        val secondary = extractSecondaryStorageRoot(normalizedPath) ?: return null
        return if (secondaryVolumeAccessibleChecker(File(secondary))) secondary else null
    }

    private fun canonicalizeWithinRoot(candidate: File, allowedRoot: File): File? {
        val rootCanon = canonicalizeSafely(allowedRoot) ?: return null
        val candCanon = canonicalizeSafely(candidate) ?: return null
        val rootPath = rootCanon.path.trimEnd('/')
        if (rootPath.isEmpty()) return null
        if (candCanon.path == rootPath || candCanon.path.startsWith("$rootPath/")) {
            return candCanon
        }
        return null
    }

    private fun canonicalizeSafely(file: File): File? = runCatching { file.canonicalFile }.getOrNull()

    private fun isForbiddenSystemPath(path: String): Boolean {
        val trimmed = path.trimEnd('/').ifEmpty { "/" }
        if (trimmed == "/") return true
        // Allow explicitly allowlisted internal roots even when hosted under /data (e.g. Android app cacheDir in tests).
        val underExplicitInternalRoot = findAllowedInternalRoot(trimmed) != null
        for (prefix in ALWAYS_FORBIDDEN_ROOTS) {
            if (trimmed == prefix || trimmed.startsWith("$prefix/")) {
                return true
            }
        }
        if (!underExplicitInternalRoot && (trimmed == "/data" || trimmed.startsWith("/data/"))) {
            return true
        }
        return false
    }

    private fun isRestrictedAndroidSubpathLexical(path: String, volumeRoot: String): Boolean {
        val rootPrefix = volumeRoot.trimEnd('/')
        if (!path.startsWith("$rootPrefix/")) return false
        val relParts = path.removePrefix("$rootPrefix/").split('/').filter { it.isNotEmpty() }
        if (relParts.isEmpty()) return false
        if (relParts.size == 1) {
            return relParts[0].equals("Android", ignoreCase = true)
        }
        return relParts[0].equals("Android", ignoreCase = true) &&
            (relParts[1].equals("data", ignoreCase = true) || relParts[1].equals("obb", ignoreCase = true))
    }

    private fun isRestrictedAndroidSubpath(canonicalCandidate: File, canonicalVolumeRoot: File): Boolean =
        isRestrictedAndroidSubpathLexical(canonicalCandidate.path, canonicalVolumeRoot.path)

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
        if (hasDisallowedBindPathChars(rawRel) || rawRel.indexOf('\\') >= 0) return null
        val normalized = rawRel.trim('/')
        if (normalized.isEmpty()) return emptyList()
        val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." || hasDisallowedBindPathChars(it) }) {
            return null
        }
        return segments
    }

    private fun resolveSecondaryVolumeRoot(volumeId: String): String? {
        if (!VOLUME_ID_REGEX.matches(volumeId)) return null
        if (volumeId.equals("emulated", ignoreCase = true) || volumeId.equals("self", ignoreCase = true)) {
            return null
        }
        if (context != null) {
            val sm = context.getSystemService(StorageManager::class.java)
            val fromStorageManager = sm?.storageVolumes?.firstOrNull { vol ->
                vol.uuid.equals(volumeId, ignoreCase = true)
            }?.let { vol ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) vol.directory else null
            }
            if (fromStorageManager != null && secondaryVolumeAccessibleChecker(fromStorageManager)) {
                return fromStorageManager.path
            }
            val externalDirs = context.getExternalFilesDirs(null)
            for (dir in externalDirs) {
                val p = dir?.absolutePath ?: continue
                if (!p.startsWith("/storage/")) continue
                val vol = p.removePrefix("/storage/").substringBefore('/')
                if (vol.equals(volumeId, ignoreCase = true)) {
                    val volDir = File("/storage/$vol")
                    if (secondaryVolumeAccessibleChecker(volDir)) {
                        return volDir.path
                    }
                }
            }
        }
        val candidate = File("/storage/$volumeId")
        return if (secondaryVolumeAccessibleChecker(candidate)) candidate.path else null
    }

    private fun extractSecondaryStorageRoot(path: String): String? {
        if (!path.startsWith("/storage/")) return null
        val rest = path.removePrefix("/storage/")
        val vol = rest.substringBefore('/')
        if (vol.isEmpty() ||
            vol.equals("emulated", ignoreCase = true) ||
            vol.equals("self", ignoreCase = true) ||
            !VOLUME_ID_REGEX.matches(vol)
        ) {
            return null
        }
        return "/storage/$vol"
    }

    private fun normalizePosixPath(raw: String): String? {
        val trimmed = raw.trimStart()
        if (!trimmed.startsWith("/") || hasDisallowedBindPathChars(trimmed)) return null
        val parts = trimmed.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) return null
        if (parts.isEmpty()) return "/"
        return "/" + parts.joinToString("/")
    }

    private fun hasDisallowedControlChars(s: String): Boolean =
        s.any { it == '\u0000' || it == '\r' || it == '\n' }

    private fun hasDisallowedBindPathChars(s: String): Boolean =
        s.any { it == '\u0000' || it == '\r' || it == '\n' || it == ':' }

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
        private const val DOWNLOADS_AUTHORITY = "com.android.providers.downloads.documents"
        private const val MAX_RECENT_WORKSPACES = 12
        private val VOLUME_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
        private val ALWAYS_FORBIDDEN_ROOTS = listOf(
            "/system",
            "/proc",
            "/sys",
            "/dev",
            "/vendor",
            "/odm",
            "/product",
            "/apex",
        )
    }
}
