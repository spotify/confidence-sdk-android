package com.spotify.confidence

import android.content.Context
import com.spotify.confidence.ConfidenceError.HttpError
import com.spotify.confidence.ConfidenceError.ParseError
import com.spotify.confidence.apply.FlagApplierWithRetries
import com.spotify.confidence.cache.DiskStorage
import com.spotify.confidence.cache.FileDiskStorage
import com.spotify.confidence.cache.ResolveStorageMetadataStorage
import com.spotify.confidence.cache.getResolveStorageMetadata
import com.spotify.confidence.client.FlagApplierClient
import com.spotify.confidence.client.FlagApplierClientImpl
import com.spotify.confidence.client.ResolvedFlag
import com.spotify.confidence.client.SdkMetadata
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

internal const val SDK_ID = "SDK_ID_KOTLIN_CONFIDENCE"
internal const val SDK_VERSION = "0.6.0" // x-release-please-version

class Confidence internal constructor(
    private val clientSecret: String,
    private val dispatcher: CoroutineDispatcher,
    private val eventSenderEngine: EventSenderEngine,
    private val diskStorage: DiskStorage,
    private val flagResolver: FlagResolver,
    private val cache: ProviderCache = InMemoryCache(),
    initialContext: Map<String, ConfidenceValue> = mapOf(),
    private val flagApplierClient: FlagApplierClient,
    private val parent: ConfidenceContextProvider? = null,
    private val region: ConfidenceRegion = ConfidenceRegion.GLOBAL,
    private val debugLogger: DebugLogger?,
    internal val telemetry: Telemetry = Telemetry(SDK_ID, Telemetry.Library.CONFIDENCE, SDK_VERSION),
    private val reconciliationTimeoutMillis: Long = 10000
) : Contextual, EventSender {
    private val removedKeys = mutableListOf<String>()
    private val contextMap = MutableStateFlow(initialContext)
    private var currentFetchJob: Job? = null

    private val coroutineScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val producers: MutableList<Producer> = mutableListOf()

    private val flagApplier = FlagApplierWithRetries(
        client = flagApplierClient,
        dispatcher = dispatcher,
        diskStorage = diskStorage
    )

    private suspend fun resolve(
        flags: List<String>,
        resolveContext: Map<String, ConfidenceValue>
    ): Result<FlagResolution> {
        debugLogger?.let {
            debugLogger.logFlag("Resolve", "$resolveContext")
        }
        return flagResolver.resolve(flags, resolveContext).also {
            debugLogger?.logFlag("Resolve Completed", "$resolveContext")
        }
    }

    suspend fun awaitReconciliation(timeoutMillis: Long = reconciliationTimeoutMillis) {
        if (timeoutMillis <= 0) error("timeoutMillis need to be larger than 0")
        debugLogger?.logMessage("reconciliation started")
        yield() // will make sure that we respect other coroutine scopes triggered before this
        withSafeTimeout(timeoutMillis) {
            currentFetchJob?.join()
            activate()
        }
        debugLogger?.logMessage("reconciliation completed")
    }

    private suspend fun withSafeTimeout(timeout: Long, block: suspend () -> Unit) {
        try {
            withTimeout(timeout) {
                block()
            }
        } catch (e: TimeoutCancellationException) {
            debugLogger?.logMessage("timed out after $timeout")
        }
    }

    /**
     * Apply a flag
     * @param flagName name of the flag.
     * @param resolveToken resolve token.
     */
    fun apply(flagName: String, resolveToken: String) {
        flagApplier.apply(flagName, resolveToken)
        debugLogger?.logFlag("Apply", flagName)
    }

    /**
     * @return flag value for a specific flag.
     * @param key expects dot-notation to retrieve a specific entry in the flag's value, e.g. "flagname.myentry"
     * @param default  returned in case of errors or in case of the variant's rule indicating to use the default value.
     */
    fun <T> getValue(key: String, default: T) = getFlag(key, default).value

    /**
     * @return evaluation data for a specific flag. Evaluation data includes the variant's name and reason/error information.
     * @param key expects dot-notation to retrieve a specific entry in the flag's value, e.g. "flagname.myentry"
     * @param default returned in case of errors or in case of the variant's rule indicating to use the default value.
     */
    fun <T> getFlag(
        key: String,
        default: T
    ): Evaluation<T> {
        val evaluationContext = getContext()
        val eval = cache.get().getEvaluation(
            key,
            default,
            evaluationContext
        ) { flagName, resolveToken, shouldApply ->
            // this lambda will be invoked inside the evaluation process
            // and only if the resolve reason is not targeting key error.
            if (shouldApply) {
                apply(flagName, resolveToken)
            }
        }
        val (telemetryReason, telemetryErrorCode) = Telemetry.mapEvaluationReason(
            eval.reason,
            eval.errorCode
        )
        telemetry.trackEvaluation(telemetryReason, telemetryErrorCode)

        // we are using a custom serializer so that the Json is serialized correctly in the logs
        val contextJson = Json.encodeToJsonElement(
            MapSerializer(String.serializer(), NetworkConfidenceValueSerializer),
            evaluationContext
        )
        val flag = key.splitToSequence(".").first()
        debugLogger?.logResolve(flag, contextJson)
        return eval
    }

    @Synchronized
    override fun putContext(key: String, value: ConfidenceValue) {
        updateContext(mapOf(key to value), emptyList(), "PutContext")
        triggerNewFlagFetch()
    }

    @Synchronized
    override fun putContext(context: Map<String, ConfidenceValue>) {
        updateContext(context, emptyList(), "PutContext")
        triggerNewFlagFetch()
    }

    /**
     * Adds/override entry to local context data only.
     * Warning: Does not trigger a new flag fetch after the context change.
     * @param context context to add.
     */
    @Synchronized
    fun putContextLocal(context: Map<String, ConfidenceValue>) {
        updateContext(context, emptyList(), "putContextLocal")
        // No triggering of new flag fetch
    }

    /**
     * Check if cache is empty
     */
    fun isStorageEmpty(): Boolean = diskStorage.read() == FlagResolution.EMPTY

    /**
     * Returns the status of the cached flag resolution according to [check].
     */
    fun getStorageStatus(check: ResolveStorageCheck): ResolveStorageStatus =
        check.check(diskStorage.getResolveStorageMetadata())

    /**
     * Mutate context by adding an entry and removing another
     * @param context context to add.
     * @param removedKeys key to remove from context.
     */
    @Synchronized
    fun putContext(context: Map<String, ConfidenceValue>, removedKeys: List<String>) {
        updateContext(context, removedKeys, "PutContext")
        triggerNewFlagFetch()
    }

    @Synchronized
    private fun updateContext(
        context: Map<String, ConfidenceValue>,
        removedKeys: Collection<String>,
        logAction: String
    ) {
        val map = contextMap.value.toMutableMap()
        map += context
        for (key in removedKeys) {
            map.remove(key)
        }
        this.removedKeys.addAll(removedKeys)
        contextMap.value = map
        debugLogger?.logContext(logAction, contextMap.value)
    }

    /**
     * Mutates context, waits for flags to be fetched for the updated context, and activates them.
     *
     * Returns [Result.Failure] when reconciliation fails or times out. Any previously activated cached
     * flags remain available for stale evaluation.
     */
    suspend fun putContextAndWait(
        context: Map<String, ConfidenceValue>,
        removedKeys: List<String> = emptyList(),
        timeoutMillis: Long = reconciliationTimeoutMillis
    ): Result<Unit> = updateContextAndWait(context, removedKeys, "PutContext", timeoutMillis)

    /**
     * Removes context keys, waits for flags to be fetched for the updated context, and activates them.
     *
     * Returns [Result.Failure] when reconciliation fails or times out. Any previously activated cached
     * flags remain available for stale evaluation.
     */
    suspend fun removeContextAndWait(
        keys: Collection<String>,
        timeoutMillis: Long = reconciliationTimeoutMillis
    ): Result<Unit> = updateContextAndWait(emptyMap(), keys, "RemoveContext", timeoutMillis)

    private suspend fun updateContextAndWait(
        context: Map<String, ConfidenceValue>,
        removedKeys: Collection<String>,
        logAction: String,
        timeoutMillis: Long
    ): Result<Unit> = kotlinx.coroutines.withContext(dispatcher) {
        if (timeoutMillis <= 0) error("timeoutMillis need to be larger than 0")
        currentFetchJob?.cancel().also {
            currentFetchJob = null
        }
        updateContext(context, removedKeys, logAction)
        val fetchResult = try {
            withTimeout(timeoutMillis) {
                fetchAndStore(failOnStaleResponse = true)
            }
        } catch (e: TimeoutCancellationException) {
            debugLogger?.logMessage("timed out after $timeoutMillis")
            Result.Failure(e)
        }
        try {
            activate()
            fetchResult
        } catch (e: Exception) {
            when (fetchResult) {
                is Result.Success -> Result.Failure(e)
                is Result.Failure -> fetchResult
            }
        }
    }

    private fun triggerNewFlagFetch() {
        currentFetchJob?.cancel().also {
            currentFetchJob = null
        }
        coroutineScope.launch {
            fetchAndActivate()
        }
    }

    @Synchronized
    override fun removeContext(key: String) {
        removeContext(listOf(key))
    }

    @Synchronized
    override fun removeContext(keys: Collection<String>) {
        updateContext(emptyMap(), keys, "RemoveContext")
        triggerNewFlagFetch()
    }

    override fun getContext(): Map<String, ConfidenceValue> =
        this.parent?.let {
            it.getContext().filterKeys { key -> !removedKeys.contains(key) } + contextMap.value
        } ?: contextMap.value

    @Suppress("unused")
    private fun setTelemetryLibraryOpenFeature() {
        telemetry.library = Telemetry.Library.OPEN_FEATURE
    }

    override fun withContext(context: Map<String, ConfidenceValue>): EventSender = Confidence(
        clientSecret = clientSecret,
        dispatcher = dispatcher,
        eventSenderEngine = eventSenderEngine,
        diskStorage = diskStorage,
        flagResolver = flagResolver,
        cache = cache,
        initialContext = mapOf(),
        flagApplierClient = flagApplierClient,
        parent = this,
        region = region,
        debugLogger = debugLogger,
        telemetry = telemetry,
        reconciliationTimeoutMillis = reconciliationTimeoutMillis
    ).also {
        it.putContext(context)
    }

    override fun track(
        eventName: String,
        data: ConfidenceFieldsType
    ) {
        track(eventName, data, getContext())
    }

    fun track(
        eventName: String,
        data: ConfidenceFieldsType,
        eventContext: Map<String, ConfidenceValue>
    ) {
        eventSenderEngine.emit(eventName, data, eventContext)
    }

    override fun flush() {
        eventSenderEngine.flush()
        telemetry.flush()
    }

    private val networkExceptionHandler by lazy {
        CoroutineExceptionHandler { _, throwable ->
            debugLogger?.logMessage("Network error", isWarning = true, throwable = throwable)
            // network failed, provider is ready but with default/cache values
        }
    }

    private suspend fun fetchAndStore(failOnStaleResponse: Boolean = false): Result<Unit> {
        try {
            // Empty/not-modified responses do not carry their context, so retain the context used for the request.
            val resolveContext = getContext().snapshot()
            return when (val resolveResponse = resolve(listOf(), resolveContext)) {
                is Result.Success -> {
                    val staleResponse = resolveResponse.data != FlagResolution.EMPTY &&
                        resolveResponse.data.context != getContext()
                    when {
                        resolveResponse.data == FlagResolution.EMPTY -> {
                            if (resolveContext == getContext()) {
                                markStorageFetched()
                            }
                            Result.Success(Unit)
                        }
                        staleResponse -> {
                            val message = "Discarding stale resolve response: " +
                                "context changed during in-flight request"
                            debugLogger?.logMessage(message, isWarning = true)
                            if (failOnStaleResponse) {
                                Result.Failure(IllegalStateException(message))
                            } else {
                                Result.Success(Unit)
                            }
                        }
                        else -> {
                            diskStorage.store(resolveResponse.data)
                            markStorageFetched()
                            Result.Success(Unit)
                        }
                    }
                }
                is Result.Failure -> resolveResponse
            }
        } catch (e: ParseError) {
            return Result.Failure(e)
        } catch (e: HttpError) {
            return Result.Failure(e)
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.Failure(e)
        }
    }

    private fun markStorageFetched() {
        try {
            (diskStorage as? ResolveStorageMetadataStorage)?.markFetched()
        } catch (e: Exception) {
            debugLogger?.logMessage("Failed to store resolve timestamp", isWarning = true, throwable = e)
        }
    }

    private fun fetch(): Job = coroutineScope.launch(networkExceptionHandler) {
        when (val result = fetchAndStore()) {
            is Result.Success -> Unit
            is Result.Failure -> {
                throw result.error
            }
        }
    }

    /**
     * Activating the cache means that the flag data on disk is loaded into memory, so consumers can access flag values.
     */
    fun activate() {
        synchronized(cache) {
            cache.refresh(diskStorage.read())
        }
    }

    // Called reflectively by the optional debug artifact.
    @Suppress("unused")
    private fun readFlagResolutionsForDebug(): Pair<List<ResolvedFlag>, List<ResolvedFlag>> {
        val storage = diskStorage as FileDiskStorage
        val (stored, active) = synchronized(cache) {
            storage.readFlagsForInspection().flags to cache.get()?.flags.orEmpty()
        }
        return stored.map { it.copy(value = it.value.snapshot(), shouldApply = false) } to
            active.map { it.copy(value = it.value.snapshot(), shouldApply = false) }
    }

    /**
     * Fetch latest flag evaluations and store them on disk. Note that "activate" must be called for this data to be
     * made available in the app session.
     */
    fun asyncFetch() {
        currentFetchJob?.cancel().also {
            currentFetchJob = null
        }
        currentFetchJob = fetch()
    }

    /**
     * Fetch latest flag evaluations and store them on disk. Regardless of the fetch outcome (success or failure), this
     * function activates the cache after the fetch.
     * Activating the cache means that the flag data on disk is loaded into memory, so consumers can access flag values.
     * Fetching is best-effort, so no error is propagated. Errors can still be thrown if something goes wrong access data on disk.
     */
    suspend fun fetchAndActivate() = kotlinx.coroutines.withContext(dispatcher) {
        currentFetchJob?.cancel().also {
            currentFetchJob = null
        }
        currentFetchJob = fetch()
        currentFetchJob?.join()
        activate()
    }

    override fun track(producer: Producer) {
        coroutineScope.launch {
            producer.updates().collect { update ->
                when (update) {
                    is Update.Event -> {
                        eventSenderEngine.emit(
                            update.name,
                            update.data,
                            getContext()
                        )
                        if (update.shouldFlush) {
                            eventSenderEngine.flush()
                        }
                    }

                    is Update.ContextUpdate -> putContext(update.context)
                }
            }
            producers.add(producer)
        }
    }

    override fun stop() {
        for (producer in producers) {
            producer.stop()
        }
        if (parent == null) {
            eventSenderEngine.stop()
            telemetry.flush()
        }
        coroutineScope.cancel()
    }
}

