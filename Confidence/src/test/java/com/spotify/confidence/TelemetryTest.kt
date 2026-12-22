@file:OptIn(ExperimentalCoroutinesApi::class)

package com.spotify.confidence

import com.google.protobuf.util.JsonFormat
import com.spotify.confidence.client.AppliedFlag
import com.spotify.confidence.client.FlagApplierClientImpl
import com.spotify.telemetry.v1.Types.LibraryTraces
import com.spotify.telemetry.v1.Types.Monitoring
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.spotify.telemetry.v1.Types.LibraryTraces.Trace.EvaluationTrace.EvaluationErrorCode as ProtoErrorCode
import com.spotify.telemetry.v1.Types.LibraryTraces.Trace.EvaluationTrace.EvaluationReason as ProtoReason
import com.spotify.telemetry.v1.Types.LibraryTraces.Trace.RequestTrace.Status as ProtoStatus
import com.spotify.telemetry.v1.Types.Platform as ProtoPlatform

private fun decodeMonitoring(json: JsonObject?): Monitoring {
    requireNotNull(json) { "Expected non-null telemetry snapshot" }
    return Monitoring.newBuilder().also { JsonFormat.parser().merge(json.toString(), it) }.build()
}

private fun enabledTelemetry(library: Telemetry.Library = Telemetry.Library.CONFIDENCE) =
    Telemetry("test-sdk", library, "1.0.0").apply { onFlush = {} }

class TelemetryTest {

    // --- Reason mapping tests ---

