package dev.alinco8.xmmp.core.server

internal class SyncTelemetry {
    val download = Download()
    val upload = Upload()

    enum class BlockedBy(val field: String) {
        TURN("turn"),
        TICK("tick"),
        PLAYER_BYTES("player_bytes"),
        GLOBAL_BYTES("global_bytes"),
        CHUNK_RATE("chunk_rate"),
    }

    class Download {
        private val waits = LongArray(BlockedBy.entries.size)
        private var batches = 0L
        private var batchItems = 0L
        private var selectionNanos = 0L
        private var prefetchNanos = 0L
        private var readNanos = 0L
        private var prefetchWaitNanos = 0L
        private var readyBatches = 0L
        private var handoffNanos = 0L
        private var retries = 0L
        private var creditWaitSince: Long? = null
        private var creditWaitNanos = 0L
        val hasActivity get() = batches > 0 || creditWaitSince != null ||
                creditWaitNanos > 0L || waits.any { it > 0L }

        fun recordBatch(items: Int, selection: Long, prefetch: Long, read: Long, wait: Long, alreadyReady: Boolean) {
            batches++
            batchItems += items
            selectionNanos += selection
            prefetchNanos += prefetch
            readNanos += read
            prefetchWaitNanos += wait
            if (alreadyReady) readyBatches++
        }

        fun recordHandoff(nanos: Long, sent: Boolean) {
            handoffNanos += nanos
            if (!sent) retries++
        }

        fun recordBlocked(reason: BlockedBy) {
            waits[reason.ordinal]++
        }

        fun waitForCredit(now: Long) {
            if (creditWaitSince == null) creditWaitSince = now
        }

        fun resumeFromCredit(now: Long) {
            val since = creditWaitSince ?: return
            creditWaitNanos += now - since
            creditWaitSince = null
        }

        fun drainReport(now: Long): String {
            if (creditWaitSince != null) {
                resumeFromCredit(now)
                waitForCredit(now)
            }
            val report = buildString {
                append("batches=$batches batch_items=$batchItems select_ms=${selectionNanos / NANOS_PER_MS}")
                append(" prefetch_ms=${prefetchNanos / NANOS_PER_MS} read_ms=${readNanos / NANOS_PER_MS}")
                append(" io_dispatch_ms=${(prefetchNanos - readNanos) / NANOS_PER_MS}")
                append(" prefetch_wait_ms=${prefetchWaitNanos / NANOS_PER_MS} ready_batches=$readyBatches")
                append(" handoff_ms=${handoffNanos / NANOS_PER_MS} retries=$retries credit_wait_ms=${creditWaitNanos / NANOS_PER_MS}")
                for (reason in BlockedBy.entries) append(" blocked_${reason.field}=${waits[reason.ordinal]}")
            }
            waits.fill(0L)
            batches = 0
            batchItems = 0
            selectionNanos = 0
            prefetchNanos = 0
            readNanos = 0
            prefetchWaitNanos = 0
            readyBatches = 0
            handoffNanos = 0
            retries = 0
            creditWaitNanos = 0
            return report
        }
    }

    class Upload {
        var pending = 0
            private set
        private var peakPending = 0
        private var received = 0L
        private var bytes = 0L
        private var processed = 0L
        private var invalid = 0L
        private var staged = 0L
        private var limitNanos = 0L
        private var validateNanos = 0L
        private var storeNanos = 0L

        fun recordReceived(size: Int) {
            received++
            bytes += size
            pending++
            peakPending = maxOf(peakPending, pending)
        }

        fun recordProcessed(items: Int, rejected: Int, changed: Int, limit: Long, validate: Long, store: Long) {
            pending -= items
            processed += items
            invalid += rejected
            staged += changed
            limitNanos += limit
            validateNanos += validate
            storeNanos += store
        }

        fun drainReport(): String? {
            if (received == 0L && processed == 0L && pending == 0) return null
            val report = "received=$received payload_KiB=${bytes / 1024} processed=$processed invalid=$invalid" +
                    " staged=$staged pending=$pending peak_pending=$peakPending" +
                    " limit_wait_ms=${limitNanos / NANOS_PER_MS} validate_ms=${validateNanos / NANOS_PER_MS}" +
                    " stage_round_trip_ms=${storeNanos / NANOS_PER_MS}"
            received = 0
            bytes = 0
            processed = 0
            invalid = 0
            staged = 0
            peakPending = pending
            limitNanos = 0
            validateNanos = 0
            storeNanos = 0
            return report
        }
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
