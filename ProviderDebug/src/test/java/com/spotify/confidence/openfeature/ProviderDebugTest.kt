package com.spotify.confidence.openfeature

import android.content.Context
import com.spotify.confidence.Confidence
import com.spotify.confidence.ConfidenceFactory
import com.spotify.confidence.ConfidenceValue
import com.spotify.confidence.FlagResolution
import com.spotify.confidence.LoggingLevel
import com.spotify.confidence.ResolveReason
import com.spotify.confidence.client.ResolvedFlag
import dev.openfeature.kotlin.sdk.Value
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.util.Date

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderDebugTest {
    @get:Rule
    val directory = TemporaryFolder()

    @get:Rule
    val server = MockWebServer()

    private val flagsFile get() = File(directory.root, "confidence_flags_cache.json")
    private val metadataFile get() = File(directory.root, "confidence_flags_cache_metadata.json")
    private val applyFile get() = File(directory.root, "confidence_apply_cache.json")

    @Test
    fun `snapshot equality and hashing ignore flag and structure key order`() {
        fun snapshot(values: Map<String, Value>, reverse: Boolean): FlagSnapshot {
            val observation = FlagObservation(Value.Structure(values), false, "on", ResolveReason.RESOLVE_REASON_MATCH)
            val entries = listOf(
                "first" to FlagSnapshotEntry(observation, null),
                "second" to FlagSnapshotEntry(null, observation)
            )
            return FlagSnapshot((if (reverse) entries.reversed() else entries).toMap())
        }

        val a = snapshot(linkedMapOf("number" to Value.Integer(1), "enabled" to Value.Boolean(true)), reverse = false)
        val b = snapshot(linkedMapOf("enabled" to Value.Boolean(true), "number" to Value.Integer(1)), reverse = true)

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun `observation equality includes value presence and resolver metadata`() {
        val match = ResolveReason.RESOLVE_REASON_MATCH
        val observation = FlagObservation(null, false, "on", match)

        assertNotEquals(observation, FlagObservation(Value.Null, false, "on", match))
        assertNotEquals(observation, FlagObservation(null, true, "on", match))
        assertNotEquals(observation, FlagObservation(null, false, "off", match))
        assertNotEquals(observation, FlagObservation(null, false, "on", ResolveReason.RESOLVE_REASON_NO_SEGMENT_MATCH))
    }

    @Test
    fun `snapshot entry equality distinguishes stored and active observations`() {
        val observation = FlagObservation(Value.Boolean(true), false, "on", ResolveReason.RESOLVE_REASON_MATCH)

        assertNotEquals(FlagSnapshotEntry(observation, null), FlagSnapshotEntry(null, observation))
    }

    @Test
    fun `inspection lists stored flags without activating or recording exposure`() = runTest {
        val (confidence, provider) = createProvider(StandardTestDispatcher(testScheduler))
        try {
            store(flag("example-flag", ConfidenceValue.Integer(5)))
            metadataFile.writeText("""{"lastFetchedAtMillis":1234}""")
            val storedBytes = flagsFile.readBytes().toList()
            val metadataBytes = metadataFile.readBytes().toList()

            val debug = provider.debug()
            val entry = debug.listFlags().getOrThrow().flags.getValue("example-flag")
            assertNull(entry.active)
            assertFalse(entry.isActivated)
            assertEquals(Value.Structure(mapOf("value" to Value.Integer(5))), entry.stored?.value)
            assertNull(debug.listFlags().getOrThrow().flags.getValue("example-flag").active)

            confidence.activate()
            assertTrue(debug.listFlags().getOrThrow().flags.getValue("example-flag").isActivated)
            advanceUntilIdle()
            assertNull(withTimeoutOrNull(1) { provider.observe().first() })
            assertEquals(0, server.requestCount)
            assertFalse(applyFile.exists())
            assertEquals(storedBytes, flagsFile.readBytes().toList())
            assertEquals(metadataBytes, metadataFile.readBytes().toList())
        } finally {
            provider.shutdown()
        }
    }

    @Test
    fun `inspection merges stored and active observations without falling back`() = runTest {
        val (confidence, provider) = createProvider(StandardTestDispatcher(testScheduler))
        try {
            store(flag("removed", ConfidenceValue.Boolean(true)), flag("changed", ConfidenceValue.Integer(1)))
            confidence.activate()
            store(
                flag("new", null),
                flag(
                    "changed",
                    ConfidenceValue.List(listOf(ConfidenceValue.Double(2.0), ConfidenceValue.Null)),
                    variant = "pending",
                    reason = ResolveReason.RESOLVE_REASON_NO_SEGMENT_MATCH
                )
            )

            val flags = provider.debug().listFlags().getOrThrow().flags
            assertEquals(setOf("removed", "changed", "new"), flags.keys)
            assertNull(flags.getValue("removed").stored)
            assertTrue(flags.getValue("removed").isActivated)
            assertNull(flags.getValue("new").active)
            val new = checkNotNull(flags.getValue("new").stored)
            assertNull(new.value)
            assertFalse(new.isValueUnrepresentable)
            val changed = flags.getValue("changed")
            assertEquals("pending", changed.stored?.variant)
            assertEquals(ResolveReason.RESOLVE_REASON_NO_SEGMENT_MATCH, changed.stored?.resolveReason)
            assertEquals(
                Value.Structure(mapOf("value" to Value.List(listOf(Value.Double(2.0), Value.Null)))),
                changed.stored?.value
            )
            assertEquals("initial", changed.active?.variant)
            assertEquals(ResolveReason.RESOLVE_REASON_MATCH, changed.active?.resolveReason)
            assertEquals(Value.Structure(mapOf("value" to Value.Integer(1))), changed.active?.value)

            confidence.activate()
            val activated = provider.debug().listFlags().getOrThrow().flags
            assertTrue(activated.getValue("new").isActivated)
            assertNull(checkNotNull(activated.getValue("new").active).value)
            assertFalse("removed" in activated)
            assertTrue("removed" in flags)
        } finally {
            provider.shutdown()
        }
    }

    @Test
    fun `inspection reports corrupt storage without deleting it`() = runTest {
        val (_, provider) = createProvider(StandardTestDispatcher(testScheduler))
        try {
            assertTrue(provider.debug().listFlags().getOrThrow().flags.isEmpty())
            flagsFile.writeText("not JSON")
            metadataFile.writeText("""{"lastFetchedAtMillis":1234}""")

            val failure = provider.debug().listFlags().exceptionOrNull()
            assertTrue("Expected a decode failure, got $failure", failure is SerializationException)

            assertEquals("not JSON", flagsFile.readText())
            assertEquals("""{"lastFetchedAtMillis":1234}""", metadataFile.readText())
        } finally {
            provider.shutdown()
        }
    }

    @Test
    fun `an unrepresentable nested value does not discard other observations`() = runTest {
        val (confidence, provider) = createProvider(StandardTestDispatcher(testScheduler))
        try {
            store(
                flag("schedule", ConfidenceValue.List(listOf(ConfidenceValue.Date(Date(0)))), variant = "scheduled"),
                flag("welcome", ConfidenceValue.Boolean(true))
            )
            confidence.activate()
            store(flag("schedule", ConfidenceValue.Integer(2), variant = "pending"))

            val flags = provider.debug().listFlags().getOrThrow().flags

            val schedule = flags.getValue("schedule")
            assertTrue(schedule.isActivated)
            val active = checkNotNull(schedule.active)
            assertTrue(active.isValueUnrepresentable)
            assertNull(active.value)
            assertEquals("scheduled", active.variant)
            assertEquals(ResolveReason.RESOLVE_REASON_MATCH, active.resolveReason)
            val stored = checkNotNull(schedule.stored)
            assertFalse(stored.isValueUnrepresentable)
            assertEquals(Value.Structure(mapOf("value" to Value.Integer(2))), stored.value)
            val welcome = flags.getValue("welcome").active
            assertEquals(Value.Structure(mapOf("value" to Value.Boolean(true))), welcome?.value)
        } finally {
            provider.shutdown()
        }
    }

    private fun createProvider(dispatcher: CoroutineDispatcher): Pair<Confidence, ConfidenceFeatureProvider> {
        val context: Context = mock()
        whenever(context.filesDir).thenReturn(directory.root)
        whenever(context.getDir(any(), any())).thenReturn(directory.newFolder())
        val confidence = ConfidenceFactory.create(
            context = context,
            clientSecret = "debug-test",
            dispatcher = dispatcher,
            loggingLevel = LoggingLevel.NONE,
            visitorIdEnabled = false,
            resolveBaseUrl = server.url("/").toString()
        )
        return confidence to ConfidenceFeatureProvider.create(confidence)
    }

    private fun store(vararg flags: ResolvedFlag) {
        flagsFile.writeText(Json.encodeToString(FlagResolution(emptyMap(), flags.toList(), "test-token")))
    }

    private fun flag(
        name: String,
        value: ConfidenceValue?,
        variant: String = "initial",
        reason: ResolveReason = ResolveReason.RESOLVE_REASON_MATCH
    ) = ResolvedFlag(name, variant, value?.let { mapOf("value" to it) }.orEmpty(), reason, shouldApply = true)
}
