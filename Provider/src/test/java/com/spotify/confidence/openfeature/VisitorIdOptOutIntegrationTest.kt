package com.spotify.confidence.openfeature

import android.content.Context
import com.spotify.confidence.ConfidenceFactory
import com.spotify.confidence.ConfidenceValue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.util.concurrent.TimeUnit

class VisitorIdOptOutIntegrationTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun resolveRequestOmitsVisitorIdWhenDisabled() = runTest {
        val context = mock<Context>()
        whenever(context.filesDir).thenReturn(temporaryFolder.newFolder())
        whenever(context.getDir(any(), any())).thenReturn(temporaryFolder.newFolder())
        whenever(context.getSharedPreferences(any(), any())).thenReturn(InMemorySharedPreferences())

        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"resolvedFlags": [], "resolveToken": "token"}"""))
            val confidence = ConfidenceFactory.create(
                context = context,
                clientSecret = "test-secret",
                visitorIdEnabled = false,
                initialContext = mapOf("screen" to ConfidenceValue.String("consent")),
                resolveBaseUrl = server.url("/").toString()
            )
            val provider = ConfidenceFeatureProvider.create(confidence, initialisationStrategy = InitialisationStrategy.FetchAndActivate)
            try {
                provider.initialize(null)

                val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "No resolve request received" }
                assertEquals("/v1/flags:resolve", request.path)
                val evaluationContext = Json.parseToJsonElement(request.body.readUtf8()).jsonObject.getValue("evaluationContext").jsonObject
                assertEquals(JsonPrimitive("consent"), evaluationContext["screen"])
                assertFalse(evaluationContext.containsKey("visitor_id"))
            } finally {
                provider.shutdown()
            }
        }
    }
}
