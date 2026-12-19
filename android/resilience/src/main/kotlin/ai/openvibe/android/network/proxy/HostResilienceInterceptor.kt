// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.network.proxy

import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.guardrails.SystemPromptGuardrailInjector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class DuplicateToolHoldRequest(
    val turnUuid: String,
    val toolCallId: String,
    val toolName: String,
    val targetRelativePaths: List<String>,
    val sanitizedArgumentsJson: String,
)

data class ProxyTurnContext(
    val projectUuid: String,
    val turnUuid: String,
    val stepIndex: Int = 1,
    val isRecoveredTurn: Boolean = false,
    val completedMutatingSignatures: Set<String> = emptySet(),
) {
    companion object {
        fun signatureFor(toolCall: ParsedToolCall): String =
            "${toolCall.toolName}:${toolCall.sanitizedArgumentsJson}"
    }
}

/**
 * Zone-1 Local HTTP Reverse Proxy (`127.0.0.1:<interceptorPort>/v1/proxy/<provider>`, Section 3.1–3.7).
 *
 * Enforces:
 * - Constant-time `x-openvibe-proxy-token` verification and stripping (`403` on mismatch).
 * - Pre-hash Layer-2 `[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]` injection + Keystore AES-256-GCM snapshot seal.
 * - Native `ConnectionSpec.MODERN_TLS` + `CustomEndpointSsrfGuard` for `CUSTOM_OPENAI_BYOK`.
 * - Zero Early-200 HTTP responses and at most `1` pre-header transparent socket reconnect (`750 ms`).
 * - Bounded `16 MiB` / `25,000` SSE frame buffer with synchronous pre-flush `undo_staging/` + `TOOL_CALL_DISPATCHED` WAL.
 */
