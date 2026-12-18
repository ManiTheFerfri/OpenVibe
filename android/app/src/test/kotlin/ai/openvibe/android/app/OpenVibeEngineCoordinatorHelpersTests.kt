// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenVibeEngineCoordinatorHelpersTests {
    @Test
    fun safeProjectUuidForGuestDirIsFilesystemSafeAndDeterministic() {
        val raw = "/storage/emulated/0/My Projects/پروژه آزمایشی (v1)/app"
        val id1 = OpenVibeEngineCoordinator.safeProjectUuidForGuestDir(raw)
        val id2 = OpenVibeEngineCoordinator.safeProjectUuidForGuestDir(raw)
        assertEquals(id1, id2)
        assertTrue("Expected proj_<24 hex>, got $id1", Regex("^proj_[0-9a-f]{24}$").matches(id1))
        assertFalse(id1.contains(' '))
        assertFalse(id1.contains('/'))
    }

    @Test
    fun sanitizeNotificationTextStripsControlsAndTruncates() {
        val dirty = "Hello\r\n\t\u0000\u0007World   " + "x".repeat(300)
        val clean = OpenVibeEngineCoordinator.sanitizeNotificationText(dirty, maxChars = 80)
        assertEquals(80, clean.length)
        assertFalse(clean.any { it.code < 0x20 || it == '\u007F' })
        assertTrue(clean.startsWith("Hello"))
    }
}
