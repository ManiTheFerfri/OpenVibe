// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.runtime

import ai.openvibe.android.engine.ipc.LoopbackPortAllocator

object OpenChamberPorts {
    const val PREFERRED_WEB_PORT = 4197

    fun reserveOpenChamberPort(excluded: Set<Int> = emptySet()): Int =
        LoopbackPortAllocator.reserveAvailablePort(PREFERRED_WEB_PORT, excluded)
}
