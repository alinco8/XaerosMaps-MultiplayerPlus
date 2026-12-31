package dev.alinco8.xmmp.core

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable

class TickDispatcher : CoroutineDispatcher() {
    private val lock = Any()
    private var queue = ArrayDeque<Runnable>()
    private var spare = ArrayDeque<Runnable>()
    private var pumping = false
    @Volatile
    private var isClosed = false

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        synchronized(lock) {
            if (!isClosed) queue.addLast(block)
        }
    }

    fun pump() {
        val batch = synchronized(lock) {
            if (isClosed || queue.isEmpty() || pumping) return
            pumping = true
            queue.also {
                queue = spare
                spare = it
            }
        }
        try {
            while (!isClosed && batch.isNotEmpty()) batch.removeFirst().run()
        } finally {
            synchronized(lock) {
                if (isClosed) {
                    batch.clear()
                } else if (batch.isNotEmpty()) {
                    // The pump aborted on an exception. Retry older tasks first next time.
                    batch.addAll(queue)
                    queue.clear()
                    spare = queue
                    queue = batch
                }
                pumping = false
            }
        }
    }

    fun close() {
        synchronized(lock) {
            isClosed = true
            queue.clear()
        }
    }
}
