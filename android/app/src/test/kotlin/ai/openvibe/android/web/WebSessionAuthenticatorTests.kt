// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.util.concurrent.TimeUnit

class WebSessionAuthenticatorTests {
    private lateinit var server: MockWebServer

    companion object {
        @JvmStatic
        @BeforeClass
        fun allowOriginHeaderOnDesktopJdk() {
            // Android's OkHttp-backed HttpURLConnection allows Origin natively; desktop OpenJDK
            // drops it silently unless this property is set before HttpURLConnection loads.
            System.setProperty("sun.net.http.allowRestrictedHeaders", "true")
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun rejectsNonHttpSchemesAndUserInfoAndRedactsErrors() = runBlocking {
        val jsScheme = WebSessionAuthenticator.authenticateSessionWithCookies(
            baseUrl = "javascript:alert(1)",
            password = "secret",
        )
        assertTrue(jsScheme is WebAuthOutcome.Error)

        val fileScheme = WebSessionAuthenticator.authenticateSessionWithCookies(
            baseUrl = "file:///etc/passwd",
            password = null,
        )
        assertTrue(fileScheme is WebAuthOutcome.Error)

        val withUserInfo = WebSessionAuthenticator.authenticateSessionWithCookies(
            baseUrl = "https://alice:topsecret@example.com/app?apiKey=xyz",
            password = "pw",
        )
        assertTrue(withUserInfo is WebAuthOutcome.Error)
        val msg = (withUserInfo as WebAuthOutcome.Error).message
        assertFalse("userInfo leaked: $msg", msg.contains("topsecret"))
        assertFalse("query leaked: $msg", msg.contains("xyz"))
    }

    @Test
    fun postAuth200SendsOriginAndPersistsCookies() = runBlocking {
        val baseUrl = server.url("").toString().trimEnd('/')
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "oc_session=abc123; HttpOnly; Path=/"),
        )

        val savedCookies = mutableListOf<String>()
        val outcome = WebSessionAuthenticator.authenticateSessionWithCookies(
            baseUrl = baseUrl,
            password = "my\"pass\\word",
            username = "mani",
            onSetCookies = { savedCookies.addAll(it) },
            allowInsecureHttp = true,
        )
        assertEquals(WebAuthOutcome.Authenticated, outcome)
        assertEquals(listOf("oc_session=abc123; HttpOnly; Path=/"), savedCookies)

        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", req.method)
        assertEquals("/auth/session", req.path)
        assertEquals(baseUrl, req.getHeader("Origin"))
        assertEquals("{\"password\":\"my\\\"pass\\\\word\",\"username\":\"mani\"}", req.body.readUtf8())
    }

    @Test
    fun postAuth302And404And401And403MapCorrectly() = runBlocking {
        val baseUrl = server.url("").toString().trimEnd('/')

        // 302 with cookie + safe redirect -> Authenticated
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Set-Cookie", "session=valid; Path=/")
                .addHeader("Location", "/mobile.html"),
        )
        assertEquals(
            WebAuthOutcome.Authenticated,
            WebSessionAuthenticator.authenticateSessionWithCookies(baseUrl, "pw", allowInsecureHttp = true),
        )

