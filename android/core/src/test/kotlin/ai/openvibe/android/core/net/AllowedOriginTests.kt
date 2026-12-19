// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class AllowedOriginTests {

    @Test
    fun parsesAndNormalizesDefaultPortsAndIpv6() {
        val httpsDefault = AllowedOrigin.parse("HTTPS://Example.COM/mobile.html?token=abc")!!
        assertEquals("https", httpsDefault.scheme)
        assertEquals("example.com", httpsDefault.normalizedHost)
        assertEquals(443, httpsDefault.effectivePort)
        assertEquals("https://example.com", httpsDefault.toOriginRule())
        assertTrue(httpsDefault.matches(URI("https://example.com:443/api/ping")))
        assertFalse(httpsDefault.matches(URI("http://example.com/api/ping")))
        assertFalse(httpsDefault.matches(URI("https://example.com:8443/api/ping")))

        val httpDefault = AllowedOrigin.parse("http://127.0.0.1/foo")!!
        assertEquals(80, httpDefault.effectivePort)
        assertEquals("http://127.0.0.1", httpDefault.toOriginRule())
        assertTrue(httpDefault.matches("http://127.0.0.1:80/bar"))

        val ipv6 = AllowedOrigin.parse("http://[::1]:4197/mobile.html")!!
        assertEquals("http", ipv6.scheme)
        assertEquals("::1", ipv6.normalizedHost)
        assertEquals(4197, ipv6.effectivePort)
        assertEquals("http://[::1]:4197", ipv6.toOriginRule())
        assertTrue(ipv6.matches(URI("http://[0:0:0:0:0:0:0:1]:4197/api")))
        assertFalse(ipv6.matches(URI("http://[::1]:3000/api")))
    }

    @Test
    fun rejectsNonHttpSchemesAndInvalidPorts() {
        assertNull(AllowedOrigin.parse("javascript:alert(1)"))
        assertNull(AllowedOrigin.parse("file:///etc/passwd"))
        assertNull(AllowedOrigin.parse("ftp://example.com/file"))
        assertNull(AllowedOrigin.parse("https://example.com:99999"))
        assertNull(AllowedOrigin.parse(""))
    }

    @Test
    fun classifiesLoopbackMetadataAndCloudflareHosts() {
        assertTrue(AllowedOrigin.isLoopbackHost("127.0.0.1"))
        assertTrue(AllowedOrigin.isLoopbackHost("127.42.9.8"))
        assertTrue(AllowedOrigin.isLoopbackHost("LOCALHOST"))
        assertTrue(AllowedOrigin.isLoopbackHost("[::1]"))
        assertTrue(AllowedOrigin.isLoopbackHost("0:0:0:0:0:0:0:1"))
        assertTrue(AllowedOrigin.isLoopbackHost("::ffff:127.0.0.1"))
        assertFalse(AllowedOrigin.isLoopbackHost("192.168.1.10"))
        assertFalse(AllowedOrigin.isLoopbackHost("127.0.0.256"))

        assertTrue(AllowedOrigin.isBlockedMetadataOrUnspecifiedHost("169.254.169.254"))
        assertTrue(AllowedOrigin.isBlockedMetadataOrUnspecifiedHost("0.0.0.0"))
        assertTrue(AllowedOrigin.isBlockedMetadataOrUnspecifiedHost("[::]"))
        assertTrue(AllowedOrigin.isBlockedMetadataOrUnspecifiedHost("0:0:0:0:0:0:0:0"))
        assertTrue(AllowedOrigin.isBlockedMetadataOrUnspecifiedHost("::ffff:169.254.169.254"))
        assertTrue(AllowedOrigin.isBlockedMetadataOrUnspecifiedHost("::ffff:0.0.0.0"))
        assertTrue(AllowedOrigin.isBlockedMetadataOrUnspecifiedHost("metadata.google.internal"))
        assertFalse(AllowedOrigin.isBlockedMetadataOrUnspecifiedHost("10.0.0.5"))

        assertTrue(AllowedOrigin.isCloudflareAccessHost("myteam.cloudflareaccess.com"))
        assertFalse(AllowedOrigin.isCloudflareAccessHost("cloudflareaccess.com"))
        assertFalse(AllowedOrigin.isCloudflareAccessHost("evilcloudflareaccess.com"))
    }

    @Test
    fun redactUrlStripsUserInfoQueryAndFragment() {
        assertEquals("https://rig.example.com:8443/auth/session", AllowedOrigin.redactUrlForError("https://user:secret@rig.example.com:8443/auth/session?token=xyz#frag"))
        assertEquals("<invalid-url>", AllowedOrigin.redactUrlForError("not a url ::"))
    }

    @Test
    fun rejectsUserInfoTrailingDotBypassesAndAltIpv4EncodingsAndCanonicalizesIpv6() {
        // userInfo rejected in parse()
        assertNull(AllowedOrigin.parse("https://good.com@evil.com/"))
        assertNull(AllowedOrigin.parse("https://user:pass@example.com/"))

        // Trailing dot normalization
        assertTrue(AllowedOrigin.isLoopbackHost("localhost."))
        assertTrue(AllowedOrigin.isBlockedMetadataOrUnspecifiedHost("metadata.google.internal."))
        assertEquals("example.com", AllowedOrigin.normalizeHost("Example.COM."))

        // Strict RFC 5952 IPv6 canonicalization
        assertEquals("::1", AllowedOrigin.normalizeHost("0::1"))
        assertEquals("::ffff:127.0.0.1", AllowedOrigin.normalizeHost("0:0:0:0:0:ffff:127.0.0.1"))
        assertEquals("::ffff:127.0.0.1", AllowedOrigin.normalizeHost("0:0:0:0:0:ffff:7f00:1"))
        assertTrue(AllowedOrigin.isLoopbackHost("0:0:0:0:0:ffff:7f00:1"))
        assertFalse(AllowedOrigin.isLoopbackHost("::ffff:7f00:1:2"))
        assertTrue(AllowedOrigin.isBlockedMetadataOrUnspecifiedHost("0:0:0:0:0:ffff:a9fe:a9fe"))

        // Alternate IPv4 encodings rejected
        for (alt in listOf("2130706433", "0x7f000001", "127.1", "0177.0.0.1", "0x7f.0.0.1")) {
            assertNull("Expected alt IPv4 rejected: $alt", AllowedOrigin.normalizeHost(alt))
            assertNull("Expected alt IPv4 URL rejected: http://$alt:8080", AllowedOrigin.parse("http://$alt:8080"))
        }
    }
}