    @Test
    fun testMapMatch() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_MATCH,
            null
        )
        assertEquals(Telemetry.EvaluationReason.TARGETING_MATCH, reason)
        assertEquals(Telemetry.EvaluationErrorCode.UNSPECIFIED, errorCode)
    }

    @Test
    fun testMapNoSegmentMatch() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_NO_SEGMENT_MATCH,
            null
        )
        assertEquals(Telemetry.EvaluationReason.DEFAULT, reason)
        assertEquals(Telemetry.EvaluationErrorCode.UNSPECIFIED, errorCode)
    }

    @Test
    fun testMapNoTreatmentMatch() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_NO_TREATMENT_MATCH,
            null
        )
        assertEquals(Telemetry.EvaluationReason.DEFAULT, reason)
        assertEquals(Telemetry.EvaluationErrorCode.UNSPECIFIED, errorCode)
    }

    @Test
    fun testMapStale() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_STALE,
            null
        )
        assertEquals(Telemetry.EvaluationReason.STALE, reason)
        assertEquals(Telemetry.EvaluationErrorCode.UNSPECIFIED, errorCode)
    }

    @Test
    fun testMapFlagArchived() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_FLAG_ARCHIVED,
            null
        )
        assertEquals(Telemetry.EvaluationReason.DISABLED, reason)
        assertEquals(Telemetry.EvaluationErrorCode.UNSPECIFIED, errorCode)
    }

    @Test
    fun testMapTargetingKeyError() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_TARGETING_KEY_ERROR,
            null
        )
        assertEquals(Telemetry.EvaluationReason.ERROR, reason)
        assertEquals(Telemetry.EvaluationErrorCode.TARGETING_KEY_MISSING, errorCode)
    }

    @Test
    fun testMapError() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.ERROR,
            null
        )
        assertEquals(Telemetry.EvaluationReason.ERROR, reason)
        assertEquals(Telemetry.EvaluationErrorCode.GENERAL, errorCode)
    }

    @Test
    fun testMapUnspecified() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_UNSPECIFIED,
            null
        )
        assertEquals(Telemetry.EvaluationReason.UNSPECIFIED, reason)
        assertEquals(Telemetry.EvaluationErrorCode.UNSPECIFIED, errorCode)
    }

    @Test
    fun testMapDefault() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.DEFAULT,
            null
        )
        assertEquals(Telemetry.EvaluationReason.UNSPECIFIED, reason)
        assertEquals(Telemetry.EvaluationErrorCode.UNSPECIFIED, errorCode)
    }

    // --- Error code mapping takes priority over reason ---

    @Test
    fun testMapErrorCodeFlagNotFound() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_MATCH,
            ConfidenceError.ErrorCode.FLAG_NOT_FOUND
        )
        assertEquals(Telemetry.EvaluationReason.ERROR, reason)
        assertEquals(Telemetry.EvaluationErrorCode.FLAG_NOT_FOUND, errorCode)
    }

    @Test
    fun testMapErrorCodeParseError() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_MATCH,
            ConfidenceError.ErrorCode.PARSE_ERROR
        )
        assertEquals(Telemetry.EvaluationReason.ERROR, reason)
        assertEquals(Telemetry.EvaluationErrorCode.PARSE_ERROR, errorCode)
    }

    @Test
    fun testMapErrorCodeInvalidContext() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_MATCH,
            ConfidenceError.ErrorCode.INVALID_CONTEXT
        )
        assertEquals(Telemetry.EvaluationReason.ERROR, reason)
        assertEquals(Telemetry.EvaluationErrorCode.INVALID_CONTEXT, errorCode)
    }

    @Test
    fun testMapErrorCodeProviderNotReady() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_MATCH,
            ConfidenceError.ErrorCode.PROVIDER_NOT_READY
        )
        assertEquals(Telemetry.EvaluationReason.ERROR, reason)
        assertEquals(Telemetry.EvaluationErrorCode.PROVIDER_NOT_READY, errorCode)
    }

    @Test
    fun testMapErrorCodeResolveStale() {
        val (reason, errorCode) = Telemetry.mapEvaluationReason(
            ResolveReason.RESOLVE_REASON_MATCH,
            ConfidenceError.ErrorCode.RESOLVE_STALE
        )
        assertEquals(Telemetry.EvaluationReason.ERROR, reason)
        assertEquals(Telemetry.EvaluationErrorCode.GENERAL, errorCode)
    }

    // --- Snapshot and clear ---

    @Test
    fun testEncodedHeaderValueReturnsNullWhenEmpty() {
        val telemetry = enabledTelemetry()
        assertNull(telemetry.snapshot())
    }

    @Test
    fun testSnapshotAndClear() {
        val telemetry = enabledTelemetry()
        telemetry.trackEvaluation(
            Telemetry.EvaluationReason.TARGETING_MATCH,
            Telemetry.EvaluationErrorCode.UNSPECIFIED
        )
        telemetry.trackResolveLatency(150, Telemetry.RequestStatus.SUCCESS)

        assertNotNull(telemetry.snapshot())
        assertNull(telemetry.snapshot())
    }

    // --- Protobuf round-trip: encode then parse with generated code ---

    @Test
    fun testEvaluationTraceRoundTrip() {
        val telemetry = enabledTelemetry()
        telemetry.trackEvaluation(
            Telemetry.EvaluationReason.TARGETING_MATCH,
            Telemetry.EvaluationErrorCode.UNSPECIFIED
        )

        val monitoring = decodeMonitoring(telemetry.snapshot())

        assertEquals(ProtoPlatform.PLATFORM_KOTLIN, monitoring.platform)
        assertEquals(1, monitoring.libraryTracesCount)

        val lib = monitoring.getLibraryTraces(0)
        assertEquals(LibraryTraces.Library.LIBRARY_CONFIDENCE, lib.library)
        assertEquals("1.0.0", lib.libraryVersion)
        assertEquals(1, lib.tracesCount)

        val trace = lib.getTraces(0)
        assertEquals(LibraryTraces.TraceId.TRACE_ID_FLAG_EVALUATION, trace.id)
        assertTrue(trace.hasEvaluationTrace())

        val eval = trace.evaluationTrace
        assertEquals(ProtoReason.EVALUATION_REASON_TARGETING_MATCH, eval.reason)
        assertEquals(ProtoErrorCode.EVALUATION_ERROR_CODE_UNSPECIFIED, eval.errorCode)
    }

    @Test
    fun testResolveLatencyRoundTrip() {
        val telemetry = Telemetry("test-sdk", Telemetry.Library.CONFIDENCE, "2.0.0").apply { onFlush = {} }
        telemetry.trackResolveLatency(142, Telemetry.RequestStatus.SUCCESS)

        val monitoring = decodeMonitoring(telemetry.snapshot())

        assertEquals(ProtoPlatform.PLATFORM_KOTLIN, monitoring.platform)

        val lib = monitoring.getLibraryTraces(0)
        assertEquals(LibraryTraces.Library.LIBRARY_CONFIDENCE, lib.library)
        assertEquals("2.0.0", lib.libraryVersion)

        val trace = lib.getTraces(0)
        assertEquals(LibraryTraces.TraceId.TRACE_ID_RESOLVE_LATENCY, trace.id)
        assertTrue(trace.hasRequestTrace())

        val req = trace.requestTrace
        assertEquals(142L, req.millisecondDuration)
        assertEquals(ProtoStatus.STATUS_SUCCESS, req.status)
    }

    @Test
    fun testOpenFeatureLibraryRoundTrip() {
        val telemetry = Telemetry("test-sdk", Telemetry.Library.OPEN_FEATURE, "3.0.0").apply { onFlush = {} }
        telemetry.trackEvaluation(
            Telemetry.EvaluationReason.ERROR,
            Telemetry.EvaluationErrorCode.FLAG_NOT_FOUND
        )

        val monitoring = decodeMonitoring(telemetry.snapshot())
        val lib = monitoring.getLibraryTraces(0)

        assertEquals(LibraryTraces.Library.LIBRARY_OPEN_FEATURE, lib.library)
        assertEquals("3.0.0", lib.libraryVersion)

        val eval = lib.getTraces(0).evaluationTrace
        assertEquals(ProtoReason.EVALUATION_REASON_ERROR, eval.reason)
        assertEquals(ProtoErrorCode.EVALUATION_ERROR_CODE_FLAG_NOT_FOUND, eval.errorCode)
    }

    @Test
    fun testMultipleTracesRoundTrip() {
        val telemetry = enabledTelemetry()
        telemetry.trackResolveLatency(100, Telemetry.RequestStatus.SUCCESS)
        telemetry.trackResolveLatency(500, Telemetry.RequestStatus.TIMEOUT)
        telemetry.trackEvaluation(
            Telemetry.EvaluationReason.TARGETING_MATCH,
            Telemetry.EvaluationErrorCode.UNSPECIFIED
        )
        telemetry.trackEvaluation(
            Telemetry.EvaluationReason.DISABLED,
            Telemetry.EvaluationErrorCode.UNSPECIFIED
        )

        val monitoring = decodeMonitoring(telemetry.snapshot())
        val traces = monitoring.getLibraryTraces(0).tracesList
        assertEquals(4, traces.size)

        // Resolve latency traces first
        assertEquals(LibraryTraces.TraceId.TRACE_ID_RESOLVE_LATENCY, traces[0].id)
        assertEquals(100L, traces[0].requestTrace.millisecondDuration)
        assertEquals(ProtoStatus.STATUS_SUCCESS, traces[0].requestTrace.status)

        assertEquals(LibraryTraces.TraceId.TRACE_ID_RESOLVE_LATENCY, traces[1].id)
        assertEquals(500L, traces[1].requestTrace.millisecondDuration)
        assertEquals(ProtoStatus.STATUS_TIMEOUT, traces[1].requestTrace.status)

        // Then evaluation traces
        assertEquals(LibraryTraces.TraceId.TRACE_ID_FLAG_EVALUATION, traces[2].id)
        assertEquals(ProtoReason.EVALUATION_REASON_TARGETING_MATCH, traces[2].evaluationTrace.reason)

        assertEquals(LibraryTraces.TraceId.TRACE_ID_FLAG_EVALUATION, traces[3].id)
        assertEquals(ProtoReason.EVALUATION_REASON_DISABLED, traces[3].evaluationTrace.reason)
    }

    @Test
    fun testResolveLatencyErrorStatus() {
        val telemetry = enabledTelemetry()
        telemetry.trackResolveLatency(250, Telemetry.RequestStatus.ERROR)

        val monitoring = decodeMonitoring(telemetry.snapshot())
        val req = monitoring.getLibraryTraces(0).getTraces(0).requestTrace
        assertEquals(250L, req.millisecondDuration)
        assertEquals(ProtoStatus.STATUS_ERROR, req.status)
    }

    @Test
    fun testAllEvaluationReasonsEncodeCorrectly() {
        data class Case(
            val reason: Telemetry.EvaluationReason,
            val errorCode: Telemetry.EvaluationErrorCode,
            val expectedReason: ProtoReason,
            val expectedErrorCode: ProtoErrorCode
        )

        val cases = listOf(
            Case(
                Telemetry.EvaluationReason.UNSPECIFIED,
                Telemetry.EvaluationErrorCode.UNSPECIFIED,
                ProtoReason.EVALUATION_REASON_UNSPECIFIED,
                ProtoErrorCode.EVALUATION_ERROR_CODE_UNSPECIFIED
            ),
            Case(
                Telemetry.EvaluationReason.TARGETING_MATCH,
                Telemetry.EvaluationErrorCode.UNSPECIFIED,
                ProtoReason.EVALUATION_REASON_TARGETING_MATCH,
                ProtoErrorCode.EVALUATION_ERROR_CODE_UNSPECIFIED
            ),
            Case(
                Telemetry.EvaluationReason.DEFAULT,
                Telemetry.EvaluationErrorCode.UNSPECIFIED,
                ProtoReason.EVALUATION_REASON_DEFAULT,
                ProtoErrorCode.EVALUATION_ERROR_CODE_UNSPECIFIED
            ),
            Case(
                Telemetry.EvaluationReason.STALE,
                Telemetry.EvaluationErrorCode.UNSPECIFIED,
                ProtoReason.EVALUATION_REASON_STALE,
                ProtoErrorCode.EVALUATION_ERROR_CODE_UNSPECIFIED
            ),
            Case(
                Telemetry.EvaluationReason.DISABLED,
                Telemetry.EvaluationErrorCode.UNSPECIFIED,
                ProtoReason.EVALUATION_REASON_DISABLED,
                ProtoErrorCode.EVALUATION_ERROR_CODE_UNSPECIFIED
            ),
            Case(
                Telemetry.EvaluationReason.CACHED,
                Telemetry.EvaluationErrorCode.UNSPECIFIED,
                ProtoReason.EVALUATION_REASON_CACHED,
                ProtoErrorCode.EVALUATION_ERROR_CODE_UNSPECIFIED
            ),
            Case(
                Telemetry.EvaluationReason.STATIC,
                Telemetry.EvaluationErrorCode.UNSPECIFIED,
                ProtoReason.EVALUATION_REASON_STATIC,
                ProtoErrorCode.EVALUATION_ERROR_CODE_UNSPECIFIED
            ),
            Case(
                Telemetry.EvaluationReason.SPLIT,
                Telemetry.EvaluationErrorCode.UNSPECIFIED,
                ProtoReason.EVALUATION_REASON_SPLIT,
                ProtoErrorCode.EVALUATION_ERROR_CODE_UNSPECIFIED
            ),
            Case(
                Telemetry.EvaluationReason.ERROR,
                Telemetry.EvaluationErrorCode.GENERAL,
                ProtoReason.EVALUATION_REASON_ERROR,
                ProtoErrorCode.EVALUATION_ERROR_CODE_GENERAL
            ),
            Case(
                Telemetry.EvaluationReason.ERROR,
                Telemetry.EvaluationErrorCode.PROVIDER_NOT_READY,
                ProtoReason.EVALUATION_REASON_ERROR,
                ProtoErrorCode.EVALUATION_ERROR_CODE_PROVIDER_NOT_READY
            ),
            Case(
                Telemetry.EvaluationReason.ERROR,
                Telemetry.EvaluationErrorCode.FLAG_NOT_FOUND,
                ProtoReason.EVALUATION_REASON_ERROR,
                ProtoErrorCode.EVALUATION_ERROR_CODE_FLAG_NOT_FOUND
            ),
            Case(
                Telemetry.EvaluationReason.ERROR,
                Telemetry.EvaluationErrorCode.PARSE_ERROR,
                ProtoReason.EVALUATION_REASON_ERROR,
                ProtoErrorCode.EVALUATION_ERROR_CODE_PARSE_ERROR
            ),
            Case(
                Telemetry.EvaluationReason.ERROR,
                Telemetry.EvaluationErrorCode.INVALID_CONTEXT,
                ProtoReason.EVALUATION_REASON_ERROR,
                ProtoErrorCode.EVALUATION_ERROR_CODE_INVALID_CONTEXT
            ),
            Case(
                Telemetry.EvaluationReason.ERROR,
                Telemetry.EvaluationErrorCode.TARGETING_KEY_MISSING,
                ProtoReason.EVALUATION_REASON_ERROR,
                ProtoErrorCode.EVALUATION_ERROR_CODE_TARGETING_KEY_MISSING
            ),
            Case(
                Telemetry.EvaluationReason.ERROR,
                Telemetry.EvaluationErrorCode.TYPE_MISMATCH,
                ProtoReason.EVALUATION_REASON_ERROR,
                ProtoErrorCode.EVALUATION_ERROR_CODE_TYPE_MISMATCH
            ),
            Case(
                Telemetry.EvaluationReason.ERROR,
                Telemetry.EvaluationErrorCode.PROVIDER_FATAL,
                ProtoReason.EVALUATION_REASON_ERROR,
                ProtoErrorCode.EVALUATION_ERROR_CODE_PROVIDER_FATAL
            )
        )

        for (case in cases) {
            val telemetry = enabledTelemetry()
            telemetry.trackEvaluation(case.reason, case.errorCode)

            val monitoring = decodeMonitoring(telemetry.snapshot())
            val eval = monitoring.getLibraryTraces(0).getTraces(0).evaluationTrace

            assertEquals("reason for ${case.reason}", case.expectedReason, eval.reason)
            assertEquals("errorCode for ${case.errorCode}", case.expectedErrorCode, eval.errorCode)
        }
    }

    // --- Library attribution ---

    @Test
    fun testDefaultLibraryIsConfidence() {
        assertEquals(
            Telemetry.Library.CONFIDENCE,
            Telemetry("x", Telemetry.Library.CONFIDENCE, "x").library
        )
    }

    @Test
    fun testLibraryCanBeChangedToOpenFeature() {
        val telemetry = Telemetry("x", Telemetry.Library.CONFIDENCE, "x")
        telemetry.library = Telemetry.Library.OPEN_FEATURE
        assertEquals(Telemetry.Library.OPEN_FEATURE, telemetry.library)
    }

    @Test
    fun testSetTelemetryLibraryOpenFeatureViaReflection() {
        val confidence = Confidence(
            clientSecret = "",
            dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            eventSenderEngine = mock(),
            diskStorage = mock(),
            flagResolver = mock(),
            flagApplierClient = mock(),
            debugLogger = null
        )

        assertEquals(Telemetry.Library.CONFIDENCE, confidence.telemetry.library)
        confidence.telemetry.onFlush = {}

        val method = confidence.javaClass.getDeclaredMethod("setTelemetryLibraryOpenFeature")
        method.isAccessible = true
        method.invoke(confidence)

        assertEquals(Telemetry.Library.OPEN_FEATURE, confidence.telemetry.library)

        confidence.telemetry.trackEvaluation(
            Telemetry.EvaluationReason.DEFAULT,
            Telemetry.EvaluationErrorCode.UNSPECIFIED
        )
        val monitoring = decodeMonitoring(confidence.telemetry.snapshot()!!)
        assertEquals(
            LibraryTraces.Library.LIBRARY_OPEN_FEATURE,
            monitoring.getLibraryTraces(0).library
        )
    }

    @Test
    fun testWithContextSharesTelemetryInstance() {
        val confidence = Confidence(
            clientSecret = "",
            dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            eventSenderEngine = mock(),
            diskStorage = mock { on { read() } doReturn FlagResolution.EMPTY },
            flagResolver = mock(),
            flagApplierClient = mock(),
            debugLogger = null
        )

        val child = confidence.withContext(
            mapOf("key" to ConfidenceValue.String("value"))
        ) as Confidence

        // Should be the exact same instance
        assertTrue(
            "withContext should share telemetry instance",
            confidence.telemetry === child.telemetry
        )
    }

    // --- SDK property ---

    @Test
    fun testSdkProperty() {
        val sdk = Telemetry("my-sdk-id", Telemetry.Library.CONFIDENCE, "2.0.0").sdk
        assertEquals("my-sdk-id", sdk.id)
        assertEquals("2.0.0", sdk.version)
    }

    // --- Thread safety ---

    @Test
    fun testConcurrentWrites() {
        val telemetry = enabledTelemetry()
        val threadCount = 10
        val iterationsPerThread = 100
        val executor = Executors.newFixedThreadPool(threadCount)
        val latch = CountDownLatch(threadCount)

        for (i in 0 until threadCount) {
            executor.submit {
                try {
                    for (j in 0 until iterationsPerThread) {
                        telemetry.trackEvaluation(
                            Telemetry.EvaluationReason.TARGETING_MATCH,
                            Telemetry.EvaluationErrorCode.UNSPECIFIED
                        )
                        telemetry.trackResolveLatency(50, Telemetry.RequestStatus.SUCCESS)
                    }
                } finally {
                    latch.countDown()
                }
            }
        }

        latch.await()
        executor.shutdown()

        val monitoring = decodeMonitoring(telemetry.snapshot())
        val traces = monitoring.getLibraryTraces(0).tracesList
        assertEquals(2000, traces.size)

        assertNull(telemetry.snapshot())
    }

    @Test
    fun testCapCountsWholeUploadBodyAndFlushesBeforeCrossing() {
        val envelope = TelemetryUploader.envelopeBytes("secret")
        fun twoTraceBodyBytes(track: (Telemetry) -> Unit): Int {
            val probe = enabledTelemetry()
            repeat(2) { track(probe) }
            // +1: the counter reserves a comma per trace, one more than the array needs
            return envelope + probe.snapshot()!!.toString().toByteArray().size + 1
        }
        val shapes = listOf<(Telemetry) -> Unit>(
            { it.trackResolveLatency(1234567890123, Telemetry.RequestStatus.OFFLINE) },
            { it.trackEvaluation(Telemetry.EvaluationReason.ERROR, Telemetry.EvaluationErrorCode.GENERAL) }
        )
        for (track in shapes) {
            // Two traces fill the cap exactly; the third flushes them before being buffered.
            val telemetry = Telemetry(
                "test-sdk",
                Telemetry.Library.CONFIDENCE,
                "1.0.0",
                maxBufferBytes = twoTraceBodyBytes(track),
                uploadEnvelopeBytes = envelope
            )
            val batches = mutableListOf<JsonObject>()
            telemetry.onFlush = { batches.add(it) }
            repeat(2) { track(telemetry) }
            assertEquals(0, batches.size)
            track(telemetry)
            assertEquals(2, decodeMonitoring(batches.single()).getLibraryTraces(0).tracesCount)
            assertEquals(1, decodeMonitoring(telemetry.snapshot()).getLibraryTraces(0).tracesCount)
        }
    }

    @Test
    fun testNoFlushHandlerSkipsCollection() {
        val telemetry = Telemetry("test-sdk", Telemetry.Library.CONFIDENCE, "1.0.0")
        telemetry.trackResolveLatency(1, Telemetry.RequestStatus.SUCCESS)
        assertNull(telemetry.snapshot())
    }

    @Test
    fun testConcurrentWritesAndReads() {
        val telemetry = enabledTelemetry()
        val threadCount = 5
        val iterationsPerThread = 50
        val executor = Executors.newFixedThreadPool(threadCount * 2)
        val latch = CountDownLatch(threadCount * 2)

        for (i in 0 until threadCount) {
            executor.submit {
                try {
                    for (j in 0 until iterationsPerThread) {
                        telemetry.trackEvaluation(
                            Telemetry.EvaluationReason.DEFAULT,
                            Telemetry.EvaluationErrorCode.UNSPECIFIED
                        )
                    }
                } finally {
                    latch.countDown()
                }
            }
        }

        for (i in 0 until threadCount) {
            executor.submit {
                try {
                    for (j in 0 until iterationsPerThread) {
                        telemetry.snapshot()
                    }
                } finally {
                    latch.countDown()
                }
            }
        }

        latch.await()
        executor.shutdown()
    }

    // --- Upload ---

    @Test
    fun testUploaderPostsMonitoringJson() = runTest {
        val mockWebServer = MockWebServer()
        mockWebServer.start()
        try {
            mockWebServer.enqueue(MockResponse().setResponseCode(200))
            val telemetry = enabledTelemetry()
            val uploader = TelemetryUploader(
                clientSecret = "secret",
                httpClient = OkHttpClient(),
                baseUrl = mockWebServer.url("/"),
                scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
                debugLogger = null
            )
            telemetry.onFlush = uploader::upload
            telemetry.trackResolveLatency(42, Telemetry.RequestStatus.SUCCESS)
            telemetry.flush()

            val recorded = mockWebServer.takeRequest()
            assertEquals("/v1/telemetry:upload", recorded.path)
            assertNull(recorded.getHeader("X-CONFIDENCE-TELEMETRY"))
            val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
            assertEquals("secret", body["clientSecret"]!!.jsonPrimitive.content)
            assertEquals(
                TelemetryUploader.envelopeBytes("secret") + body["monitoring"].toString().toByteArray().size,
                recorded.bodySize.toInt()
            )
            val monitoring = decodeMonitoring(body["monitoring"]!!.jsonObject)
            val trace = monitoring.getLibraryTraces(0).getTraces(0)
            assertEquals(42L, trace.requestTrace.millisecondDuration)
        } finally {
            mockWebServer.shutdown()
        }
    }

    @Test
    fun testApplyFlushesTelemetry() = runTest {
        val mockWebServer = MockWebServer()
        mockWebServer.start()
        try {
            mockWebServer.enqueue(MockResponse().setResponseCode(200))
            val telemetry = enabledTelemetry()
            val batches = mutableListOf<JsonObject>()
            telemetry.onFlush = { batches.add(it) }
            telemetry.trackResolveLatency(1, Telemetry.RequestStatus.SUCCESS)

            FlagApplierClientImpl(
                clientSecret = "secret",
                telemetry = telemetry,
                region = ConfidenceRegion.EUROPE,
                dispatcher = UnconfinedTestDispatcher(testScheduler),
                resolveBaseUrl = mockWebServer.url("")
            ).apply(listOf(AppliedFlag("flag", java.util.Date())), "token")

            assertEquals(1, batches.size)
        } finally {
            mockWebServer.shutdown()
        }
    }

    @Test
    fun testConfidenceFlushFlushesTelemetry() {
        val confidence = Confidence(
            clientSecret = "",
            dispatcher = Dispatchers.Unconfined,
            eventSenderEngine = mock(),
            diskStorage = mock(),
            flagResolver = mock(),
            flagApplierClient = mock(),
            debugLogger = null
        )
        val batches = mutableListOf<JsonObject>()
        confidence.telemetry.onFlush = { batches.add(it) }
        confidence.telemetry.trackResolveLatency(1, Telemetry.RequestStatus.SUCCESS)

        confidence.flush()

        assertEquals(1, batches.size)
    }

    @Test
    fun testUploadHttpErrorIsLogged() {
        val mockWebServer = MockWebServer()
        mockWebServer.start()
        try {
            mockWebServer.enqueue(MockResponse().setResponseCode(500))
            val logger: DebugLogger = mock()
            TelemetryUploader(
                clientSecret = "secret",
                httpClient = OkHttpClient(),
                baseUrl = mockWebServer.url("/"),
                scope = CoroutineScope(Dispatchers.Unconfined),
                debugLogger = logger
            ).upload(JsonObject(emptyMap()))

            verify(logger, timeout(5000)).logMessage(eq("Telemetry upload failed: HTTP 500"), any(), anyOrNull())
        } finally {
            mockWebServer.shutdown()
        }
    }

    @Test
    fun testUploadDoesNotBlockTheDispatcherThread() {
        val mockWebServer = MockWebServer()
        mockWebServer.start()
        try {
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setHeadersDelay(2, TimeUnit.SECONDS))
            val uploader = TelemetryUploader(
                clientSecret = "secret",
                httpClient = OkHttpClient(),
                baseUrl = mockWebServer.url("/"),
                // Unconfined runs the coroutine on the caller's thread until its first suspension
                scope = CoroutineScope(Dispatchers.Unconfined),
                debugLogger = null
            )

            val start = System.nanoTime()
            uploader.upload(JsonObject(emptyMap()))
            val elapsedMs = (System.nanoTime() - start) / 1_000_000

            assertTrue("upload() blocked the caller for ${elapsedMs}ms", elapsedMs < 1000)
        } finally {
            mockWebServer.shutdown()
        }
    }

    @Test
    fun testUploadFailureIsSwallowed() {
        val uploader = TelemetryUploader(
            clientSecret = "secret",
            httpClient = OkHttpClient(),
            baseUrl = "http://127.0.0.1:1/".toHttpUrl(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            debugLogger = null
        )
        uploader.upload(JsonObject(emptyMap()))
    }
}