internal const val VISITOR_ID_CONTEXT_KEY = "visitor_id"

/**
 * Confidence instance, which can be used for flag evaluation and event tracking.
 */
object ConfidenceFactory {
    /**
     * Create a Factory Confidence instance.
     * @param context application context.
     * @param clientSecret confidence clientSecret, which is found in Confidence console.
     * @param initialContext can be set initially, e.g. targeting_key:value.
     * @param region region of operation.
     * @param dispatcher coroutine dispatcher.
     * @param loggingLevel allows to print warnings or debugging information to the local console.
     * @param timeoutMillis sets a timeout for completing an HTTP call. Defaults to 10 seconds
     * @param visitorIdContextKey key to use for the visitor id in the context. Defaults to "visitor_id".
     */
    fun create(
        context: Context,
        clientSecret: String,
        initialContext: Map<String, ConfidenceValue> = mapOf(),
        region: ConfidenceRegion = ConfidenceRegion.GLOBAL,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        loggingLevel: LoggingLevel = LoggingLevel.WARN,
        timeoutMillis: Long = 10000,
        visitorIdContextKey: String = VISITOR_ID_CONTEXT_KEY
    ): Confidence = create(
        context = context,
        clientSecret = clientSecret,
        initialContext = initialContext,
        region = region,
        dispatcher = dispatcher,
        loggingLevel = loggingLevel,
        timeoutMillis = timeoutMillis,
        visitorIdContextKey = visitorIdContextKey,
        resolveBaseUrl = null,
        eventFlushIntervalMillis = null
    )