        // 302 redirecting to /login even with cookie -> NeedsCredentials
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Set-Cookie", "session=stale; Path=/")
                .addHeader("Location", "/login"),
        )
        assertTrue(
            WebSessionAuthenticator.authenticateSessionWithCookies(baseUrl, "pw", allowInsecureHttp = true)
                is WebAuthOutcome.NeedsCredentials,
        )

        // 303 with ?error=invalid -> NeedsCredentials
        server.enqueue(
            MockResponse()
                .setResponseCode(303)
                .addHeader("Set-Cookie", "session=x; Path=/")
                .addHeader("Location", "/?error=invalid"),
        )
        assertTrue(
            WebSessionAuthenticator.authenticateSessionWithCookies(baseUrl, "pw", allowInsecureHttp = true)
                is WebAuthOutcome.NeedsCredentials,
        )

        // 302 without non-empty cookie -> NeedsCredentials
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Set-Cookie", "session=; Max-Age=0")
                .addHeader("Location", "/mobile.html"),
        )
        assertTrue(
            WebSessionAuthenticator.authenticateSessionWithCookies(baseUrl, "pw", allowInsecureHttp = true)
                is WebAuthOutcome.NeedsCredentials,
        )

        // 404 must NOT be treated as Authenticated
        server.enqueue(MockResponse().setResponseCode(404))
        assertTrue(
            WebSessionAuthenticator.authenticateSessionWithCookies(baseUrl, "pw", allowInsecureHttp = true)
                is WebAuthOutcome.Error,
        )

        // 401 and 403 -> NeedsCredentials
        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue(
            WebSessionAuthenticator.authenticateSessionWithCookies(baseUrl, "pw", allowInsecureHttp = true)
                is WebAuthOutcome.NeedsCredentials,
        )
        server.enqueue(MockResponse().setResponseCode(403))
        assertTrue(
            WebSessionAuthenticator.authenticateSessionWithCookies(baseUrl, "pw", allowInsecureHttp = true)
                is WebAuthOutcome.NeedsCredentials,
        )
    }

    @Test
    fun unauthenticatedProbeAttachesCookiesAndRejects403() = runBlocking {
        val baseUrl = server.url("").toString().trimEnd('/')
        server.enqueue(MockResponse().setResponseCode(200))
        val ok = WebSessionAuthenticator.authenticateSessionWithCookies(
            baseUrl = baseUrl,
            password = null,
            existingCookieHeader = "CF_Authorization=tok123",
            allowInsecureHttp = true,
        )
        assertEquals(WebAuthOutcome.Authenticated, ok)
        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/api/config/settings", req.path)
        assertEquals("CF_Authorization=tok123", req.getHeader("Cookie"))

        server.enqueue(MockResponse().setResponseCode(403))
        assertTrue(
            WebSessionAuthenticator.authenticateSessionWithCookies(
                baseUrl = baseUrl,
                password = null,
                allowInsecureHttp = true,
            ) is WebAuthOutcome.NeedsCredentials,
        )

        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue(
            WebSessionAuthenticator.authenticateSessionWithCookies(
                baseUrl = baseUrl,
                password = null,
                allowInsecureHttp = true,
            ) is WebAuthOutcome.NeedsCredentials,
        )
    }

    @Test
    fun cancellationPropagatesCleanly() = runBlocking {
        val baseUrl = server.url("").toString().trimEnd('/')
        server.enqueue(MockResponse().setResponseCode(200).setHeadersDelay(5, TimeUnit.SECONDS))

        var cancelled = false
        val job = launch {
            try {
                WebSessionAuthenticator.authenticateSessionWithCookies(baseUrl, "pw", allowInsecureHttp = true)
            } catch (ce: CancellationException) {
                cancelled = true
                throw ce
            }
        }
        delay(100)
        job.cancel()
        job.join()
        assertTrue(cancelled)
    }

    @Test
    fun rejectsDeletionCookiesSigninCrossOriginRedirectsAndBlockedTestTargets() = runBlocking {
        val baseUrl = server.url("").toString().trimEnd('/')

        // Deletion cookie with non-empty value + Max-Age=0 / -1 rejected, onSetCookies NOT called
        for (header in listOf("session=deleted; Max-Age=0", "session=deleted; Max-Age=-1")) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Set-Cookie", header)
                    .addHeader("Location", "/mobile.html"),
            )
            val saved = mutableListOf<String>()
            val outcome = WebSessionAuthenticator.authenticateSessionWithCookies(
                baseUrl = baseUrl,
                password = "pw",
                onSetCookies = { saved.addAll(it) },
                allowInsecureHttp = true,
            )
            assertTrue("Expected NeedsCredentials for $header", outcome is WebAuthOutcome.NeedsCredentials)
            assertTrue("Must not save rejected cookies", saved.isEmpty())
        }

        // /signin and cross-origin redirect rejected
        for (loc in listOf("/signin", "https://evil.example.com/mobile.html", "//evil.example.com/mobile.html")) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Set-Cookie", "session=valid; Path=/")
                    .addHeader("Location", loc),
            )
            val saved = mutableListOf<String>()
            val outcome = WebSessionAuthenticator.authenticateSessionWithCookies(
                baseUrl = baseUrl,
                password = "pw",
                onSetCookies = { saved.addAll(it) },
                allowInsecureHttp = true,
            )
            assertTrue("Expected NeedsCredentials for redirect $loc", outcome is WebAuthOutcome.NeedsCredentials)
            assertTrue("Must not save cookies on rejected redirect $loc", saved.isEmpty())
        }

        // 401 must not invoke onSetCookies
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .addHeader("Set-Cookie", "session=bad; Path=/"),
        )
        val saved401 = mutableListOf<String>()
        assertTrue(
            WebSessionAuthenticator.authenticateSessionWithCookies(
                baseUrl = baseUrl,
                password = "pw",
                onSetCookies = { saved401.addAll(it) },
                allowInsecureHttp = true,
            ) is WebAuthOutcome.NeedsCredentials,
        )
        assertTrue(saved401.isEmpty())

        // testConnection blocks metadata and OpenVibe reserved loopback ports
        assertFalse(WebSessionAuthenticator.testConnection("http://169.254.169.254", null, allowInsecureHttp = true).ok)
        assertFalse(WebSessionAuthenticator.testConnection("http://127.0.0.1:4197", null, allowInsecureHttp = false).ok)
    }
}
