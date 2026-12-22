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

/**
 * Returns a handle for inspecting this provider's local flags. This extension is available only with the
 * optional `openfeature-provider-android-debug` artifact, which must match the provider version.
 */
fun ConfidenceFeatureProvider.debug(): ProviderDebug = ProviderDebug(this)

/**
 * A read-only inspection handle that retains the provider. Each call to [listFlags] takes a fresh snapshot
 * rather than reusing data captured when the handle was created.
 */
class ProviderDebug internal constructor(private val provider: ConfidenceFeatureProvider) {
    /**
     * Reads the persisted and activated flag resolutions on an I/O dispatcher. This does not fetch,
     * activate, evaluate, apply, or record exposure, and does not repair an unreadable cache.
     * An unrepresentable value is marked on its [FlagObservation] without failing the snapshot.
     *
     * @return A successful snapshot, including an empty one if neither source contains flags, or a failure
     * if inspection cannot complete. A failure is not treated as an empty snapshot.
     * @throws CancellationException If the calling coroutine is cancelled.
     */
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

/**
 * A detached view of locally available flags, not a complete catalog of configured flags.
 * Snapshots compare by their flag entries, regardless of map iteration order.
 *
 * @property flags The union of stored and activated flags, keyed by flag name rather than by value path.
 */
class FlagSnapshot internal constructor(val flags: Map<String, FlagSnapshotEntry>) {
    override fun equals(other: Any?): Boolean = other is FlagSnapshot && flags == other.flags

    override fun hashCode(): Int = flags.hashCode()
}

/**
 * Independent observations for one flag. A later fetch can change or remove the stored observation
 * without changing the active observation until the provider activates again.
 *
 * @property stored The observation in persistent storage, or `null` if the flag is absent there.
 * @property active The observation in the resolution currently used for evaluation, or `null` if absent.
 */
class FlagSnapshotEntry internal constructor(val stored: FlagObservation?, val active: FlagObservation?) {
    /** Whether the activated resolution contains the flag, even if it has no value. */
    val isActivated: Boolean get() = active != null

    override fun equals(other: Any?): Boolean = other is FlagSnapshotEntry &&
        stored == other.stored && active == other.active

    override fun hashCode(): Int = 31 * stored.hashCode() + active.hashCode()
}

/**
 * A flag in one local resolution, before evaluation or caller defaults are applied.
 *
 * @property value The raw OpenFeature value. The cache represents a missing value and an empty top-level
 * structure identically, so both are reported as Kotlin `null`. Explicit [Value.Null] inside a structure is preserved.
 * @property isValueUnrepresentable Whether this observation had a value that could not be converted.
 * In that case [value] is `null`, but the observation still reports its variant and resolve reason.
 * @property variant The variant identifier recorded in this resolution.
 * @property resolveReason The reason recorded in this resolution, not recomputed against the current context.
 */
class FlagObservation internal constructor(
    val value: Value?,
    val isValueUnrepresentable: Boolean,
    val variant: String,
    val resolveReason: ResolveReason
) {
    override fun equals(other: Any?): Boolean = other is FlagObservation &&
        value == other.value &&
        isValueUnrepresentable == other.isValueUnrepresentable &&
        variant == other.variant &&
        resolveReason == other.resolveReason

    override fun hashCode(): Int {
        var result = value.hashCode()
        result = 31 * result + isValueUnrepresentable.hashCode()
        result = 31 * result + variant.hashCode()
        return 31 * result + resolveReason.hashCode()
    }
}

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
            val observation = try {
                val value = flag.value.takeIf { it.isNotEmpty() }?.let { ConfidenceValue.Struct(it).toValue() }
                FlagObservation(value, isValueUnrepresentable = false, flag.variant, flag.reason)
            } catch (_: UnrepresentableFlagValueException) {
                FlagObservation(null, isValueUnrepresentable = true, flag.variant, flag.reason)
            }
            put(flag.flag, observation)
        }
    }
}

private class UnrepresentableFlagValueException : Exception()

private fun ConfidenceValue.toValue(): Value = when (this) {
    is ConfidenceValue.Boolean -> Value.Boolean(boolean)
    is ConfidenceValue.Double -> Value.Double(double)
    is ConfidenceValue.Integer -> Value.Integer(integer)
    is ConfidenceValue.List -> Value.List(list.map { it.toValue() })
    ConfidenceValue.Null -> Value.Null
    is ConfidenceValue.String -> Value.String(string)
    is ConfidenceValue.Struct -> Value.Structure(map.mapValues { (_, value) -> value.toValue() })
    is ConfidenceValue.Timestamp -> Value.Instant(Instant.fromEpochMilliseconds(dateTime.time))
    is ConfidenceValue.Date -> throw UnrepresentableFlagValueException()
}