    /**
     * Create a Factory Confidence instance.
     * @param context application context.
     * @param clientSecret confidence clientSecret, which is found in Confidence console.
     * @param initialContext can be set initially, e.g. targeting_key:value.
     * @param region region of operation.
     * @param dispatcher coroutine dispatcher.
     * @param loggingLevel allows to print warnings or debugging information to the local console.
     * @param timeoutMillis sets a timeout for completing an HTTP call. Defaults to 10 seconds
     * @param visitorIdContextKey key to use for the visitor id in the context. Defaults to "visitor_id".
     * @param eventFlushIntervalMillis periodic flush interval in milliseconds, or null to disable.
     */
    fun create(
        context: Context,
        clientSecret: String,
        initialContext: Map<String, ConfidenceValue> = mapOf(),
        region: ConfidenceRegion = ConfidenceRegion.GLOBAL,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        loggingLevel: LoggingLevel = LoggingLevel.WARN,
        timeoutMillis: Long = 10000,
        visitorIdContextKey: String = VISITOR_ID_CONTEXT_KEY,
        eventFlushIntervalMillis: Long?
    ): Confidence = create(
        context = context,
        clientSecret = clientSecret,
        initialContext = initialContext,
        region = region,
        dispatcher = dispatcher,
        loggingLevel = loggingLevel,
        timeoutMillis = timeoutMillis,
        visitorIdContextKey = visitorIdContextKey,
        resolveBaseUrl = null,
        eventFlushIntervalMillis = eventFlushIntervalMillis
    )

