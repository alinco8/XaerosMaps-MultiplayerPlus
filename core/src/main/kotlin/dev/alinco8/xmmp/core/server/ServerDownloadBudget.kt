package dev.alinco8.xmmp.core.server

import dev.alinco8.xmmp.core.server.SyncTelemetry.BlockedBy
import kotlinx.coroutines.yield

internal class ServerDownloadBudget {
    companion object {
        const val PREFETCH_CHUNKS = 8
        const val PLAYER_BYTES_PER_SECOND = 512 * 1024
        const val GLOBAL_BYTES_PER_SECOND = 1024 * 1024
        private const val PLAYER_BURST_BYTES = 32 * 1024
        private const val GLOBAL_BURST_BYTES = 64 * 1024
        private const val PACKETS_PER_TICK = 16
        private const val SEND_NANOS_PER_TICK = 1_000_000L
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

    internal class PlayerAllowance {
        val bytes = ByteAllowance(PLAYER_BURST_BYTES, CLIENT_START_BYTES_PER_SECOND)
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
                        minOf(cut, observed).coerceAtLeast(CLIENT_MIN_BYTES_PER_SECOND)
                    }
                    sent > 0 && acked > 0 && acked >= sent - maxOf(1, sent / 10) && queuedSeconds < 0.25 ->
                        minOf(PLAYER_BYTES_PER_SECOND, bytes.rate + RECOVERY_STEP_BYTES_PER_SECOND)
                    else -> bytes.rate
                }
                bytes.updateRate(nextRate, now)
            }
            sent = 0
            sentBytes = 0
            acked = 0
        }
    }

    private class Admission
    private val waiters = ArrayDeque<Admission>()
    private val byteAllowance = ByteAllowance(GLOBAL_BURST_BYTES, GLOBAL_BYTES_PER_SECOND)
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
        packetsRemaining = PACKETS_PER_TICK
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
            load >= 1.0 || cadence > target * 1.10 -> GLOBAL_BYTES_PER_SECOND / 4
            load >= 0.9 || cadence > target * 1.05 -> GLOBAL_BYTES_PER_SECOND / 2
            load >= 0.8 -> GLOBAL_BYTES_PER_SECOND * 3 / 4
            else -> GLOBAL_BYTES_PER_SECOND
        }
        serverHealthy = ceiling == GLOBAL_BYTES_PER_SECOND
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

    suspend fun awaitSend(state: PlayerState, bytes: Int, chunk: Boolean, isCurrent: () -> Boolean): Boolean {
        val request = Admission()
        waiters.addLast(request)
        try {
            while (isCurrent()) {
                val blocked = when {
                    waiters.first() !== request -> BlockedBy.TURN
                    packetsRemaining <= 0 || sendNanos >= SEND_NANOS_PER_TICK -> BlockedBy.TICK
                    else -> {
                        val now = System.nanoTime()
                        when {
                            !state.downloadAllowance.bytes.canPay(bytes, now) -> {
                                waiters.addLast(waiters.removeFirst())
                                BlockedBy.PLAYER_BYTES
                            }
                            !byteAllowance.canPay(bytes, now) -> BlockedBy.GLOBAL_BYTES
                            chunk && !state.downloadLimiter.tryConsume(1.0) -> {
                                waiters.addLast(waiters.removeFirst())
                                BlockedBy.CHUNK_RATE
                            }
                            else -> {
                                // Admission and the send attempt run consecutively on the tick thread.
                                state.downloadAllowance.bytes.pay(bytes)
                                byteAllowance.pay(bytes)
                                packetsRemaining--
                                waiters.removeFirst()
                                return true
                            }
                        }
                    }
                }
                state.telemetry.download.recordBlocked(blocked)
                yield()
            }
            return false
        } finally {
            waiters.remove(request)
        }
    }
}
