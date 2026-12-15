package io.github.hyird.evcam.vehicle

import io.github.hyird.evcam.domain.settings.SettingsSnapshot.BlindSpot
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.CustomKey
import io.github.hyird.evcam.platform.log.AppLog
import io.grpc.Status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Service-owned. Configuration, display policy and UI callbacks belong to the service's main scope. */
class VehicleSignals internal constructor(
    private val scope: CoroutineScope,
    private val onTurnSignal: (String, Boolean) -> Unit,
    private val onCustomKey: () -> Unit,
    private val worker: CoroutineDispatcher,
    private val open: (VehicleInputs, () -> Boolean) -> VehicleStream,
    private val warn: (String) -> Unit,
    private val info: (String) -> Unit = {},
) : AutoCloseable {
    constructor(scope: CoroutineScope, onTurnSignal: (String, Boolean) -> Unit, onCustomKey: () -> Unit) : this(
        scope,
        onTurnSignal,
        onCustomKey,
        Dispatchers.IO.limitedParallelism(1),
        ::GrpcVehicleStream,
        { AppLog.w("VehicleSignals", it) },
        { AppLog.i("VehicleSignals", it) },
    )

    // Identity, not value equality: a quick sleep/wake must still invalidate the old subscription.
    private class Request(val inputs: VehicleInputs) {
        var retryMs = INITIAL_RETRY_MS
    }

    private val requested = MutableStateFlow<Request?>(null)
    private val main = scope.coroutineContext.minusKey(Job)
    private var runner: Job? = null
    private var configured: VehicleInputs? = null
    private var active = false
    private var closed = false
    private var visibleSide: String? = null
    private val events = VehicleEvents()

    fun configure(blindSpot: BlindSpot, customKey: CustomKey) {
        if (closed) return
        configured = VehicleInputs.from(blindSpot, customKey)
        refresh()
    }

    fun setActive(active: Boolean) {
        if (closed || this.active == active) return
        this.active = active
        refresh()
    }

    private fun refresh() {
        val next = if (active) configured else null
        if (next == requested.value?.inputs) return
        requested.value = next?.let(::Request)
        if (next != null && runner == null) runner = scope.launch(worker) {
            // collectLatest cancels and joins the previous attempt (including its snapshot job)
            // before opening a new stream. Disabled services never launch this collector.
            requested.collectLatest { request ->
                events.disconnected()
                events.configure(request?.inputs)
                if (request != null) subscribe(request)
            }
        }
        clearTurn()
    }

    override fun close() {
        if (closed) return
        closed = true
        requested.value = null
        runner?.cancel()
        clearTurn()
    }

    private fun clearTurn() {
        val side = visibleSide ?: return
        visibleSide = null
        onTurnSignal(side, false)
    }

    private suspend fun subscribe(request: Request) {
        val job = currentCoroutineContext().job
        while (job.isActive && requested.value === request) {
            val stream = open(request.inputs) { job.isActive && requested.value === request }
            val status = try {
                listen(request, stream)
            } finally {
                // Non-suspending teardown on the IO lane, even when the service scope is cancelled.
                stream.close()
            }
            if (events.disconnected()) withContext(main) {
                if (requested.value === request) clearTurn()
            }
            if (!status.isOk && status.code !in TRANSIENT) {
                warn("Vehicle stream stopped: $status")
                return
            }
            if (!status.isOk) {
                warn("Vehicle stream disconnected ($status), retrying in ${request.retryMs}ms")
            }
            delay(request.retryMs)
            request.retryMs = (request.retryMs * 2).coerceAtMost(MAX_RETRY_MS)
        }
    }

    private suspend fun listen(request: Request, stream: VehicleStream): Status = coroutineScope {
        transport({ return@coroutineScope it }) { stream.start() }
        val snapshots = launch { requestSnapshot(request, stream) }
        var connected = false
        try {
            while (isActive && requested.value === request) {
                val batch = transport({ return@coroutineScope it }) { stream.next() } ?: break
                if (!connected) {
                    connected = true
                    info("Vehicle stream connected")
                }
                request.retryMs = INITIAL_RETRY_MS
                val actions = events.accept(batch)
                if (actions.isEmpty()) continue
                // Don't request another response until this compact set of transitions is delivered.
                withContext(main) {
                    for (action in actions) {
                        if (requested.value !== request) return@withContext
                        val side = action.side
                        when {
                            action == VehicleAction.KEY -> onCustomKey()
                            side == null -> clearTurn()
                            stream.status == null -> {
                                visibleSide = side
                                onTurnSignal(side, true)
                            }
                        }
                    }
                }
            }
            stream.status ?: Status.OK
        } finally {
            snapshots.cancel()
        }
    }

    private suspend fun requestSnapshot(request: Request, stream: VehicleStream) {
        for (attempt in 1..3) {
            delay(500L * attempt)
            if (requested.value !== request || stream.status != null) return
            val status = transport({ it }) { stream.snapshot() }
            if (status.isOk) return
            if (attempt == 3 || status.code !in TRANSIENT) {
                warn("Vehicle snapshot request failed: $status")
                return
            }
        }
    }

    // Only transport failures are retryable; never convert cancellation or UI failures into retries.
    private inline fun <T> transport(failed: (Status) -> T, operation: () -> T): T = try {
        operation()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: RuntimeException) {
        failed(Status.fromThrowable(error))
    }

    private companion object {
        const val INITIAL_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 30_000L
        val TRANSIENT = setOf(
            Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED, Status.Code.CANCELLED,
            Status.Code.UNKNOWN, Status.Code.INTERNAL, Status.Code.RESOURCE_EXHAUSTED,
            Status.Code.ABORTED, Status.Code.DATA_LOSS,
        )
    }
}