    /**
     * Create a Factory Confidence instance using a custom base URL for resolve and apply requests.
     * The SDK appends `/v1/flags:resolve`, `/v1/flags:apply` and `/v1/telemetry:upload` to [resolveBaseUrl],
     * so a proxy must forward all three or SDK telemetry is silently dropped.
     * Event tracking continues to use the Confidence events endpoint.
     */
    fun create(
        context: Context,
        clientSecret: String,
        resolveBaseUrl: String,
        initialContext: Map<String, ConfidenceValue> = mapOf(),
        region: ConfidenceRegion = ConfidenceRegion.GLOBAL,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        loggingLevel: LoggingLevel = LoggingLevel.WARN,
        timeoutMillis: Long = 10000,
        visitorIdContextKey: String = VISITOR_ID_CONTEXT_KEY
    ): Confidence = create(
        context = context,
        clientSecret = clientSecret,
        initialContext = initialContext,
        region = region,
        dispatcher = dispatcher,
        loggingLevel = loggingLevel,
        timeoutMillis = timeoutMillis,
        visitorIdContextKey = visitorIdContextKey,
        resolveBaseUrl = getResolveBaseUrl(region, resolveBaseUrl),
        eventFlushIntervalMillis = null
    )

    /**
     * Create a Factory Confidence instance using a custom base URL for resolve and apply requests.
     * The SDK appends `/v1/flags:resolve`, `/v1/flags:apply` and `/v1/telemetry:upload` to [resolveBaseUrl],
     * so a proxy must forward all three or SDK telemetry is silently dropped.
     * Event tracking continues to use the Confidence events endpoint.
     */
    fun create(
        context: Context,
        clientSecret: String,
        resolveBaseUrl: String,
        initialContext: Map<String, ConfidenceValue> = mapOf(),
        region: ConfidenceRegion = ConfidenceRegion.GLOBAL,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        loggingLevel: LoggingLevel = LoggingLevel.WARN,
        timeoutMillis: Long = 10000,
        visitorIdContextKey: String = VISITOR_ID_CONTEXT_KEY,
        eventFlushIntervalMillis: Long?
    ): Confidence = create(
        context = context,
        clientSecret = clientSecret,
        initialContext = initialContext,
        region = region,
        dispatcher = dispatcher,
        loggingLevel = loggingLevel,
        timeoutMillis = timeoutMillis,
        visitorIdContextKey = visitorIdContextKey,
        resolveBaseUrl = getResolveBaseUrl(region, resolveBaseUrl),
        eventFlushIntervalMillis = eventFlushIntervalMillis
    )

