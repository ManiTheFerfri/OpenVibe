// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.drawer.tree

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.database.WorkspaceLockState
import ai.openvibe.android.ui.state.FileDrawerBadgeKind
import ai.openvibe.android.ui.state.UiHarnessConstants
import ai.openvibe.android.workspace.lock.ActiveFileLockDescriptor
import ai.openvibe.android.workspace.lock.FileAccessKind
import ai.openvibe.android.workspace.lock.ManualWorkspaceFileWriter
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

@Immutable
data class WorkspaceTreeNodeUi(
    val relativePath: String,
    val displayName: String,
    val isDirectory: Boolean,
    val depth: Int,
    val badge: FileDrawerBadgeKind? = null,
)

enum class WorkspaceContextAction(val label: String) {
    NEW_FILE("New File"),
    NEW_FOLDER("New Folder"),
    RENAME("Rename"),
    DELETE("Delete"),
}

/**
 * Deterministic badge resolver computing the 5 live badge kinds (`§4.2.3`):
 * `WRITING`, `READING`, `MODIFIED`, `CONFLICT`, `INTERNAL_ONLY`.
 */
object WorkspaceFileBadgeResolver {
    private val HEAVY_ARTIFACT_DIRS = setOf(
        "node_modules", ".venv", "venv", "target", ".gradle", "build", ".next", "dist",
    )

    fun resolveBadge(
        relativePath: String,
        targetLocks: Map<String, ActiveFileLockDescriptor>,
        modifiedPaths: Set<String>,
        conflictPaths: Set<String>,
        syncHeavyDependencies: Boolean,
    ): FileDrawerBadgeKind? {
        val lock = targetLocks[relativePath]
        if (lock != null) {
            return when (lock.accessKind) {
                FileAccessKind.EDIT, FileAccessKind.WRITE, FileAccessKind.PATCH -> FileDrawerBadgeKind.WRITING
                FileAccessKind.READ -> FileDrawerBadgeKind.READING
            }
        }
        if (relativePath in conflictPaths) return FileDrawerBadgeKind.CONFLICT
        if (relativePath in modifiedPaths) return FileDrawerBadgeKind.MODIFIED
        if (!syncHeavyDependencies) {
            val segments = relativePath.trim('/').split('/')
            if (segments.any { it in HEAVY_ARTIFACT_DIRS }) {
                return FileDrawerBadgeKind.INTERNAL_ONLY
            }
        }
        return null
    }
}

/**
 * Lock-enforced workspace file mutations verifying [WorkspaceLockCoordinator.assertManualWritePermitted]
 * before creating, renaming, or deleting internal workspace files (`§4.2.3`, `M19`).
 */
class WorkspaceFileMutationController(
    private val filesDir: File,
    private val lockCoordinator: WorkspaceLockCoordinator,
    private val writer: ManualWorkspaceFileWriter = ManualWorkspaceFileWriter(filesDir, lockCoordinator),
) {
    private fun resolveSafeTarget(projectUuid: String, relativePath: String): Pair<File, File> {
        val clean = relativePath.trim().replace('\\', '/').trimStart('/').trimEnd('/')
        require(clean.isNotEmpty() && !clean.contains('\u0000')) { "Invalid relative path: '$relativePath'" }
        val segments = clean.split('/')
        require(segments.none { it.isEmpty() || it == "." || it == ".." }) { "Path traversal blocked: '$relativePath'" }
        val root = File(File(filesDir, "workspace"), projectUuid).canonicalFile
        var cursor = root
        for (segment in segments) {
            cursor = File(cursor, segment)
            if (Files.isSymbolicLink(cursor.toPath())) {
                throw SecurityException("Symlink blocked in workspace mutation path: '$relativePath'")
            }
        }
        val canonTarget = cursor.canonicalPath
        require(canonTarget.startsWith(root.canonicalPath + File.separator)) {
            "Path escape blocked: '$relativePath'"
        }
        return root to cursor
    }

    fun createNewFile(projectUuid: String, relativePath: String): Result<File> = runCatching {
        resolveSafeTarget(projectUuid, relativePath)
        writer.writeFile(projectUuid, relativePath, "".toByteArray(StandardCharsets.UTF_8))
    }

    fun createNewFolder(projectUuid: String, relativePath: String): Result<File> = runCatching {
        lockCoordinator.assertManualWritePermitted(projectUuid, relativePath)
        val (_, target) = resolveSafeTarget(projectUuid, relativePath)
        target.mkdirs()
        target
    }

    fun renamePath(projectUuid: String, oldRel: String, newRel: String): Result<File> = runCatching {
        lockCoordinator.assertManualWritePermitted(projectUuid, oldRel)
        val (_, src) = resolveSafeTarget(projectUuid, oldRel)
        val (_, dst) = resolveSafeTarget(projectUuid, newRel)
        dst.parentFile?.mkdirs()
        check(src.renameTo(dst)) { "Failed renaming $oldRel -> $newRel" }
        dst
    }

    fun deletePath(projectUuid: String, relativePath: String): Result<Boolean> = runCatching {
        lockCoordinator.assertManualWritePermitted(projectUuid, relativePath)
        val (_, target) = resolveSafeTarget(projectUuid, relativePath)
        target.deleteRecursively()
    }
}

