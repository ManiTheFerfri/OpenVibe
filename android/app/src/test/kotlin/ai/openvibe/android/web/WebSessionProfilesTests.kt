// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSessionProfilesTests {

    @Test
    fun localTargetUsesDedicatedLocalProfile() {
        assertEquals(WebSessionProfiles.LOCAL_PROFILE_NAME, WebSessionProfiles.profileNameForTarget("local"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankTargetIdIsRejected() {
        WebSessionProfiles.profileNameForTarget("")
    }

    @Test(expected = IllegalArgumentException::class)
    fun whitespaceTargetIdIsRejected() {
        WebSessionProfiles.profileNameForTarget("   ")
    }

    @Test
    fun remoteTargetIdsAreHashedWithoutSanitizationCollisions() {
        val a = WebSessionProfiles.profileNameForTarget("foo:bar")
        val b = WebSessionProfiles.profileNameForTarget("foo/bar")
        val c = WebSessionProfiles.profileNameForTarget("foo-bar")

        assertTrue(a.startsWith("openvibe-remote-"))
        assertTrue(b.startsWith("openvibe-remote-"))
        assertTrue(c.startsWith("openvibe-remote-"))
        assertNotEquals(a, b)
        assertNotEquals(a, c)
        assertNotEquals(b, c)
        assertEquals(a, WebSessionProfiles.profileNameForTarget("foo:bar"))
        assertEquals("openvibe-remote-".length + 16, a.length)
    }
}
