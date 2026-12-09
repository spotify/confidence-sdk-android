@file:OptIn(ExperimentalTime::class)

package com.spotify.confidence.openfeature

import com.spotify.confidence.Confidence
import com.spotify.confidence.ConfidenceValue
import com.spotify.confidence.ResolveReason
import com.spotify.confidence.client.ResolvedFlag
import dev.openfeature.kotlin.sdk.Value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Returns a handle for inspecting this provider's local flag resolutions. */
fun ConfidenceFeatureProvider.debug(): ProviderDebug = ProviderDebug(this)

class ProviderDebug internal constructor(private val provider: ConfidenceFeatureProvider) {
    /** Reads local resolutions without evaluation or exposure. Reports inspection errors as a failed result. */
    suspend fun listFlags(): Result<FlagSnapshot> = try {
        Result.success(withContext(Dispatchers.IO) { readSnapshot() })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    private fun readSnapshot(): FlagSnapshot {
        val confidence = confidenceForDebug.invokeBridge(provider) as Confidence

        @Suppress("UNCHECKED_CAST")
        val resolutions =
            readFlagResolutionsForDebug.invokeBridge(confidence) as Pair<List<ResolvedFlag>, List<ResolvedFlag>>
        val (storedFlags, activeFlags) = resolutions
        val stored = storedFlags.toObservations()
        val active = activeFlags.toObservations()
        return FlagSnapshot((stored.keys + active.keys).associateWith { FlagSnapshotEntry(stored[it], active[it]) })
    }
}

class FlagSnapshot internal constructor(val flags: Map<String, FlagSnapshotEntry>)

class FlagSnapshotEntry internal constructor(val stored: FlagObservation?, val active: FlagObservation?) {
    val isActive: Boolean get() = active != null
}

class FlagObservation internal constructor(val value: Value?, val variant: String, val resolveReason: ResolveReason)

private val confidenceForDebug by lazy { ConfidenceFeatureProvider::class.java.debugMethod("confidenceForDebug") }
private val readFlagResolutionsForDebug by lazy { Confidence::class.java.debugMethod("readFlagResolutionsForDebug") }

private fun Class<*>.debugMethod(name: String): Method = try {
    getDeclaredMethod(name).apply { isAccessible = true }
} catch (e: NoSuchMethodException) {
    throw incompatibleBridge(e)
} catch (e: SecurityException) {
    throw incompatibleBridge(e)
}

private fun Method.invokeBridge(receiver: Any): Any = try {
    invoke(receiver)
} catch (e: InvocationTargetException) {
    throw e.targetException
} catch (e: IllegalAccessException) {
    throw incompatibleBridge(e)
}

private fun incompatibleBridge(cause: Exception) = IllegalStateException(
    "Cannot access the flag inspection bridge. Use matching Confidence SDK, provider, and provider debug versions.",
    cause
)

private fun List<ResolvedFlag>.toObservations(): Map<String, FlagObservation> = buildMap {
    for (flag in this@toObservations) {
        if (flag.flag !in this) {
            val value = flag.value.takeIf { it.isNotEmpty() }?.let { ConfidenceValue.Struct(it).toValue() }
            put(flag.flag, FlagObservation(value, flag.variant, flag.reason))
        }
    }
}

private fun ConfidenceValue.toValue(): Value = when (this) {
    is ConfidenceValue.Boolean -> Value.Boolean(boolean)
    is ConfidenceValue.Double -> Value.Double(double)
    is ConfidenceValue.Integer -> Value.Integer(integer)
    is ConfidenceValue.List -> Value.List(list.map { it.toValue() })
    ConfidenceValue.Null -> Value.Null
    is ConfidenceValue.String -> Value.String(string)
    is ConfidenceValue.Struct -> Value.Structure(map.mapValues { (_, value) -> value.toValue() })
    is ConfidenceValue.Timestamp -> Value.Instant(Instant.fromEpochMilliseconds(dateTime.time))
    is ConfidenceValue.Date -> error("A date-only flag value cannot be represented as an OpenFeature instant")
}
