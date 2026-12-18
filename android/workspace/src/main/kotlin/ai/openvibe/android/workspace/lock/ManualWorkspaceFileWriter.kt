// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.lock

import ai.openvibe.android.core.io.AtomicFilePersistence
import android.system.Os
import java.io.File

/**
 * Performs lock-gated manual writes into `<filesDir>/workspace/<projectUuid>/<relativePath>`
 * with canonical path-escape & symlink defense + atomic persistence (Section 2.7).
 */
class ManualWorkspaceFileWriter(
    private val filesDir: File,
    private val lockCoordinator: WorkspaceLockCoordinator,
) {
    fun writeFile(
        projectUuid: String,
        relativePath: String,
        content: ByteArray,
    ): File {
        lockCoordinator.assertManualWritePermitted(projectUuid, relativePath)

        require(relativePath.isNotBlank() && !relativePath.contains('\u0000') && !relativePath.startsWith("/")) {
            "Invalid relative workspace path: '$relativePath'"
        }
        val workspaceRoot = File(File(filesDir, "workspace"), projectUuid).apply { mkdirs() }
        val canonRoot = workspaceRoot.canonicalPath
        val targetFile = File(workspaceRoot, relativePath)

        // Verify no parent segment is a symlink pointing outside canonRoot
        var cursor: File? = targetFile.parentFile
        while (cursor != null && cursor.canonicalPath != canonRoot) {
            val cPath = cursor.canonicalPath
            if (!cPath.startsWith(canonRoot + File.separator)) {
                throw SecurityException("Path escape blocked for manual write: '$relativePath'")
            }
            val lstat = runCatching { Os.lstat(cursor.absolutePath) }.getOrNull()
            if (lstat != null && android.system.OsConstants.S_ISLNK(lstat.st_mode)) {
                throw SecurityException("Symlink ancestor traversal blocked for manual write: '${cursor.absolutePath}'")
            }
            cursor = cursor.parentFile
        }
        if (targetFile.exists()) {
            val lstat = runCatching { Os.lstat(targetFile.absolutePath) }.getOrNull()
            if (lstat != null && android.system.OsConstants.S_ISLNK(lstat.st_mode)) {
                throw SecurityException("Direct write through symlink blocked: '$relativePath'")
            }
            val targetCanon = targetFile.canonicalPath
            if (!targetCanon.startsWith(canonRoot + File.separator)) {
                throw SecurityException("Target escaped workspace root: '$relativePath'")
            }
        }

        val hadExec = targetFile.exists() && targetFile.canExecute()
        AtomicFilePersistence.writeBytesBlocking(targetFile, content)
        val isScript = (content.size >= 2 && content[0] == '#'.code.toByte() && content[1] == '!'.code.toByte()) ||
            targetFile.name == "gradlew" ||
            targetFile.name == "mvnw"
        if (hadExec || isScript) {
            runCatching { Os.chmod(targetFile.absolutePath, 493) } // 0755
        } else {
            runCatching { Os.chmod(targetFile.absolutePath, 420) } // 0644
        }
        return targetFile
    }
}
