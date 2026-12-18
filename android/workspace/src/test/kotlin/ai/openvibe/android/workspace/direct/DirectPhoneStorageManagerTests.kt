// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.direct

import android.app.Application
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DirectPhoneStorageManagerTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun resolvesLocalExternalStorageTreeUrisAndRejectsCloudAndTraversal() {
        val manager = DirectPhoneStorageManager(allFilesAccessChecker = { true })

        assertEquals(
            "/storage/emulated/0/OpenVibe/projects",
            manager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AOpenVibe%2Fprojects"),
            ),
        )
        assertEquals(
            "/storage/emulated/0",
            manager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3A"),
            ),
        )
        assertEquals(
            "/storage/emulated/0/Documents/Repos",
            manager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/home%3ARepos"),
            ),
        )
        assertEquals(
            "/storage/1234-5678/Code",
            manager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/1234-5678%3ACode"),
            ),
        )
        assertNull(
            manager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.google.android.apps.docs.storage/tree/123"),
            ),
        )
        assertNull(
            manager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3A..%2Fetc"),
            ),
        )
    }

    @Test
    fun resolvesDirectPhoneBindsWhenGrantedAndFallsBackSafelyWhenDenied() {
        val guestHome = tempDir.newFolder("guest_home")
        val fakeExternalRoot = tempDir.newFolder("emulated_0").apply { mkdirs() }
        val fakeRootPath = fakeExternalRoot.absolutePath.replace('\\', '/')

        val deniedManager = DirectPhoneStorageManager(
            allFilesAccessChecker = { false },
            primaryExternalRootPath = fakeRootPath,
        )
        val fallback = deniedManager.resolveWorkspaceBinding("$fakeRootPath/OpenVibe/projects", guestHome)
        assertTrue(fallback.isPrivateGuest)
        assertTrue(fallback.missingAllFilesPermission)
        assertEquals("/root/projects-private", fallback.guestWorkDir)

        val grantedManager = DirectPhoneStorageManager(
            allFilesAccessChecker = { true },
            primaryExternalRootPath = fakeRootPath,
        )
        val direct = grantedManager.resolveWorkspaceBinding("$fakeRootPath/OpenVibe/projects", guestHome)
        assertFalse(direct.isPrivateGuest)
        assertFalse(direct.missingAllFilesPermission)
        assertEquals("$fakeRootPath/OpenVibe/projects", direct.guestWorkDir)
        assertTrue(direct.extraBindSpecs.any { it.guestPath == "/sdcard" })
        assertTrue(direct.extraBindSpecs.any { it.guestPath == fakeRootPath })

        val privateBinding = grantedManager.resolveWorkspaceBinding("/root/projects-private", guestHome)
        assertTrue(privateBinding.isPrivateGuest)
        assertTrue(privateBinding.extraBindSpecs.isEmpty())
    }

    @Test
    fun recordsAndDeduplicatesRecentWorkspaces() {
        val manager = DirectPhoneStorageManager(allFilesAccessChecker = { true })
        var json = "[]"
        json = manager.recordRecentWorkspace(json, "/storage/emulated/0/A", nowEpochMs = 1L)
        json = manager.recordRecentWorkspace(json, "/storage/emulated/0/B", nowEpochMs = 2L)
        json = manager.recordRecentWorkspace(json, "/storage/emulated/0/A", nowEpochMs = 3L)

        val list = manager.parseRecentWorkspaces(json)
        assertEquals(listOf("/storage/emulated/0/A", "/storage/emulated/0/B"), list.map { it.path })
    }
}