    /**
     * Create a Confidence instance with explicit control over automatic visitor IDs.
     * Existing overloads enable automatic visitor IDs by default.
     *
     * @param visitorIdEnabled when false, the SDK does not read or write visitor ID preferences
     * or add a visitor ID to the context. A caller-provided ID in [initialContext] is preserved.
     * @param resolveBaseUrl optional custom base URL for flag resolve, apply and telemetry upload requests.
     * @param eventFlushIntervalMillis periodic flush interval in milliseconds, or null to disable.
     */
    fun create(
        context: Context,
        clientSecret: String,
        visitorIdEnabled: Boolean,
        initialContext: Map<String, ConfidenceValue> = mapOf(),
        region: ConfidenceRegion = ConfidenceRegion.GLOBAL,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        loggingLevel: LoggingLevel = LoggingLevel.WARN,
        timeoutMillis: Long = 10000,
        visitorIdContextKey: String = VISITOR_ID_CONTEXT_KEY,
        resolveBaseUrl: String? = null,
        eventFlushIntervalMillis: Long? = null
    ): Confidence = create(
        context = context,
        clientSecret = clientSecret,
        initialContext = initialContext,
        region = region,
        dispatcher = dispatcher,
        loggingLevel = loggingLevel,
        timeoutMillis = timeoutMillis,
        visitorIdContextKey = visitorIdContextKey,
        resolveBaseUrl = resolveBaseUrl?.let { getResolveBaseUrl(region, it) },
        eventFlushIntervalMillis = eventFlushIntervalMillis,
        visitorIdEnabled = visitorIdEnabled
    )