/**
 * Project file tree drawer (`36.dp` edge trigger companion, `§4.2.3`, `M19`):
 * - Displays strict LTR file paths with live `WRITING`, `READING`, `MODIFIED`, `CONFLICT`, and
 *   `INTERNAL_ONLY` badges.
 * - Disables context mutations at `0.38f` alpha ("Unavailable while agent is active") whenever
 *   `isManualEditPermitted == false`.
 */
@Composable
fun WorkspaceFileTreeDrawer(
    nodes: List<WorkspaceTreeNodeUi>,
    lockState: WorkspaceLockState,
    onSelectFile: (WorkspaceTreeNodeUi) -> Unit,
    onContextAction: (WorkspaceTreeNodeUi?, WorkspaceContextAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    val isManualEditPermitted =
        lockState == WorkspaceLockState.UNLOCKED_USER_EDITABLE ||
            lockState == WorkspaceLockState.PAUSED_USER_EDITING

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag("openvibe_workspace_file_tree_drawer"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Drawer top quick actions (`38%` alpha when locked)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(WorkspaceContextAction.NEW_FILE, WorkspaceContextAction.NEW_FOLDER).forEach { action ->
                OutlinedButton(
                    onClick = { onContextAction(null, action) },
                    enabled = isManualEditPermitted,
                    border = BorderStroke(1.dp, colors.border),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .alpha(if (isManualEditPermitted) 1f else 0.38f)
                        .testTag("openvibe_tree_action_${action.name.lowercase()}"),
                ) {
                    Text(action.label, style = OpenCodeTextStyles.caption1)
                }
            }
        }
        if (!isManualEditPermitted) {
            Text(
                text = "File mutations unavailable while agent is active",
                style = OpenCodeTextStyles.caption2,
                color = colors.secondaryText,
                modifier = Modifier.testTag("openvibe_tree_locked_hint"),
            )
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(nodes, key = { it.relativePath }) { node ->
                var menuOpen by remember { mutableStateOf(false) }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.groupedCard,
                    border = BorderStroke(0.5.dp, colors.rowDivider),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .clickable { onSelectFile(node) }
                        .testTag("openvibe_tree_node_${node.relativePath}"),
                ) {
                    LtrCodeSubtree {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = (10 + node.depth * 14).dp,
                                    end = 6.dp,
                                    top = 8.dp,
                                    bottom = 8.dp,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (node.isDirectory) "${node.displayName}/" else node.displayName,
                                style = OpenCodeTextStyles.caption1.copy(
                                    fontFamily = OpenCodeFonts.jetbrainsMono,
                                    fontWeight = if (node.isDirectory) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                color = colors.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )

                            node.badge?.let { badge -> FileStatusBadgePill(badge) }

                            Box {
                                OutlinedButton(
                                    onClick = { menuOpen = true },
                                    contentPadding = PaddingValues(horizontal = 8.dp),
                                    border = BorderStroke(0.5.dp, colors.border),
                                    modifier = Modifier
                                        .defaultMinSize(
                                            minWidth = UiHarnessConstants.MIN_TOUCH_TARGET_DP,
                                            minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP,
                                        )
                                        .testTag("openvibe_tree_more_${node.relativePath}"),
                                ) {
                                    Text("⋯", style = OpenCodeTextStyles.subheadline)
                                }
                                DropdownMenu(
                                    expanded = menuOpen,
                                    onDismissRequest = { menuOpen = false },
                                ) {
                                    WorkspaceContextAction.entries.forEach { action ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = if (isManualEditPermitted) {
                                                        action.label
                                                    } else {
                                                        "${action.label} (Unavailable while agent is active)"
                                                    },
                                                    modifier = Modifier.alpha(if (isManualEditPermitted) 1f else 0.38f),
                                                )
                                            },
                                            enabled = isManualEditPermitted,
                                            onClick = {
                                                menuOpen = false
                                                onContextAction(node, action)
                                            },
                                            modifier = Modifier.testTag(
                                                "openvibe_ctx_${action.name.lowercase()}_${node.relativePath}",
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FileStatusBadgePill(badge: FileDrawerBadgeKind) {
    val (label, bg, fg) = when (badge) {
        FileDrawerBadgeKind.WRITING -> Triple("Writing", Color(0xFFE65100).copy(alpha = 0.16f), Color(0xFFE65100))
        FileDrawerBadgeKind.READING -> Triple("Reading", Color(0xFF1976D2).copy(alpha = 0.14f), Color(0xFF1976D2))
        FileDrawerBadgeKind.MODIFIED -> Triple("M", Color(0xFF2E7D32).copy(alpha = 0.16f), Color(0xFF2E7D32))
        FileDrawerBadgeKind.CONFLICT -> Triple("Conflict", Color(0xFFC62828).copy(alpha = 0.16f), Color(0xFFC62828))
        FileDrawerBadgeKind.INTERNAL_ONLY -> Triple("Internal-Only", Color(0xFF546E7A).copy(alpha = 0.16f), Color(0xFF546E7A))
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg,
        modifier = Modifier.testTag("openvibe_file_badge_${badge.name.lowercase()}"),
    ) {
        Text(
            text = label,
            style = OpenCodeTextStyles.caption2.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}
