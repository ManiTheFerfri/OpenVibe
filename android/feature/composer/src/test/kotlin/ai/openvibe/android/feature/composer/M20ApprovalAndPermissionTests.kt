// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.composer

import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodePermissionRequest
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.feature.composer.openvibe.PermissionDecisionCoordinator
import android.app.Application
import android.content.Intent
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class M20ApprovalAndPermissionTests {
    @Test
    fun permissionCoordinatorAutoRejectsAt30MinutesAndHandlesNotificationActions() = runBlocking {
        var fakeElapsedMs = 10_000L
        val clock = object : MonotonicClock {
            override fun elapsedRealtime(): Long = fakeElapsedMs
            override fun currentTimeMillis(): Long = fakeElapsedMs
            override fun bootId(): String = "boot-test"
        }

        val recordedCalls = mutableListOf<Triple<String, String, OpenCodePermissionReply>>()
        val coordinator = PermissionDecisionCoordinator(
            clock = clock,
            replySender = { _, sessionID, requestID, reply, _ ->
                recordedCalls += Triple(sessionID, requestID, reply)
            },
        )

        val req = OpenCodePermissionRequest(
            id = "req_1",
            sessionID = "sess_m20",
            action = "shell",
            resources = listOf("npm test"),
        )
        val askedAt = fakeElapsedMs

        // At 29m 59s, prompt must still be pending (NOT auto-denied yet)
        fakeElapsedMs = askedAt + PermissionDecisionCoordinator.PERMISSION_PROMPT_TIMEOUT_MS - 1_000L
        assertFalse(coordinator.evaluateTimeoutAndAutoRejectIfExpired(
            server = OpenCodeServer("http://127.0.0.1:4096", "opencode", "secret"),
            request = req,
            askedAtElapsedMs = askedAt,
        ))
        assertTrue(recordedCalls.isEmpty())

        // At 30m 00s, prompt auto-resolves to Reject (Deny)
        fakeElapsedMs = askedAt + PermissionDecisionCoordinator.PERMISSION_PROMPT_TIMEOUT_MS
        assertTrue(coordinator.evaluateTimeoutAndAutoRejectIfExpired(
            server = OpenCodeServer("http://127.0.0.1:4096", "opencode", "secret"),
            request = req,
            askedAtElapsedMs = askedAt,
        ))
        assertEquals(listOf(Triple("sess_m20", "req_1", OpenCodePermissionReply.Reject)), recordedCalls)

        // Background notification intent parity ("once")
        val notifIntent = Intent(PermissionDecisionCoordinator.ACTION_PERMISSION_DECISION).apply {
            putExtra(PermissionDecisionCoordinator.EXTRA_SESSION_ID, "sess_m20")
            putExtra(PermissionDecisionCoordinator.EXTRA_REQUEST_ID, "req_2")
            putExtra(PermissionDecisionCoordinator.EXTRA_DECISION, "once")
        }
        val notifRes = coordinator.handleNotificationAction(
            server = OpenCodeServer("http://127.0.0.1:4096", "opencode", "secret"),
            intent = notifIntent,
        )
        assertTrue(notifRes.isSuccess)
        assertEquals(OpenCodePermissionReply.Once, notifRes.getOrThrow())
        assertEquals(Triple("sess_m20", "req_2", OpenCodePermissionReply.Once), recordedCalls.last())
    }

    @Test
    fun permissionCoordinatorSendsLiveJsonOverMockWebServer() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("true"))
        server.start()
        try {
            val baseUrl = server.url("/").toString().removeSuffix("/")
            val coordinator = PermissionDecisionCoordinator()
            val res = coordinator.submitDecision(
                server = OpenCodeServer(url = baseUrl, username = "opencode", password = "secret"),
                sessionID = "sess_wire",
                requestID = "req_wire",
                reply = OpenCodePermissionReply.Always,
                message = "approved from test",
            )
            assertTrue(res.isSuccess)
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/session/sess_wire/permission/req_wire/reply", recorded.path)
            val body = recorded.body.readUtf8()
            assertTrue(body.contains("\"decision\":\"always\""))

            val unexpectedIntent = Intent("ai.openvibe.android.UNKNOWN_ACTION")
            val invalidRes = coordinator.handleNotificationAction(
                server = OpenCodeServer(url = baseUrl, username = "opencode", password = "secret"),
                intent = unexpectedIntent,
            )
            assertTrue("Unexpected action must fail cleanly", invalidRes.isFailure)
        } finally {
            server.shutdown()
        }
    }
}