    /**
     * Create a Confidence instance with explicit control over SDK telemetry.
     *
     * @param disableTelemetry when true, the SDK neither collects nor uploads telemetry. Useful when
     * [resolveBaseUrl] points at a proxy that does not forward `/v1/telemetry:upload`.
     * @param visitorIdEnabled when false, the SDK does not read or write visitor ID preferences
     * or add a visitor ID to the context.
     * @param resolveBaseUrl optional custom base URL for flag resolve, apply and telemetry upload requests.
     * @param eventFlushIntervalMillis periodic flush interval in milliseconds, or null to disable.
     */
    fun create(
        context: Context,
        clientSecret: String,
        disableTelemetry: Boolean,
        visitorIdEnabled: Boolean = true,
        initialContext: Map<String, ConfidenceValue> = mapOf(),
        region: ConfidenceRegion = ConfidenceRegion.GLOBAL,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        loggingLevel: LoggingLevel = LoggingLevel.WARN,
        timeoutMillis: Long = 10000,
        visitorIdContextKey: String = VISITOR_ID_CONTEXT_KEY,
        resolveBaseUrl: String? = null,
        eventFlushIntervalMillis: Long? = null
    ): Confidence = create(
        context = context,
        clientSecret = clientSecret,
        initialContext = initialContext,
        region = region,
        dispatcher = dispatcher,
        loggingLevel = loggingLevel,
        timeoutMillis = timeoutMillis,
        visitorIdContextKey = visitorIdContextKey,
        resolveBaseUrl = resolveBaseUrl?.let { getResolveBaseUrl(region, it) },
        eventFlushIntervalMillis = eventFlushIntervalMillis,
        visitorIdEnabled = visitorIdEnabled,
        disableTelemetry = disableTelemetry
    )

