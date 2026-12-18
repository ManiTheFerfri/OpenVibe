// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.app.AppFeature
import ai.opencode.core.store.StoreOf
import ai.openvibe.android.ui.OpenVibeControlRoomShell
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Coordinates embedded OpenVibe runtime startup, All Files Storage / folder picking,
 * Remote Chambers, Settings, and OpenChamber Mobile pooled WebView (`OpenVibeControlRoomShell`).
 */
@Composable
fun EmbeddedWorkspaceShell(
    @Suppress("UNUSED_PARAMETER") store: StoreOf<AppFeature.State, AppFeature.Action>,
    modifier: Modifier = Modifier,
) {
    OpenVibeControlRoomShell(modifier = modifier)
}
