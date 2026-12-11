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
    private val disabled: Boolean = false,
    private val maxBufferBytes: Int = DEFAULT_MAX_BUFFER_BYTES
) {
    private val lock = Any()
    private val traces = ArrayDeque<Pair<JsonObject, Int>>()
    private var bufferBytes = 0

    // Receives the Monitoring JSON of each flushed batch. Without it, overflow drops the oldest traces.
    @Volatile var onFlush: ((JsonObject) -> Unit)? = null

    val sdk: Sdk = Sdk(sdkId, sdkVersion)

    fun trackEvaluation(reason: EvaluationReason, errorCode: EvaluationErrorCode) {
        add(
            buildJsonObject {
                put("id", TraceId.FLAG_EVALUATION.value)
                put(
                    "evaluationTrace",
                    buildJsonObject {
                        put("reason", reason.value)
                        put("errorCode", errorCode.value)
                    }
                )
            }
        )
    }

    fun trackResolveLatency(durationMs: Long, status: RequestStatus) {
        add(
            buildJsonObject {
                put("id", TraceId.RESOLVE_LATENCY.value)
                put(
                    "requestTrace",
                    buildJsonObject {
                        put("millisecondDuration", durationMs.toString())
                        put("status", status.value)
                    }
                )
            }
        )
    }

    // Flushes before the trace that would cross the cap, so a batch overshoots by at most one trace.
    private fun add(trace: JsonObject) {
        if (disabled) return
        // +1 for the separating comma in the uploaded array
        val size = trace.toString().toByteArray(Charsets.UTF_8).size + 1
        val flushHandler = onFlush
        var batch: JsonObject? = null
        synchronized(lock) {
            if (bufferBytes + size > maxBufferBytes && traces.isNotEmpty()) {
                if (flushHandler != null) {
                    batch = drainLocked()
                } else {
                    while (traces.isNotEmpty() && bufferBytes + size > maxBufferBytes) {
                        bufferBytes -= traces.removeFirst().second
                    }
                }
            }
            traces.addLast(trace to size)
            bufferBytes += size
        }
        batch?.let { flushHandler?.invoke(it) }
    }

    fun flush() {
        val handler = onFlush ?: return
        snapshot()?.let(handler)
    }

    fun snapshot(): JsonObject? = synchronized(lock) { drainLocked() }

    private fun drainLocked(): JsonObject? {
        if (traces.isEmpty()) return null
        val drained = traces.map { it.first }
        traces.clear()
        bufferBytes = 0
        return buildJsonObject {
            put(
                "libraryTraces",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("library", library.value)
                            put("libraryVersion", sdkVersion)
                            put("traces", JsonArray(drained))
                        }
                    )
                )
            )
            put("platform", JsonPrimitive(Platform.KOTLIN.value))
        }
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
}
