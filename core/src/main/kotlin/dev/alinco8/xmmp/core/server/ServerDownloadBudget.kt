package dev.alinco8.xmmp.core.server

import dev.alinco8.xmmp.core.config.ServerConfig.PerformanceConfig
import dev.alinco8.xmmp.core.server.SyncTelemetry.BlockedBy
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

internal class ServerDownloadBudget(config: PerformanceConfig) {
    companion object {
        private const val PLAYER_BURST_BYTES = 32 * 1024
        private const val GLOBAL_BURST_BYTES = 64 * 1024
        private const val SAMPLE_NANOS = 2_000_000_000L
        private const val CLIENT_MIN_BYTES_PER_SECOND = 64 * 1024
        private const val CLIENT_START_BYTES_PER_SECOND = 256 * 1024
        private const val RECOVERY_STEP_BYTES_PER_SECOND = 64 * 1024
    }

    internal class ByteAllowance(private val maxBurst: Int, initialRate: Int) {
        var rate = initialRate
            private set
        private val capacity get() = minOf(maxBurst, rate / 16)
        private var balance = capacity.toDouble()
        private var lastRefill = System.nanoTime()

        private fun refill(now: Long) {
            balance = minOf(capacity.toDouble(), balance + (now - lastRefill) / 1e9 * rate)
            lastRefill = now
        }

        fun updateRate(newRate: Int, now: Long) {
            if (newRate == rate) return
            refill(now)
            rate = newRate
            balance = minOf(balance, capacity.toDouble())
        }

        fun canPay(bytes: Int, now: Long): Boolean {
            refill(now)
            return balance >= minOf(bytes, capacity)
        }

        fun pay(bytes: Int) {
            // A packet larger than the burst may send once at full credit, then repays its debt.
            balance -= bytes
        }
    }

    internal class PlayerAllowance(config: PerformanceConfig) {
        private val maxBytesPerSecond = config.playerDownloadKiBPerSecond * 1024
        private val minBytesPerSecond = minOf(CLIENT_MIN_BYTES_PER_SECOND, maxBytesPerSecond)
        val bytes = ByteAllowance(PLAYER_BURST_BYTES, minOf(CLIENT_START_BYTES_PER_SECOND, maxBytesPerSecond))
        private var lastProgress = 0L
        private var sent = 0
        private var sentBytes = 0L
        private var acked = 0

        fun recordSent(size: Int, now: Long, alreadyInFlight: Int) {
            if (alreadyInFlight == 0) lastProgress = now
            sent++
            sentBytes += size
        }

        fun recordAck(count: Int, now: Long) {
            if (count <= 0) return
            lastProgress = now
            acked += count
        }

        fun update(now: Long, elapsed: Long, inFlight: Int, serverHealthy: Boolean) {
            if (serverHealthy) {
                val silent = inFlight > 0 && now - lastProgress >= SAMPLE_NANOS
                // ACKs are counts from completed client work, so estimate queue delay
                // from completion rate without assuming FIFO completion or exact ACK bytes.
                val queuedSeconds = inFlight.toDouble() * (elapsed / 1e9) / acked.coerceAtLeast(1)
                val backlogged = inFlight >= 8 && queuedSeconds >= 0.5
                val nextRate = when {
                    silent || backlogged -> {
                        val cut = bytes.rate * 3 / 4
                        val observed = if (acked > 0 && sent > 0) {
                            (acked * (sentBytes.toDouble() / sent) / (elapsed / 1e9) * 1.15).toInt()
                        } else cut
                        minOf(cut, observed).coerceAtLeast(minBytesPerSecond)
                    }
                    sent > 0 && acked > 0 && acked >= sent - maxOf(1, sent / 10) && queuedSeconds < 0.25 ->
                        minOf(maxBytesPerSecond, bytes.rate + RECOVERY_STEP_BYTES_PER_SECOND)
                    else -> bytes.rate
                }
                bytes.updateRate(nextRate, now)
            }
            sent = 0
            sentBytes = 0
            acked = 0
        }
    }

    private class Admission(
        val state: PlayerState,
        val bytes: Int,
        val chunk: Boolean,
        val isCurrent: () -> Boolean,
        val handoff: () -> Boolean,
        val continuation: CancellableContinuation<Boolean>,
    )

