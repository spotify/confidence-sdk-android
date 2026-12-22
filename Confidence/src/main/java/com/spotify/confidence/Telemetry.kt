package com.spotify.confidence

import com.spotify.confidence.client.Sdk
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class Telemetry(
    private val sdkId: String,
    @Volatile var library: Library,
    private val sdkVersion: String,
    private val maxBufferBytes: Int = DEFAULT_MAX_BUFFER_BYTES,
    // Bytes the uploader adds around the Monitoring JSON (see TelemetryUploader.envelopeBytes)
    uploadEnvelopeBytes: Int = 0
) {
    private val lock = Any()
    private val traces = ArrayDeque<Trace>()

    // Counts the whole uploaded body: envelope, Monitoring wrapper and traces. The library can
    // change at runtime, but every Library value has the same digit count, so this stays exact.
    private val emptyBodyBytes = uploadEnvelopeBytes + monitoringJson(emptyList()).toString().toByteArray().size
    private var bufferBytes = emptyBodyBytes

    // Receives the Monitoring JSON of each flushed batch. Null means telemetry is disabled.
    @Volatile var onFlush: ((JsonObject) -> Unit)? = null

    val sdk: Sdk = Sdk(sdkId, sdkVersion)

    fun trackEvaluation(reason: EvaluationReason, errorCode: EvaluationErrorCode) {
        add(EvaluationTrace(reason, errorCode))
    }

    fun trackResolveLatency(durationMs: Long, status: RequestStatus) {
        add(ResolveLatencyTrace(durationMs, status))
    }

    // Flushes before the trace that would cross the cap, so a batch overshoots by at most one trace.
    private fun add(trace: Trace) {
        val handler = onFlush ?: return
        // +1 for the separating comma in the uploaded array (one more than needed, so conservative)
        val size = trace.jsonSize + 1
        val batch = synchronized(lock) {
            val full = if (bufferBytes + size > maxBufferBytes) drainLocked() else null
            traces.addLast(trace)
            bufferBytes += size
            full
        }
        batch?.let(handler)
    }

    /**
     * Uploads buffered traces. Called after each resolve and apply, on [Confidence.flush] and on stop.
     * Evaluation traces recorded after the last of these wait for the next one and are lost if the
     * process dies first. The upload is fire-and-forget: stop does not wait for it.
     */
    fun flush() {
        val handler = onFlush ?: return
        snapshot()?.let(handler)
    }

    fun snapshot(): JsonObject? = synchronized(lock) { drainLocked() }

    private fun drainLocked(): JsonObject? {
        if (traces.isEmpty()) return null
        val drained = traces.map { it.toJson() }
        traces.clear()
        bufferBytes = emptyBodyBytes
        return monitoringJson(drained)
    }

    private fun monitoringJson(traces: List<JsonObject>): JsonObject =
        buildJsonObject {
            put(
                "libraryTraces",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("library", library.value)
                            put("libraryVersion", sdkVersion)
                            put("traces", JsonArray(traces))
                        }
                    )
                )
            )
            put("platform", JsonPrimitive(Platform.KOTLIN.value))
        }

    companion object {
        const val DEFAULT_MAX_BUFFER_BYTES = 256 * 1024
        fun mapEvaluationReason(
            reason: ResolveReason,
            errorCode: ConfidenceError.ErrorCode?
        ): Pair<EvaluationReason, EvaluationErrorCode> {
            if (errorCode != null) {
                return when (errorCode) {
                    ConfidenceError.ErrorCode.FLAG_NOT_FOUND ->
                        Pair(EvaluationReason.ERROR, EvaluationErrorCode.FLAG_NOT_FOUND)
                    ConfidenceError.ErrorCode.PARSE_ERROR ->
                        Pair(EvaluationReason.ERROR, EvaluationErrorCode.PARSE_ERROR)
                    ConfidenceError.ErrorCode.INVALID_CONTEXT ->
                        Pair(EvaluationReason.ERROR, EvaluationErrorCode.INVALID_CONTEXT)
                    ConfidenceError.ErrorCode.PROVIDER_NOT_READY ->
                        Pair(EvaluationReason.ERROR, EvaluationErrorCode.PROVIDER_NOT_READY)
                    else ->
                        Pair(EvaluationReason.ERROR, EvaluationErrorCode.GENERAL)
                }
            }
            return when (reason) {
                ResolveReason.RESOLVE_REASON_MATCH ->
                    Pair(EvaluationReason.TARGETING_MATCH, EvaluationErrorCode.UNSPECIFIED)
                ResolveReason.RESOLVE_REASON_NO_SEGMENT_MATCH ->
                    Pair(EvaluationReason.DEFAULT, EvaluationErrorCode.UNSPECIFIED)
                ResolveReason.RESOLVE_REASON_NO_TREATMENT_MATCH ->
                    Pair(EvaluationReason.DEFAULT, EvaluationErrorCode.UNSPECIFIED)
                ResolveReason.RESOLVE_REASON_STALE ->
                    Pair(EvaluationReason.STALE, EvaluationErrorCode.UNSPECIFIED)
                ResolveReason.RESOLVE_REASON_FLAG_ARCHIVED ->
                    Pair(EvaluationReason.DISABLED, EvaluationErrorCode.UNSPECIFIED)
                ResolveReason.RESOLVE_REASON_TARGETING_KEY_ERROR ->
                    Pair(EvaluationReason.ERROR, EvaluationErrorCode.TARGETING_KEY_MISSING)
                ResolveReason.ERROR ->
                    Pair(EvaluationReason.ERROR, EvaluationErrorCode.GENERAL)
                else ->
                    Pair(EvaluationReason.UNSPECIFIED, EvaluationErrorCode.UNSPECIFIED)
            }
        }
    }

    enum class Platform(val value: Int) {
        KOTLIN(2)
    }

    enum class Library(val value: Int) {
        CONFIDENCE(1),
        OPEN_FEATURE(2)
    }

    enum class TraceId(val value: Int) {
        RESOLVE_LATENCY(1),
        FLAG_EVALUATION(3)
    }

    enum class RequestStatus(val value: Int) {
        UNSPECIFIED(0),
        SUCCESS(1),
        ERROR(2),
        TIMEOUT(3),
        OFFLINE(5)
    }

    enum class EvaluationReason(val value: Int) {
        UNSPECIFIED(0),
        TARGETING_MATCH(1),
        DEFAULT(2),
        STALE(3),
        DISABLED(4),
        CACHED(5),
        STATIC(6),
        SPLIT(7),
        ERROR(8)
    }

    enum class EvaluationErrorCode(val value: Int) {
        UNSPECIFIED(0),
        PROVIDER_NOT_READY(1),
        FLAG_NOT_FOUND(2),
        PARSE_ERROR(3),
        TYPE_MISMATCH(4),
        TARGETING_KEY_MISSING(5),
        INVALID_CONTEXT(6),
        PROVIDER_FATAL(7),
        GENERAL(8)
    }

    private sealed interface Trace {
        // Exact byte length of toJson().toString(); every field is numeric, so no encoding is needed.
        val jsonSize: Int
        fun toJson(): JsonObject
    }

    private data class EvaluationTrace(
        val reason: EvaluationReason,
        val errorCode: EvaluationErrorCode
    ) : Trace {
        override val jsonSize: Int
            get() = EVALUATION_OVERHEAD + digits(reason.value.toLong()) + digits(errorCode.value.toLong())

        override fun toJson() = buildJsonObject {
            put("id", TraceId.FLAG_EVALUATION.value)
            put(
                "evaluationTrace",
                buildJsonObject {
                    put("reason", reason.value)
                    put("errorCode", errorCode.value)
                }
            )
        }
    }

    private data class ResolveLatencyTrace(
        val durationMs: Long,
        val status: RequestStatus
    ) : Trace {
        override val jsonSize: Int
            get() = RESOLVE_LATENCY_OVERHEAD + digits(durationMs) + digits(status.value.toLong())

        // uint64 is encoded as a string in proto3 JSON
        override fun toJson() = buildJsonObject {
            put("id", TraceId.RESOLVE_LATENCY.value)
            put(
                "requestTrace",
                buildJsonObject {
                    put("millisecondDuration", durationMs.toString())
                    put("status", status.value)
                }
            )
        }
    }
}

private val EVALUATION_OVERHEAD =
    """{"id":${Telemetry.TraceId.FLAG_EVALUATION.value},"evaluationTrace":{"reason":,"errorCode":}}""".length
private val RESOLVE_LATENCY_OVERHEAD =
    """{"id":${Telemetry.TraceId.RESOLVE_LATENCY.value},"requestTrace":{"millisecondDuration":"","status":}}""".length

private fun digits(value: Long): Int {
    var n = if (value < 0) 2 else 1
    var v = kotlin.math.abs(value)
    while (v >= 10) {
        v /= 10
        n++
    }
    return n
}
