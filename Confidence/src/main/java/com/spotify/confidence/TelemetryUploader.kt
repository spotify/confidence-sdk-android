package com.spotify.confidence

import com.spotify.confidence.client.await
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

// Fire-and-forget, at-most-once: failures are logged and the batch is dropped.
internal class TelemetryUploader(
    private val clientSecret: String,
    private val httpClient: OkHttpClient,
    private val baseUrl: HttpUrl,
    private val scope: CoroutineScope,
    private val debugLogger: DebugLogger?
) {
    fun upload(monitoring: JsonObject) {
        scope.launch {
            try {
                val body = envelope(clientSecret, monitoring).toString()
                val request = Request.Builder()
                    .url(baseUrl.newBuilder().addPathSegments("v1/telemetry:upload").build())
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(request).await().use {
                    if (!it.isSuccessful) {
                        debugLogger?.logMessage(message = "Telemetry upload failed: HTTP ${it.code}")
                    }
                }
            } catch (e: Exception) {
                debugLogger?.logMessage(message = "Telemetry upload failed: ${e.message}")
            }
        }
    }

    companion object {
        private fun envelope(clientSecret: String, monitoring: JsonObject) = buildJsonObject {
            put("clientSecret", clientSecret)
            put("monitoring", monitoring)
        }

        // Bytes the upload body adds around the Monitoring JSON
        fun envelopeBytes(clientSecret: String): Int =
            envelope(clientSecret, JsonObject(emptyMap())).toString().toByteArray().size - "{}".length
    }
}
