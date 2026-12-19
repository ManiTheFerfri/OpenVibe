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
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DirectPhoneStorageManagerTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun resolvesLocalExternalStorageTreeUrisAndRejectsCloudRestrictedAndTraversal() {
        val fakeRoot = tempDir.newFolder("emulated_0").apply { mkdirs() }
        val mountedSdManager = DirectPhoneStorageManager(
            allFilesAccessChecker = { true },
            primaryExternalRootPath = fakeRoot.absolutePath,
            secondaryVolumeAccessibleChecker = { it.path == "/storage/1234-5678" },
        )

        assertEquals(
            "${fakeRoot.absolutePath}/OpenVibe/projects",
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AOpenVibe%2Fprojects"),
            ),
        )
        assertEquals(
            "${fakeRoot.absolutePath}/OpenVibe/projects",
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/PRIMARY%3AOpenVibe%2Fprojects"),
            ),
        )
        assertEquals(
            fakeRoot.absolutePath,
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3A"),
            ),
        )
        assertEquals(
            "${fakeRoot.absolutePath}/Documents/Repos",
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/HOME%3ARepos"),
            ),
        )
        assertEquals(
            "/storage/1234-5678/Code",
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/1234-5678%3ACode"),
            ),
        )
        // Downloads raw: URI inside primary storage resolves cleanly; non-raw or outside storage rejected
        assertEquals(
            "${fakeRoot.absolutePath}/Download/myrepo",
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.providers.downloads.documents/tree/raw%3A${Uri.encode("${fakeRoot.absolutePath}/Download/myrepo")}"),
            ),
        )
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.providers.downloads.documents/tree/raw%3A%2Fdata%2Fdata%2Fai.openvibe.android%2Ffiles"),
            ),
        )
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.providers.downloads.documents/tree/msf%3A12345"),
            ),
        )
        // Cloud, traversal, backslash, colon, Android/data, Android/obb
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.google.android.apps.docs.storage/tree/123"),
            ),
        )
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3A..%2Fetc"),
            ),
        )
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3Afoo%3Abar"),
            ),
        )
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3A..%5Cetc"),
            ),
        )
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AAndroid%2Fdata%2Fcom.example"),
            ),
        )
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3Aandroid%2FOBB%2Fcom.example"),
            ),
        )
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/1234-5678%3AAndroid%2Fdata"),
            ),
        )
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/1234-5678%3AAndroid"),
            ),
        )
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3Aandroid"),
            ),
        )
        assertNull(
            mountedSdManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.providers.downloads.documents/tree/raw%3A${Uri.encode("${fakeRoot.absolutePath}\\Download\\myrepo")}"),
            ),
        )

        // Default checker rejects unmounted secondary volume
        val unmountedManager = DirectPhoneStorageManager(
            allFilesAccessChecker = { true },
            primaryExternalRootPath = fakeRoot.absolutePath,
        )
        assertNull(
            unmountedManager.resolveDocumentTreeUriToPosixPath(
                Uri.parse("content://com.android.externalstorage.documents/tree/DEAD-BEEF%3ACode"),
            ),
        )
    }

    @Test
    fun narrowsBindMountToSelectedDirectoryAndOnlyBindsSdcardForExplicitRoot() {
        val guestHome = tempDir.newFolder("guest_home")
        val fakeExternalRoot = tempDir.newFolder("emulated_0").apply { mkdirs() }
        val fakeRootPath = fakeExternalRoot.canonicalPath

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
        val projectPath = "$fakeRootPath/OpenVibe/projects"
        val direct = grantedManager.resolveWorkspaceBinding(projectPath, guestHome)
        assertFalse(direct.isPrivateGuest)
        assertFalse(direct.missingAllFilesPermission)
        assertFalse(direct.rejectedUnsafePath)
        assertEquals(projectPath, direct.guestWorkDir)
        assertEquals(listOf(ProotBindSpec(projectPath, projectPath)), direct.extraBindSpecs)

        // Explicit storage root selection binds root + /sdcard
        val wholeRoot = grantedManager.resolveWorkspaceBinding(fakeRootPath, guestHome)
        assertFalse(wholeRoot.isPrivateGuest)
        assertEquals(
            listOf(
                ProotBindSpec(fakeRootPath, fakeRootPath),
                ProotBindSpec(fakeRootPath, "/sdcard"),
            ),
            wholeRoot.extraBindSpecs,
        )

        val privateBinding = grantedManager.resolveWorkspaceBinding("/root/projects-private", guestHome)
        assertTrue(privateBinding.isPrivateGuest)
        assertTrue(privateBinding.extraBindSpecs.isEmpty())
        assertFalse(privateBinding.rejectedUnsafePath)
    }

    @Test
    fun rejectsUnsafePathsInternalDirsWithoutAllowlistAndroidSubdirsAndSymlinkEscapes() {
        val guestHome = tempDir.newFolder("guest_home_sec")
        val fakeExternalRoot = tempDir.newFolder("emulated_sec").apply { mkdirs() }
        val outsideDir = tempDir.newFolder("outside_secret").apply { mkdirs() }
        val allowedInternal = tempDir.newFolder("allowed_internal").apply { mkdirs() }
        val fakeRootPath = fakeExternalRoot.canonicalPath

        val manager = DirectPhoneStorageManager(
            allFilesAccessChecker = { true },
            primaryExternalRootPath = fakeRootPath,
            allowedInternalRoots = listOf(allowedInternal),
        )

        val unsafeNonexistent = File(outsideDir, "must_not_be_created")
        val rejectedPaths = listOf(
            "/",
            "/data/data/ai.openvibe.android/files",
            "/data/user/0/ai.openvibe.android/shared_prefs",
            "/system/bin",
            "/proc/self",
            "/sys/kernel",
            unsafeNonexistent.absolutePath,
            "$fakeRootPath/Android/data/com.example.secret",
            "$fakeRootPath/Android/obb/com.example.game",
            "$fakeRootPath/android/Data",
            "$fakeRootPath/Android",
            "/storage/DEAD-BEEF/Code",
            "$fakeRootPath/bad:colon",
            "$fakeRootPath/bad\u0000nul",
        )
        for (bad in rejectedPaths) {
            val res = manager.resolveWorkspaceBinding(bad, guestHome)
            assertTrue("Expected private fallback for $bad", res.isPrivateGuest)
            assertTrue("Expected rejectedUnsafePath=true for $bad", res.rejectedUnsafePath)
            assertTrue("Expected no bind specs for $bad", res.extraBindSpecs.isEmpty())
        }
        assertFalse("Must never mkdirs() outside allowed roots", unsafeNonexistent.exists())

        // Symlink escaping outside primary external root must be rejected
        val escapingLink = File(fakeExternalRoot, "escape_link").toPath()
        Files.createSymbolicLink(escapingLink, outsideDir.toPath())
        val escapeRes = manager.resolveWorkspaceBinding("$fakeRootPath/escape_link/sub", guestHome)
        assertTrue(escapeRes.isPrivateGuest)
        assertTrue(escapeRes.rejectedUnsafePath)
        assertTrue(escapeRes.extraBindSpecs.isEmpty())

        // Symlink inside primary external root pointing to Android/data must be rejected
        val androidDataDir = File(fakeExternalRoot, "Android/data/com.other").apply { mkdirs() }
        val dataLink = File(fakeExternalRoot, "data_alias").toPath()
        Files.createSymbolicLink(dataLink, androidDataDir.toPath())
        val dataLinkRes = manager.resolveWorkspaceBinding("$fakeRootPath/data_alias", guestHome)
        assertTrue(dataLinkRes.isPrivateGuest)
        assertTrue(dataLinkRes.rejectedUnsafePath)
        assertTrue(dataLinkRes.extraBindSpecs.isEmpty())

        // Literal backslash in POSIX filename is preserved (not rewritten to '/')
        val backslashDir = File(fakeExternalRoot, "a\\b").apply { mkdirs() }
        val backslashRes = manager.resolveWorkspaceBinding(backslashDir.absolutePath, guestHome)
        assertFalse(backslashRes.isPrivateGuest)
        assertEquals(backslashDir.canonicalPath, backslashRes.guestWorkDir)

        // Explicitly allowlisted internal root IS permitted and narrowly bound
        val internalSub = "${allowedInternal.canonicalPath}/proj1"
        val internalRes = manager.resolveWorkspaceBinding(internalSub, guestHome)
        assertFalse(internalRes.isPrivateGuest)
        assertFalse(internalRes.rejectedUnsafePath)
        assertEquals(listOf(ProotBindSpec(internalSub, internalSub)), internalRes.extraBindSpecs)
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
