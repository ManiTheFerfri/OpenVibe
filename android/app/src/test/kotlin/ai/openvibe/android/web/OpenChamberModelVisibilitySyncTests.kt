// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.web

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenChamberModelVisibilitySyncTests {

    @Test
    fun extractPaidOpencodeModelIdsFiltersStrictlyByCostAndFallbackSuffix() {
        val catalog = """
            {
              "location": {"directory": "/root/projects-private"},
              "data": [
                {"id":"big-pickle","modelID":"big-pickle","providerID":"opencode","cost":[{"input":0,"output":0}]},
                {"id":"deepseek-v4.1-flash-free","modelID":"deepseek-v4.1-flash-free","providerID":"opencode","cost":[{"input":0,"output":0}]},
                {"id":"claude-sonnet-4-5","modelID":"claude-sonnet-4-5","providerID":"opencode","cost":[{"input":3.0,"output":15.0}]},
                {"id":"weird-output-paid","modelID":"weird-output-paid","providerID":"opencode","cost":[{"input":0,"output":1.2}]},
                {"id":"mystery-free","modelID":"mystery-free","providerID":"opencode"},
                {"id":"mystery-paid","modelID":"mystery-paid","providerID":"opencode"},
                {"id":"grok-code","modelID":"grok-code","providerID":"opencode"},
                {"id":"gpt-5","modelID":"gpt-5","providerID":"openai","cost":[{"input":5.0,"output":15.0}]}
              ]
            }
        """.trimIndent()

        val (total, paid) = OpenChamberModelVisibilitySync.extractPaidOpencodeModelIds(catalog)
        assertEquals(7, total)
        assertEquals(listOf("claude-sonnet-4-5", "weird-output-paid", "mystery-paid"), paid)
    }

    @Test
    fun applyZenModelVisibilityHidesPaidModelsAndClearsWhenShown() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val catalogBody = """
                {
                  "location": {"directory": "/root/projects-private"},
                  "data": [
                    {"id":"big-pickle","modelID":"big-pickle","providerID":"opencode","cost":[{"input":0,"output":0}]},
                    {"id":"claude-sonnet-4-5","modelID":"claude-sonnet-4-5","providerID":"opencode","cost":[{"input":3.0,"output":15.0}]},
                    {"id":"gpt-5","modelID":"gpt-5","providerID":"opencode","cost":[{"input":5.0,"output":15.0}]}
                  ]
                }
            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(200).setBody(catalogBody))
            server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))

            val hideRes = OpenChamberModelVisibilitySync.applyZenModelVisibility(
                baseUrl = baseUrl,
                uiPassword = "pw",
                guestWorkDir = "/root/projects-private",
                showPaidModels = false,
                cookieOverride = "oc_session=abc",
            )
            assertEquals(2, hideRes.getOrThrow())

            val getReq = server.takeRequest()
            assertTrue(getReq.path!!.startsWith("/api/openchamber/settings/catalog/model?directory="))
            assertEquals("oc_session=abc", getReq.getHeader("Cookie"))

            val putReq = server.takeRequest()
            assertEquals("PUT", putReq.method)
            assertEquals("/api/config/model-visibility", putReq.path)
            val putJson = Json.parseToJsonElement(putReq.body.readUtf8()).jsonObject
            assertEquals("opencode", putJson["providerID"]!!.jsonPrimitive.content)
            assertEquals("replace", putJson["action"]!!.jsonPrimitive.content)
            assertEquals(
                listOf("claude-sonnet-4-5", "gpt-5"),
                putJson["modelIDs"]!!.jsonArray.map { it.jsonPrimitive.content },
            )

            // Now show all paid models again
            server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
            val showRes = OpenChamberModelVisibilitySync.applyZenModelVisibility(
                baseUrl = baseUrl,
                uiPassword = "pw",
                guestWorkDir = "/root/projects-private",
                showPaidModels = true,
                cookieOverride = "oc_session=abc",
            )
            assertEquals(0, showRes.getOrThrow())
            val showPut = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertEquals("replace", showPut["action"]!!.jsonPrimitive.content)
            assertTrue(showPut["modelIDs"]!!.jsonArray.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun applyZenModelVisibilityFailsWhenCatalogHasZeroOpencodeModels() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"location":{"directory":"/root"},"data":[]}"""))
            val res = OpenChamberModelVisibilitySync.applyZenModelVisibility(
                baseUrl = server.url("/").toString().trimEnd('/'),
                uiPassword = "pw",
                guestWorkDir = "/root",
                showPaidModels = false,
                cookieOverride = "oc_session=abc",
            )
            assertTrue(res.isFailure)
        } finally {
            server.shutdown()
        }
    }
}