    private fun create(
        context: Context,
        clientSecret: String,
        initialContext: Map<String, ConfidenceValue>,
        region: ConfidenceRegion,
        dispatcher: CoroutineDispatcher,
        loggingLevel: LoggingLevel,
        timeoutMillis: Long,
        visitorIdContextKey: String,
        resolveBaseUrl: HttpUrl?,
        eventFlushIntervalMillis: Long? = null,
        visitorIdEnabled: Boolean = true,
        disableTelemetry: Boolean = false
    ): Confidence {
        require(eventFlushIntervalMillis == null || eventFlushIntervalMillis > 0) {
            "eventFlushIntervalMillis must be positive, or null to disable periodic flushing"
        }
        val debugLogger: DebugLogger? = if (loggingLevel == LoggingLevel.NONE) {
            null
        } else {
            DebugLoggerImpl(loggingLevel, clientSecret)
        }
        val sdkMetadata = SdkMetadata(SDK_ID, SDK_VERSION)
        val telemetry = Telemetry(
            SDK_ID,
            Telemetry.Library.CONFIDENCE,
            SDK_VERSION,
            uploadEnvelopeBytes = TelemetryUploader.envelopeBytes(clientSecret)
        )
        val engine = EventSenderEngineImpl.instance(
            context,
            clientSecret,
            flushPolicies = listOf(minBatchSizeFlushPolicy),
            sdkMetadata = sdkMetadata,
            dispatcher = dispatcher,
            debugLogger = debugLogger,
            flushIntervalMillis = eventFlushIntervalMillis
        )
        val flagApplierClient = FlagApplierClientImpl(
            clientSecret,
            telemetry,
            region,
            dispatcher,
            resolveBaseUrl
        )
        val httpClient = OkHttpClient.Builder()
            .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .build()
        val telemetryUploader = TelemetryUploader(
            clientSecret = clientSecret,
            httpClient = httpClient,
            baseUrl = resolveBaseUrl ?: getResolveBaseUrl(region),
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            debugLogger = debugLogger
        )
        if (!disableTelemetry) telemetry.onFlush = telemetryUploader::upload
        val flagResolver = RemoteFlagResolver(
            clientSecret = clientSecret,
            region = region,
            httpClient = httpClient,
            dispatcher = dispatcher,
            telemetry = telemetry,
            baseUrl = resolveBaseUrl,
            debugLogger = debugLogger
        )

        val initContext = initialContext.toMutableMap()
        if (visitorIdEnabled && !initContext.containsKey(visitorIdContextKey)) {
            debugLogger?.logMessage("Adding visitor id to context with key: $visitorIdContextKey")
            initContext[visitorIdContextKey] = ConfidenceValue.String(VisitorUtil.getId(context))
        }
        debugLogger?.logContext("InitialContext", initContext)

        return Confidence(
            clientSecret,
            dispatcher,
            engine,
            initialContext = initContext,
            region = region,
            flagResolver = flagResolver,
            diskStorage = FileDiskStorage.create(context),
            flagApplierClient = flagApplierClient,
            debugLogger = debugLogger,
            telemetry = telemetry,
            reconciliationTimeoutMillis = timeoutMillis
        )
    }
}

suspend fun Confidence.awaitPutContext(context: Map<String, ConfidenceValue>) {
    putContext(context)
    awaitReconciliation()
}
