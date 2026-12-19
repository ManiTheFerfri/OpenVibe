// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import ai.openvibe.android.core.net.AllowedOrigin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class OpenChamberWebViewSecurityTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun shouldStayInChamberEnforcesExactOriginAndRestrictsCloudflareAccessToRemote() {
        val localOrigin = AllowedOrigin.parse("http://127.0.0.1:4197")!!
        assertTrue(OpenChamberWebView.shouldStayInChamber("local", localOrigin, "http", "127.0.0.1", 4197))
        assertFalse(OpenChamberWebView.shouldStayInChamber("local", localOrigin, "http", "127.0.0.1", 4198))
        assertFalse(OpenChamberWebView.shouldStayInChamber("local", localOrigin, "https", "127.0.0.1", 4197))
        assertFalse(
            "local chamber must never stay on cloudflareaccess.com",
            OpenChamberWebView.shouldStayInChamber("local", localOrigin, "https", "team.cloudflareaccess.com", -1),
        )

        val remoteOrigin = AllowedOrigin.parse("https://chamber.example.com")!!
        assertTrue(OpenChamberWebView.shouldStayInChamber("remote:r1", remoteOrigin, "https", "chamber.example.com", 443))
        assertFalse(OpenChamberWebView.shouldStayInChamber("remote:r1", remoteOrigin, "http", "chamber.example.com", 80))
        assertTrue(OpenChamberWebView.shouldStayInChamber("remote:r1", remoteOrigin, "https", "team.cloudflareaccess.com", -1))
        assertFalse(OpenChamberWebView.shouldStayInChamber("remote:r1", remoteOrigin, "http", "team.cloudflareaccess.com", 80))
        assertFalse(OpenChamberWebView.shouldStayInChamber("remote:r1", remoteOrigin, "https", "evilcloudflareaccess.com", 443))

        val ipv6Origin = AllowedOrigin.parse("http://[::1]:3000")!!
        assertTrue(OpenChamberWebView.shouldStayInChamber("remote:v6", ipv6Origin, "http", "[::1]", 3000))
        assertTrue(OpenChamberWebView.shouldStayInChamber("remote:v6", ipv6Origin, "http", "0:0:0:0:0:0:0:1", 3000))
    }

    @Test
    fun sanitizeAndUniquifyDownloadFileNames() {
        assertEquals("report.json", OpenChamberWebView.sanitizeDownloadFileName("../../etc/report.json"))
        assertEquals("bashrc", OpenChamberWebView.sanitizeDownloadFileName(".bashrc"))
        assertEquals("openvibe-export.bin", OpenChamberWebView.sanitizeDownloadFileName("..."))
        assertEquals("my_file.txt", OpenChamberWebView.sanitizeDownloadFileName("my\u0000 file.txt"))
        val longName = OpenChamberWebView.sanitizeDownloadFileName("${"a".repeat(200)}.${"b".repeat(40)}")
        val stem = longName.substringBeforeLast('.')
        val ext = longName.substringAfterLast('.')
        assertTrue(stem.length <= 80)
        assertTrue(ext.length <= 16)

        val dir = tempDir.newFolder("downloads")
        val first = OpenChamberWebView.resolveUniqueDownloadFile(dir, "export.txt")
        assertEquals("export.txt", first.name)
        first.writeText("one")
        val second = OpenChamberWebView.resolveUniqueDownloadFile(dir, "export.txt")
        assertEquals("export (1).txt", second.name)
    }

    @Test
    fun decodeAndSaveBase64DownloadWritesAtomicallyAndCapsSize() {
        val dir = tempDir.newFolder("dl-atomic")
        val payload = "hello openvibe export".toByteArray(Charsets.UTF_8)
        val encoded = Base64.getEncoder().encodeToString(payload)

        val saved1 = OpenChamberWebView.decodeAndSaveBase64Download(
            base64Data = encoded,
            requestedFileName = "../.hidden.txt",
            targetDir = dir,
            base64Decoder = { Base64.getDecoder().decode(it) },
        ).getOrThrow()
        assertEquals("hidden.txt", saved1.name)
        assertArrayEquals(payload, saved1.readBytes())

        val saved2 = OpenChamberWebView.decodeAndSaveBase64Download(
            base64Data = encoded,
            requestedFileName = "../.hidden.txt",
            targetDir = dir,
            base64Decoder = { Base64.getDecoder().decode(it) },
        ).getOrThrow()
        assertEquals("hidden (1).txt", saved2.name)
        assertTrue(File(dir, ".openvibe-dl-").parentFile!!.listFiles()!!.none { it.name.endsWith(".tmp") })

        val oversized = OpenChamberWebView.decodeAndSaveBase64Download(
            base64Data = "abcd",
            requestedFileName = "huge.bin",
            targetDir = dir,
            base64Decoder = { ByteArray(OpenChamberWebView.MAX_DOWNLOAD_BYTES + 1) },
        )
        assertTrue(oversized.isFailure)
    }

    @Test
    fun voiceHideScriptDoesNotMatchInvoiceSubstring() {
        val script = OpenChamberWebView.VOICE_HIDE_STYLE_SCRIPT
        assertFalse("Must not use substring *=voice", script.contains("*=\"voice\""))
        assertTrue("Must use word-match ~=voice", script.contains("~=\"voice\""))
    }

    @Test
    fun accessorySlashFallbackUsesPrototypeSetterAndReserveFileIsExclusive() {
        val fallback = OpenChamberWebView.ACCESSORY_SLASH_JS_FALLBACK
        assertTrue(fallback.contains("HTMLInputElement.prototype"))
        assertTrue(fallback.contains("HTMLTextAreaElement.prototype"))
        assertTrue(fallback.contains("getOwnPropertyDescriptor"))

        val dir = tempDir.newFolder("reserve-dl")
        val f1 = OpenChamberWebView.reserveUniqueDownloadFile(dir, "export.txt")
        val f2 = OpenChamberWebView.reserveUniqueDownloadFile(dir, "export.txt")
        assertEquals("export.txt", f1.name)
        assertEquals("export (1).txt", f2.name)
        assertTrue(f1.exists() && f2.exists())
    }
}