class HostResilienceInterceptor(
    private val credentialsVault: EncryptedCredentialsVault,
    private val preferencesRepository: OpenVibePreferencesRepository,
    private val guardrailInjector: SystemPromptGuardrailInjector,
    private val snapshotSealer: FrozenRequestSnapshotSealer,
    private val walRecorder: PreFlushToolWalRecorder,
    private val ssrfGuard: CustomEndpointSsrfGuard = CustomEndpointSsrfGuard(),
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val turnContextProvider: () -> ProxyTurnContext = {
        ProxyTurnContext(projectUuid = "default-project", turnUuid = UUID.randomUUID().toString())
    },
    private val routeBaseOverrides: Map<String, String> = emptyMap(),
    private val allowCleartextForTests: Boolean = false,
    private val reconnectDelayMs: Long = PRE_HEADER_RECONNECT_DELAY_MS,
    private val keepaliveIntervalMs: Long = KEEPALIVE_INTERVAL_MS,
    private val readTimeoutMs: Long = UPSTREAM_STALL_TIMEOUT_MS,
    private val headerTimeoutMs: Long = UPSTREAM_HEADER_TIMEOUT_MS,
    private val maxBufferBytes: Long = MAX_UPSTREAM_TURN_BUFFER_BYTES,
    private val maxBufferFrames: Int = MAX_UPSTREAM_TURN_BUFFER_FRAMES,
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null
    private var expectedProxyTokenBytes: ByteArray = ByteArray(0)

    private val sharedOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(UPSTREAM_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(maxOf(headerTimeoutMs, readTimeoutMs), TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .connectionSpecs(
                if (allowCleartextForTests) {
                    listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT)
                } else {
                    listOf(ConnectionSpec.MODERN_TLS)
                },
            )
            .build()
    }

    private val activeCallsByTurn = ConcurrentHashMap<String, MutableSet<Call>>()
    private val _activeCallCount = MutableStateFlow(0)
    val activeCallCount: StateFlow<Int> = _activeCallCount.asStateFlow()
    private val activeCallCounter = AtomicInteger(0)
    private val pendingHoldDecisions = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    fun hasActiveInFlightCalls(): Boolean = activeCallCounter.get() > 0

    private fun registerActiveCall(turnUuid: String, call: Call) {
        val set = activeCallsByTurn.computeIfAbsent(turnUuid) {
            Collections.synchronizedSet(mutableSetOf())
        }
        synchronized(set) {
            if (set.add(call)) {
                _activeCallCount.value = activeCallCounter.incrementAndGet()
            }
        }
    }

    private fun unregisterActiveCall(turnUuid: String, call: Call) {
        activeCallsByTurn.computeIfPresent(turnUuid) { _, set ->
            synchronized(set) {
                if (set.remove(call)) {
                    _activeCallCount.value = activeCallCounter.decrementAndGet().coerceAtLeast(0)
                }
                if (set.isEmpty()) null else set
            }
        }
    }

    private val _pendingDuplicateHolds = MutableStateFlow<List<DuplicateToolHoldRequest>>(emptyList())
    val pendingDuplicateHolds: StateFlow<List<DuplicateToolHoldRequest>> = _pendingDuplicateHolds.asStateFlow()

    private val _latestFaultEvent = MutableStateFlow<ClassifiedFault?>(null)
    val latestFaultEvent: StateFlow<ClassifiedFault?> = _latestFaultEvent.asStateFlow()

    private val _latestPreviewDelta = MutableStateFlow<String>("")
    val latestPreviewDelta: StateFlow<String> = _latestPreviewDelta.asStateFlow()

    private val _listeningPort = MutableStateFlow<Int?>(null)
    val listeningPort: StateFlow<Int?> = _listeningPort.asStateFlow()

    @Volatile
    private var lastPreviewEmitMs: Long = 0L

    fun startListening(preferredPort: Int = PREFERRED_INTERCEPTOR_PORT, perBootProxyToken: String): Int {
        synchronized(this) {
            if (running.get()) {
                return _listeningPort.value ?: error("Interceptor running without port")
            }
            require(perBootProxyToken.isNotBlank()) { "perBootProxyToken must not be blank" }
            expectedProxyTokenBytes = perBootProxyToken.toByteArray(Charsets.UTF_8)

            val loopback = InetAddress.getByName("127.0.0.1")
            val bound = bindLoopbackSocket(loopback, preferredPort)
            serverSocket = bound
            val port = bound.localPort
            _listeningPort.value = port
            running.set(true)

            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "openvibe-interceptor-worker").apply { isDaemon = true }
            }
            workerPool = pool
            acceptThread = Thread({
                while (running.get() && !bound.isClosed) {
                    try {
                        val client = bound.accept()
                        pool.submit { handleClientSocket(client) }
                    } catch (_: IOException) {
                        if (!running.get() || bound.isClosed) break
                    }
                }
            }, "openvibe-interceptor-accept").apply {
                isDaemon = true
                start()
            }
            return port
        }
    }

    fun stopListening() {
        synchronized(this) {
            running.set(false)
            _listeningPort.value = null
            runCatching { serverSocket?.close() }
            serverSocket = null
            val callsToCancel = ArrayList<Call>()
            activeCallsByTurn.forEach { (key, set) ->
                activeCallsByTurn.remove(key)
                synchronized(set) {
                    callsToCancel.addAll(set)
                    set.clear()
                }
            }
            activeCallCounter.set(0)
            _activeCallCount.value = 0
            callsToCancel.forEach { runCatching { it.cancel() } }
            pendingHoldDecisions.values.forEach { it.complete(false) }
            pendingHoldDecisions.clear()
            _pendingDuplicateHolds.value = emptyList()
            runCatching { sharedOkHttpClient.dispatcher.executorService.shutdown() }
            runCatching { sharedOkHttpClient.connectionPool.evictAll() }
            workerPool?.shutdownNow()
            workerPool = null
        }
    }

    fun cancelInFlightUpstreamCall(turnUuid: String) {
        val removed = activeCallsByTurn.remove(turnUuid)
        if (removed != null) {
            val toCancel = synchronized(removed) {
                val copy = removed.toList()
                removed.clear()
                copy
            }
            if (toCancel.isNotEmpty()) {
                val remaining = activeCallCounter.addAndGet(-toCancel.size).coerceAtLeast(0)
                _activeCallCount.value = remaining
            }
            toCancel.forEach { runCatching { it.cancel() } }
        }
        val keys = pendingHoldDecisions.keys.filter { it.startsWith("$turnUuid:") }
        for (k in keys) {
            pendingHoldDecisions.remove(k)?.complete(false)
        }
        _pendingDuplicateHolds.update { list -> list.filterNot { it.turnUuid == turnUuid } }
    }

    fun cancelAllInFlightUpstreamCalls(): Int {
        val calls = ArrayList<Call>()
        activeCallsByTurn.forEach { (key, set) ->
            activeCallsByTurn.remove(key)
            synchronized(set) {
                calls.addAll(set)
                set.clear()
            }
        }
        activeCallCounter.set(0)
        _activeCallCount.value = 0
        calls.forEach { runCatching { it.cancel() } }
        pendingHoldDecisions.values.forEach { it.complete(false) }
        pendingHoldDecisions.clear()
        _pendingDuplicateHolds.value = emptyList()
        return calls.size
    }

    fun resolveDuplicateToolHold(turnUuid: String, toolCallId: String, approved: Boolean) {
        val key = "$turnUuid:$toolCallId"
        pendingHoldDecisions.remove(key)?.complete(approved)
        _pendingDuplicateHolds.update { list ->
            list.filterNot { it.turnUuid == turnUuid && it.toolCallId == toolCallId }
        }
    }

    private fun bindLoopbackSocket(loopback: InetAddress, preferredPort: Int): ServerSocket {
        val candidates = buildList {
            if (preferredPort > 0) add(preferredPort)
            for (p in FALLBACK_PORT_START..FALLBACK_PORT_END) {
                if (p != preferredPort) add(p)
            }
        }
        for (port in candidates) {
            try {
                return ServerSocket(port, 64, loopback)
            } catch (_: IOException) {
                // try next candidate
            }
        }
        return ServerSocket(0, 64, loopback)
    }

    private fun handleClientSocket(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 0
            val input = BufferedInputStream(sock.getInputStream(), 16_384)
            val output = BufferedOutputStream(sock.getOutputStream(), 16_384)
            try {
                handleClientSocketInner(input, output)
            } catch (t: Throwable) {
                runCatching {
                    writeSimpleResponse(
                        output,
                        500,
                        "Internal Server Error",
                        "application/json",
                        """{"error":${jsonString(t.message ?: t.javaClass.simpleName)}}""".toByteArray(Charsets.UTF_8),
                    )
                }
            }
        }
    }

    private fun handleClientSocketInner(input: BufferedInputStream, output: BufferedOutputStream) {
        run {
            val req = readHttpRequest(input) ?: return

            // 1. Validate x-openvibe-proxy-token strictly using constant-time MessageDigest.isEqual
            val providedToken = req.headerValue("x-openvibe-proxy-token")?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            if (providedToken.isEmpty() || !MessageDigest.isEqual(expectedProxyTokenBytes, providedToken)) {
                writeSimpleResponse(
                    output,
                    403,
                    "Forbidden",
                    "application/json",
                    """{"error":"invalid_proxy_token"}""".toByteArray(Charsets.UTF_8),
                )
                return
            }

            // 2. Parse /v1/proxy/<routeSlug>/<remainder>
            val route = resolveRoute(req.pathAndQuery)
            if (route == null) {
                writeSimpleResponse(
                    output,
                    404,
                    "Not Found",
                    "application/json",
                    """{"error":"unknown_proxy_route"}""".toByteArray(Charsets.UTF_8),
                )
                return
            }

            val prefs = runBlocking { preferencesRepository.current() }
            val resolvedTarget = runBlocking { buildTargetRequestAndClient(route, req, prefs) }
            val (upstreamUrl, upstreamHeaders, okClient, providerSlug) = resolvedTarget.getOrElse { err ->
                val status = if (err is SecurityException) 403 else 502
                writeSimpleResponse(
                    output,
                    status,
                    if (status == 403) "Forbidden" else "Bad Gateway",
                    "application/json",
                    """{"error":${jsonString(err.message ?: "proxy_route_error")}}""".toByteArray(Charsets.UTF_8),
                )
                return
            }

            // 3. Inject constitution rules BEFORE canonical body SHA-256 & frozen_request.snapshot seal
            val guardrailRes = guardrailInjector.injectPreHash(req.body, route.slug)
            val turnCtx = turnContextProvider()
            snapshotSealer.sealSnapshot(
                FrozenRequestSnapshotPayload(
                    turnUuid = turnCtx.turnUuid,
                    projectUuid = turnCtx.projectUuid,
                    providerProxySlug = providerSlug,
                    method = req.method,
                    relativePath = route.remainder,
                    canonicalRequestBodySha256 = guardrailRes.canonicalRequestBodySha256,
                    redactedHeaders = upstreamHeaders,
                    canonicalBodyBase64 = java.util.Base64.getEncoder().encodeToString(guardrailRes.canonicalBodyBytes),
                ),
            )

            val contentType = req.headerValue("content-type")?.toMediaTypeOrNull()
                ?: "application/json; charset=utf-8".toMediaTypeOrNull()
            val bodyOrNull = if (req.method.equals("GET", true) || req.method.equals("HEAD", true)) {
                null
            } else {
                guardrailRes.canonicalBodyBytes.toRequestBody(contentType)
            }

            val upstreamReqBuilder = Request.Builder()
                .url(upstreamUrl)
                .method(req.method, bodyOrNull)
            for ((k, v) in upstreamHeaders) {
                upstreamReqBuilder.addHeader(k, v)
            }
            val upstreamRequest = upstreamReqBuilder.build()

            // 4. Execute with AT MOST 1 transparent pre-header socket reconnect
            var response: okhttp3.Response? = null
            var activeCall: Call? = null
            var lastIoErr: IOException? = null
            for (attempt in 0..MAX_PRE_HEADER_RECONNECTS) {
                val call = okClient.newCall(upstreamRequest)
                registerActiveCall(turnCtx.turnUuid, call)
                try {
                    val r = call.execute()
                    response = r
                    activeCall = call
                    break
                } catch (io: IOException) {
                    unregisterActiveCall(turnCtx.turnUuid, call)
                    lastIoErr = io
                    if (attempt < MAX_PRE_HEADER_RECONNECTS && !call.isCanceled()) {
                        Thread.sleep(reconnectDelayMs)
                    } else {
                        break
                    }
                }
            }

            if (response == null) {
                val ioFault = FaultClassifier.classifyIoFailure(lastIoErr ?: IOException("Upstream connect failed"))
                _latestFaultEvent.value = ioFault
                writeSimpleResponse(
                    output,
                    502,
                    "Bad Gateway",
                    "application/json",
                    """{"error":${jsonString(ioFault.message)}}""".toByteArray(Charsets.UTF_8),
                )
                return
            }

            try {
                response.use { upstreamResp ->
                    val respContentType = upstreamResp.header("Content-Type").orEmpty()
                    val isSse = upstreamResp.isSuccessful && respContentType.contains("text/event-stream", ignoreCase = true)
                    if (!isSse) {
                        val rawBytes = try {
                            readBoundedBytes(upstreamResp.body.byteStream(), maxBufferBytes)
                        } catch (limitErr: BufferLimitExceededException) {
                            _latestFaultEvent.value = ClassifiedFault(
                                category = UpstreamFaultCategory.NON_RETRYABLE_TERMINAL_ERROR,
                                code = UpstreamFaultCode.UPSTREAM_BUFFER_LIMIT_REACHED,
                                httpStatus = 502,
                                message = limitErr.message ?: "UPSTREAM_BUFFER_LIMIT_REACHED",
                            )
                            writeSimpleResponse(
                                output,
                                502,
                                "Bad Gateway",
                                "application/json",
                                """{"error":{"code":"UPSTREAM_BUFFER_LIMIT_REACHED","message":${jsonString(limitErr.message ?: "")}}}""".toByteArray(Charsets.UTF_8),
                            )
                            return
                        }
                        if (!upstreamResp.isSuccessful || respContentType.contains("text/html", ignoreCase = true)) {
                            val fault = FaultClassifier.classifyHttpFailure(
                                status = upstreamResp.code,
                                contentType = respContentType,
                                bodyText = rawBytes.toString(Charsets.UTF_8),
                                retryAfterHeader = upstreamResp.header("Retry-After"),
                            )
                            _latestFaultEvent.value = fault
                        }
                        writeRawHttpResponse(
                            output = output,
                            status = upstreamResp.code,
                            reason = upstreamResp.message.ifBlank { "OK" },
                            headers = upstreamResp.headers,
                            bodyBytes = rawBytes,
                        )
                        return
                    }

                    // Streaming SSE path: buffer up to 16 MiB / 25,000 frames, run synchronous pre-flush backup + hold
                    handleStreamingSseResponse(
                        upstreamResp = upstreamResp,
                        downstreamOut = output,
                        route = route,
                        turnCtx = turnCtx,
                    )
                }
            } finally {
                if (activeCall != null) {
                    unregisterActiveCall(turnCtx.turnUuid, activeCall)
                }
            }
        }
    }

    private fun handleStreamingSseResponse(
        upstreamResp: okhttp3.Response,
        downstreamOut: OutputStream,
        route: ResolvedRoute,
        turnCtx: ProxyTurnContext,
    ) {
        val rawBodyStream = upstreamResp.body.byteStream()

        val capturedRawSse = ByteArrayOutputStream()
        val frames = ArrayList<SseFrame>()
        var currentEventName: String? = null
        val currentData = StringBuilder()
        var cleanEof = false

        try {
            val reader = rawBodyStream.bufferedReader(Charsets.UTF_8)
            while (true) {
                val line = reader.readLine()
                if (line == null) {
                    cleanEof = true
                    if (currentData.isNotEmpty() || currentEventName != null) {
                        frames += SseFrame(currentEventName, currentData.toString())
                        if (frames.size > maxBufferFrames) {
                            throw BufferLimitExceededException("SSE frame count exceeded $maxBufferFrames")
                        }
                    }
                    break
                }
                val lineBytes = (line + "\n").toByteArray(Charsets.UTF_8)
                if (capturedRawSse.size() + lineBytes.size.toLong() > maxBufferBytes) {
                    throw BufferLimitExceededException("Upstream turn buffer exceeded $maxBufferBytes bytes")
                }
                capturedRawSse.write(lineBytes)

                if (line.isEmpty()) {
                    if (currentData.isNotEmpty() || currentEventName != null) {
                        val frame = SseFrame(currentEventName, currentData.toString())
                        frames += frame
                        if (frames.size > maxBufferFrames) {
                            throw BufferLimitExceededException("SSE frame count exceeded $maxBufferFrames")
                        }
                        maybeEmitPreviewDelta(frame)
                        currentEventName = null
                        currentData.setLength(0)
                    }
                } else if (line.startsWith("event:")) {
                    currentEventName = line.removePrefix("event:").trim()
                } else if (line.startsWith("data:")) {
                    val dataPart = line.removePrefix("data:").trimStart()
                    if (currentData.isNotEmpty()) currentData.append('\n')
                    currentData.append(dataPart)
                }
            }
        } catch (limitErr: BufferLimitExceededException) {
            _latestFaultEvent.value = ClassifiedFault(
                category = UpstreamFaultCategory.NON_RETRYABLE_TERMINAL_ERROR,
                code = UpstreamFaultCode.UPSTREAM_BUFFER_LIMIT_REACHED,
                httpStatus = 502,
                message = limitErr.message ?: "UPSTREAM_BUFFER_LIMIT_REACHED",
            )
            // Stream has not sent 200 OK downstream; fail cleanly with 502 & error JSON
            writeSimpleResponse(
                downstreamOut,
                502,
                "Bad Gateway",
                "application/json",
                """{"error":{"code":"UPSTREAM_BUFFER_LIMIT_REACHED","message":${jsonString(limitErr.message ?: "")}}}""".toByteArray(Charsets.UTF_8),
            )
            return
        } catch (io: IOException) {
            // Mid-stream TCP RST: discard 100% of buffered partial SSE (0 bytes leaked to downstream!)
            val fault = FaultClassifier.classifyIoFailure(io, isStall = io.message?.contains("timeout", true) == true)
            _latestFaultEvent.value = fault
            writeSimpleResponse(
                downstreamOut,
                502,
                "Bad Gateway",
                "application/json",
                """{"error":{"code":"UPSTREAM_STREAM_ABORTED","message":${jsonString(fault.message)}}}""".toByteArray(Charsets.UTF_8),
            )
            return
        }

        val isGeminiRoute = route.slug == "gemini" || route.slug == "zen-google"
        if (!SseToolCallParser.hasTerminalCondition(frames, cleanEof, isGeminiRoute)) {
            // Partial stream without terminal marker / finishReason: discard buffer (0 bytes leaked downstream!)
            _latestFaultEvent.value = ClassifiedFault(
                category = UpstreamFaultCategory.RETRYABLE_TRANSIENT_FAULT,
                code = UpstreamFaultCode.SSE_STREAM_STALL,
                httpStatus = 502,
                message = "Upstream SSE closed without terminal event",
            )
            writeSimpleResponse(
                downstreamOut,
                502,
                "Bad Gateway",
                "application/json",
                """{"error":{"code":"UPSTREAM_INCOMPLETE_SSE","message":"Stream ended before terminal completion marker"}}""".toByteArray(Charsets.UTF_8),
            )
            return
        }

        val extractedTools = SseToolCallParser.extractToolCalls(frames, isCustomRoute = route.slug == "custom")

        // Check Repeat-Guard hold before emitting payload bytes if this is a recovered turn
        val duplicateHoldTool = if (turnCtx.isRecoveredTurn) {
            extractedTools.firstOrNull { tc ->
                tc.idempotencyClass.isMutating &&
                    ProxyTurnContext.signatureFor(tc) in turnCtx.completedMutatingSignatures
            }
        } else {
            null
        }

        if (duplicateHoldTool != null) {
            writeSseResponseHeaders(downstreamOut, upstreamResp.headers)
            downstreamOut.write(": openvibe-keepalive\n\n".toByteArray(Charsets.UTF_8))
            downstreamOut.flush()

            val deferred = CompletableDeferred<Boolean>()
            val holdKey = "${turnCtx.turnUuid}:${duplicateHoldTool.toolCallId}"
            pendingHoldDecisions[holdKey] = deferred
            _pendingDuplicateHolds.update { list ->
                list + DuplicateToolHoldRequest(
                    turnUuid = turnCtx.turnUuid,
                    toolCallId = duplicateHoldTool.toolCallId,
                    toolName = duplicateHoldTool.toolName,
                    targetRelativePaths = duplicateHoldTool.targetRelativePaths,
                    sanitizedArgumentsJson = duplicateHoldTool.sanitizedArgumentsJson,
                )
            }

            val approved = try {
                waitForDecisionWithKeepalive(deferred, downstreamOut)
            } finally {
                pendingHoldDecisions.remove(holdKey)
                _pendingDuplicateHolds.update { list ->
                    list.filterNot { it.turnUuid == turnCtx.turnUuid && it.toolCallId == duplicateHoldTool.toolCallId }
                }
            }
            if (!approved) {
                runCatching {
                    val rejectEvent = "event: error\ndata: {\"error\":{\"message\":\"User rejected duplicate replay of already-completed tool call\"}}\n\n"
                    downstreamOut.write(rejectEvent.toByteArray(Charsets.UTF_8))
                    downstreamOut.flush()
                }
                return
            }

            for (tool in extractedTools) {
                walRecorder.recordPreFlushToolCallAndBackup(
                    projectUuid = turnCtx.projectUuid,
                    turnUuid = turnCtx.turnUuid,
                    stepIndex = turnCtx.stepIndex,
                    toolCall = tool,
                )
            }
            downstreamOut.write(capturedRawSse.toByteArray())
            downstreamOut.flush()
            return
        }

        // Synchronous zero-race pre-flush backup + 0x04 WAL fdatasync BEFORE writing byte 0 downstream!
        for (tool in extractedTools) {
            walRecorder.recordPreFlushToolCallAndBackup(
                projectUuid = turnCtx.projectUuid,
                turnUuid = turnCtx.turnUuid,
                stepIndex = turnCtx.stepIndex,
                toolCall = tool,
            )
        }

        writeSseResponseHeaders(downstreamOut, upstreamResp.headers)
        downstreamOut.write(capturedRawSse.toByteArray())
        downstreamOut.flush()
    }

    private fun waitForDecisionWithKeepalive(
        deferred: CompletableDeferred<Boolean>,
        downstreamOut: OutputStream,
    ): Boolean {
        var lastKeepaliveMs = clock.elapsedRealtime()
        val pollSliceMs = minOf(200L, keepaliveIntervalMs.coerceAtLeast(10L))
        while (!deferred.isCompleted && running.get()) {
            Thread.sleep(pollSliceMs)
            val nowMs = clock.elapsedRealtime()
            if (!deferred.isCompleted && running.get() && nowMs - lastKeepaliveMs >= keepaliveIntervalMs) {
                lastKeepaliveMs = nowMs
                try {
                    downstreamOut.write(": openvibe-keepalive\n\n".toByteArray(Charsets.UTF_8))
                    downstreamOut.flush()
                } catch (_: IOException) {
                    // Downstream client closed/halted while awaiting user approval: fail closed immediately
                    deferred.complete(false)
                    return false
                }
            }
        }
        if (!deferred.isCompleted) {
            deferred.complete(false)
            return false
        }
        return runBlocking { deferred.await() }
    }

    private fun maybeEmitPreviewDelta(frame: SseFrame) {
        val now = clock.elapsedRealtime()
        if (now - lastPreviewEmitMs >= 32L) {
            lastPreviewEmitMs = now
            _latestPreviewDelta.value = frame.data
        }
    }

    private fun buildTargetRequestAndClient(
        route: ResolvedRoute,
        req: ParsedHttpRequest,
        prefs: ai.openvibe.android.core.preferences.OpenVibePreferences,
    ): Result<TargetSetup> = runBlocking {
        runCatching {
            val rawRemainder = route.remainder.trimStart('/')
            val isZenMessagesFallback = route.slug == "zen-openai" &&
                routeBaseOverrides["zen-openai"] == null &&
                (rawRemainder == "messages" ||
                    rawRemainder.startsWith("messages?") ||
                    rawRemainder == "v1/messages" ||
                    rawRemainder.startsWith("v1/messages?"))
            val effectiveSlug = if (isZenMessagesFallback) "zen-anthropic" else route.slug
            val baseUrlStr = when (effectiveSlug) {
                "zen-openai" -> routeBaseOverrides["zen-openai"] ?: DEFAULT_ZEN_OPENAI_BASE_URL
                "zen-anthropic" -> routeBaseOverrides["zen-anthropic"] ?: DEFAULT_ZEN_ANTHROPIC_BASE_URL
                "zen-google" -> routeBaseOverrides["zen-google"] ?: DEFAULT_ZEN_GOOGLE_BASE_URL
                "anthropic" -> routeBaseOverrides["anthropic"] ?: "https://api.anthropic.com/v1"
                "openai" -> routeBaseOverrides["openai"] ?: "https://api.openai.com/v1"
                "gemini" -> routeBaseOverrides["gemini"] ?: "https://generativelanguage.googleapis.com/v1beta"
                "openrouter" -> routeBaseOverrides["openrouter"] ?: "https://openrouter.ai/api/v1"
                "custom" -> routeBaseOverrides["custom"]
                    ?: prefs.byokCustomBaseUrl
                    ?: throw IllegalStateException("Custom BYOK base URL not configured")
                else -> throw IllegalArgumentException("Unsupported route ${route.slug}")
            }.trimEnd('/')

            val remainder = normalizeUpstreamRemainder(baseUrlStr, rawRemainder)
            val targetUrl = when {
                remainder.isEmpty() -> baseUrlStr
                remainder.startsWith("?") -> "$baseUrlStr$remainder"
                else -> "$baseUrlStr/$remainder"
            }.toHttpUrl()

            val headers = LinkedHashMap<String, String>()
            for ((k, v) in req.headers) {
                if (k.equals("x-openvibe-proxy-token", true) ||
                    k.equals("host", true) ||
                    k.equals("connection", true) ||
                    k.equals("content-length", true) ||
                    k.equals("transfer-encoding", true) ||
                    k.equals("authorization", true) ||
                    k.equals("x-api-key", true) ||
                    k.equals("x-goog-api-key", true)
                ) {
                    continue
                }
                headers[k] = v
            }

            when (effectiveSlug) {
                "zen-openai", "zen-anthropic", "zen-google" -> {
                    val useFree = prefs.apiProfile == ApiProfile.ZEN_FREE_TIER
                    val authKey = if (useFree) {
                        "public"
                    } else {
                        credentialsVault.getSecret(EncryptedCredentialsVault.SLOT_ZEN_PRO_KEY)
                            ?: "public"
                    }
                    when (effectiveSlug) {
                        "zen-openai" -> headers["Authorization"] = "Bearer $authKey"
                        "zen-anthropic" -> headers["x-api-key"] = authKey
                        "zen-google" -> headers["x-goog-api-key"] = authKey
                    }
                }
                "anthropic" -> {
                    val key = credentialsVault.getSecret(EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY)
                        ?: throw IllegalStateException("Missing Anthropic BYOK key")
                    headers["x-api-key"] = key
                }
                "openai" -> {
                    val key = credentialsVault.getSecret(EncryptedCredentialsVault.SLOT_OPENAI_KEY)
                        ?: throw IllegalStateException("Missing OpenAI BYOK key")
                    headers["Authorization"] = "Bearer $key"
                }
                "gemini" -> {
                    val key = credentialsVault.getSecret(EncryptedCredentialsVault.SLOT_GEMINI_KEY)
                        ?: throw IllegalStateException("Missing Gemini BYOK key")
                    headers["x-goog-api-key"] = key
                }
                "openrouter" -> {
                    val key = credentialsVault.getSecret(EncryptedCredentialsVault.SLOT_OPENROUTER_KEY)
                        ?: throw IllegalStateException("Missing OpenRouter BYOK key")
                    headers["Authorization"] = "Bearer $key"
                    headers["HTTP-Referer"] = "https://openvibe.local"
                    headers["X-Title"] = "OpenVibe"
                }
                "custom" -> {
                    if (!allowCleartextForTests) {
                        ssrfGuard.validateUrlAndResolvedIps(targetUrl, prefs.allowLanCustomByok).getOrThrow()
                    }
                    val key = credentialsVault.getSecret(EncryptedCredentialsVault.SLOT_CUSTOM_OPENAI_KEY)
                    if (!key.isNullOrBlank()) {
                        headers["Authorization"] = "Bearer $key"
                    }
                }
            }

            val okClient = if (route.slug == "custom" && !allowCleartextForTests) {
                sharedOkHttpClient.newBuilder()
                    .dns(ssrfGuard.asOkHttpDns(prefs.allowLanCustomByok))
                    .build()
            } else {
                sharedOkHttpClient
            }
            val providerSlug = when {
                route.slug.startsWith("zen-") -> "opencode"
                else -> route.slug
            }
            TargetSetup(targetUrl, headers, okClient, providerSlug)
        }
    }

    private fun resolveRoute(pathAndQuery: String): ResolvedRoute? {
        if (!pathAndQuery.startsWith("/v1/proxy/")) return null
        val rest = pathAndQuery.removePrefix("/v1/proxy/")
        val slash = rest.indexOf('/')
        val slug: String
        val remainder: String
        if (slash < 0) {
            val qIdx = rest.indexOf('?')
            if (qIdx < 0) {
                slug = rest
                remainder = ""
            } else {
                slug = rest.substring(0, qIdx)
                remainder = rest.substring(qIdx)
            }
        } else {
            slug = rest.substring(0, slash)
            remainder = rest.substring(slash + 1)
        }
        return if (slug in SUPPORTED_ROUTE_SLUGS) ResolvedRoute(slug, remainder) else null
    }

    private fun readHttpRequest(input: InputStream): ParsedHttpRequest? {
        val headerBuf = ByteArrayOutputStream()
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            headerBuf.write(b)
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
            if (prev1 == '\n'.code && b == '\n'.code) break
            if (headerBuf.size() > 65_536) return null
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        val headerLines = headerBuf.toString(Charsets.UTF_8.name()).split(Regex("\r?\n")).filter { it.isNotEmpty() }
        if (headerLines.isEmpty()) return null
        val reqParts = headerLines[0].split(" ", limit = 3)
        if (reqParts.size < 2) return null
        val method = reqParts[0].uppercase(Locale.US)
        val path = reqParts[1]
        val headers = LinkedHashMap<String, String>()
        for (line in headerLines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim()] = line.substring(colon + 1).trim()
            }
        }
        val transferEncoding = headers.entries.firstOrNull { it.key.equals("transfer-encoding", true) }?.value.orEmpty()
        val bodyBytes = if (transferEncoding.contains("chunked", ignoreCase = true)) {
            readChunkedBody(input)
        } else {
            val rawLen = headers.entries.firstOrNull { it.key.equals("content-length", true) }?.value?.trim()
            val contentLen = rawLen?.toLongOrNull() ?: 0L
            require(contentLen >= 0L && contentLen <= MAX_REQUEST_BODY_BYTES) {
                "Request Content-Length out of bounds: $contentLen"
            }
            if (contentLen > 0L) readExactBytes(input, contentLen.toInt()) else ByteArray(0)
        }
        return ParsedHttpRequest(method, path, headers, bodyBytes)
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16_384)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw BufferLimitExceededException("Upstream non-SSE buffer exceeded $maxBytes bytes")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun readExactBytes(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(out, offset, count - offset)
            if (n < 0) break
            offset += n
        }
        return if (offset == count) out else out.copyOf(offset)
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input) ?: break
            val hex = sizeLine.substringBefore(';').trim()
            val chunkLenLong = hex.toLongOrNull(16) ?: break
            require(chunkLenLong >= 0L && out.size() + chunkLenLong <= MAX_REQUEST_BODY_BYTES) {
                "Chunked request body exceeds $MAX_REQUEST_BODY_BYTES bytes"
            }
            val chunkLen = chunkLenLong.toInt()
            if (chunkLen == 0) {
                readAsciiLine(input) // trailing CRLF
                break
            }
            out.write(readExactBytes(input, chunkLen))
            readAsciiLine(input) // CRLF after chunk
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString("UTF-8")
    }

    private fun writeSseResponseHeaders(output: OutputStream, upstreamHeaders: Headers) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: text/event-stream; charset=utf-8\r\n")
        sb.append("Cache-Control: no-cache\r\n")
        sb.append("Connection: close\r\n")
        for (i in 0 until upstreamHeaders.size) {
            val name = upstreamHeaders.name(i)
            if (name.equals("content-type", true) ||
                name.equals("content-length", true) ||
                name.equals("transfer-encoding", true) ||
                name.equals("connection", true) ||
                name.equals("content-encoding", true)
            ) {
                continue
            }
            sb.append("$name: ${upstreamHeaders.value(i)}\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun writeRawHttpResponse(
        output: OutputStream,
        status: Int,
        reason: String,
        headers: Headers,
        bodyBytes: ByteArray,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status $reason\r\n")
        for (i in 0 until headers.size) {
            val name = headers.name(i)
            if (name.equals("transfer-encoding", true) ||
                name.equals("content-length", true) ||
                name.equals("connection", true) ||
                name.equals("content-encoding", true)
            ) {
                continue
            }
            sb.append("$name: ${headers.value(i)}\r\n")
        }
        sb.append("Content-Length: ${bodyBytes.size}\r\n")
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (bodyBytes.isNotEmpty()) {
            output.write(bodyBytes)
        }
        output.flush()
    }

    private fun writeSimpleResponse(
        output: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
    ) {
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.UTF_8))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }

    private fun jsonString(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    private data class ResolvedRoute(val slug: String, val remainder: String)
    private data class TargetSetup(
        val url: HttpUrl,
        val headers: Map<String, String>,
        val client: OkHttpClient,
        val providerSlug: String,
    )

    private data class ParsedHttpRequest(
        val method: String,
        val pathAndQuery: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        fun headerValue(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private class BufferLimitExceededException(message: String) : RuntimeException(message)

    companion object {
        const val PREFERRED_INTERCEPTOR_PORT = 4097
        const val FALLBACK_PORT_START = 14096
        const val FALLBACK_PORT_END = 14296
        const val MAX_PRE_HEADER_RECONNECTS = 1
        const val PRE_HEADER_RECONNECT_DELAY_MS = 750L
        const val UPSTREAM_CONNECT_TIMEOUT_MS = 12_000L
        const val UPSTREAM_HEADER_TIMEOUT_MS = 45_000L
        const val UPSTREAM_STALL_TIMEOUT_MS = 30_000L
        const val KEEPALIVE_INTERVAL_MS = 5_000L
        const val MAX_UPSTREAM_TURN_BUFFER_BYTES = 16_777_216L
        const val MAX_REQUEST_BODY_BYTES = 33_554_432L
        const val MAX_UPSTREAM_TURN_BUFFER_FRAMES = 25_000

        const val DEFAULT_ZEN_OPENAI_BASE_URL = "https://opencode.ai/inference/openai/v1"
        const val DEFAULT_ZEN_ANTHROPIC_BASE_URL = "https://opencode.ai/inference/anthropic/v1"
        const val DEFAULT_ZEN_GOOGLE_BASE_URL = "https://opencode.ai/inference/google/v1beta"

        val SUPPORTED_ROUTE_SLUGS = setOf(
            "zen-openai", "zen-anthropic", "zen-google",
            "anthropic", "openai", "gemini", "openrouter", "custom",
        )

        fun normalizeUpstreamRemainder(baseUrl: String, rawRemainder: String): String {
            val cleanBase = baseUrl.trimEnd('/')
            val cleanRem = rawRemainder.trimStart('/')
            return when {
                cleanBase.endsWith("/v1beta") && (cleanRem == "v1beta" || cleanRem.startsWith("v1beta/")) ->
                    cleanRem.removePrefix("v1beta").trimStart('/')
                cleanBase.endsWith("/v1") && (cleanRem == "v1" || cleanRem.startsWith("v1/")) ->
                    cleanRem.removePrefix("v1").trimStart('/')
                else -> cleanRem
            }
        }
    }
}