    private val waiters = ArrayDeque<Admission>()
    private val cancelledWaiters = ConcurrentLinkedQueue<Admission>()
    private var canTryNewRequests = true
    private val maxBytesPerSecond = config.serverDownloadKiBPerSecond * 1024
    private val packetsPerTick = config.downloadPacketsPerTick
    private val sendNanosPerTick = config.downloadSendBudgetMicros * 1000L
    private val byteAllowance = ByteAllowance(GLOBAL_BURST_BYTES, maxBytesPerSecond)
    private var packetsRemaining = 0
    private var sendNanos = 0L
    private var sampleAt = 0L
    private var ticks = 0
    var tps = 0.0
        private set
    var mspt = 0.0
        private set
    var serverHealthy = true
        private set
    val globalRate get() = byteAllowance.rate

    fun beginTick(now: Long, workNanos: Long, targetNanos: Long): Long? {
        packetsRemaining = packetsPerTick
        sendNanos = 0L
        if (sampleAt == 0L) {
            sampleAt = now
            return null
        }
        ticks++
        val elapsed = now - sampleAt
        if (elapsed < SAMPLE_NANOS) return null

        val cadence = elapsed.toDouble() / ticks
        val target = targetNanos.coerceAtLeast(1)
        val load = workNanos.toDouble() / target
        tps = 1e9 / cadence
        mspt = workNanos / 1e6
        val ceiling = when {
            load >= 1.0 || cadence > target * 1.10 -> maxBytesPerSecond / 4
            load >= 0.9 || cadence > target * 1.05 -> maxBytesPerSecond / 2
            load >= 0.8 -> maxBytesPerSecond * 3 / 4
            else -> maxBytesPerSecond
        }
        serverHealthy = ceiling == maxBytesPerSecond
        byteAllowance.updateRate(minOf(ceiling, byteAllowance.rate + RECOVERY_STEP_BYTES_PER_SECOND), now)
        sampleAt = now
        ticks = 0
        return elapsed
    }

    fun finishSend(startedAt: Long): Long {
        val duration = System.nanoTime() - startedAt
        sendNanos += duration
        return duration
    }

    fun drain() {
        while (true) waiters.remove(cancelledWaiters.poll() ?: break)
        canTryNewRequests = false
        repeat(waiters.size) {
            val request = waiters.removeFirst()
            if (!request.continuation.isActive) return@repeat
            if (!request.isCurrent()) {
                request.continuation.resumeWith(Result.success(false))
                return@repeat
            }

            val blocked = reserve(request.state, request.bytes, request.chunk)
            if (blocked == null) {
                // Send now. Resuming a coroutine alone would defer the handoff to a later pump.
                request.continuation.resumeWith(runCatching(request.handoff))
            } else {
                request.state.telemetry.download.recordBlocked(blocked)
                if (blocked == BlockedBy.GLOBAL_BYTES || blocked == BlockedBy.TICK) {
                    waiters.addFirst(request)
                    return
                }
                waiters.addLast(request)
            }
        }
        // The remaining requests have each exhausted their own allowance for this turn.
        canTryNewRequests = true
    }

    suspend fun awaitSend(
        state: PlayerState,
        bytes: Int,
        chunk: Boolean,
        isCurrent: () -> Boolean,
        handoff: () -> Boolean,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return false
        val blocked = if (waiters.isEmpty() || canTryNewRequests) reserve(state, bytes, chunk) else BlockedBy.TURN
        if (blocked == null) return handoff()
        if (blocked == BlockedBy.GLOBAL_BYTES || blocked == BlockedBy.TICK) canTryNewRequests = false
        state.telemetry.download.recordBlocked(blocked)
        return suspendCancellableCoroutine { continuation ->
            val request = Admission(state, bytes, chunk, isCurrent, handoff, continuation)
            waiters.addLast(request)
            continuation.invokeOnCancellation { cancelledWaiters.add(request) }
        }
    }

    private fun reserve(state: PlayerState, bytes: Int, chunk: Boolean): BlockedBy? {
        if (packetsRemaining <= 0 || sendNanos >= sendNanosPerTick) return BlockedBy.TICK
        val now = System.nanoTime()
        return when {
            !state.downloadAllowance.bytes.canPay(bytes, now) -> BlockedBy.PLAYER_BYTES
            !byteAllowance.canPay(bytes, now) -> BlockedBy.GLOBAL_BYTES
            chunk && !state.downloadLimiter.tryConsume(1.0) -> BlockedBy.CHUNK_RATE
            else -> {
                state.downloadAllowance.bytes.pay(bytes)
                byteAllowance.pay(bytes)
                packetsRemaining--
                null
            }
        }
    }
}
