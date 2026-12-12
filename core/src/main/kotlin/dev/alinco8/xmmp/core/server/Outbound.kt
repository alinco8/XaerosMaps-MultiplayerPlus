package dev.alinco8.xmmp.core.server

import dev.alinco8.xmmp.core.ChunkKey
import dev.alinco8.xmmp.core.MC_REGION_SIZE
import dev.alinco8.xmmp.core.RegionKey
import dev.alinco8.xmmp.core.SyncLayer
import java.util.BitSet
import kotlinx.coroutines.channels.Channel

class Outbound {
    sealed interface Item
    data class Chunk(
        val layer: SyncLayer,
        val pos: ChunkKey,
        internal val epoch: Long,
        internal val blocksCompletion: Boolean,
    ) : Item
    data class Done(val layer: SyncLayer, val region: RegionKey, val revision: Long, val syncId: Int) : Item
    class Scan internal constructor(internal val epoch: Long, internal val layer: SyncLayer, internal val region: RegionKey)

    private data class GroupKey(val layer: SyncLayer, val region: RegionKey)
    private class Group(val key: GroupKey) {
        val pending = BitSet(MC_REGION_SIZE * MC_REGION_SIZE)
        val scanPending = BitSet(MC_REGION_SIZE * MC_REGION_SIZE)
        val live = BitSet(MC_REGION_SIZE * MC_REGION_SIZE)
        var scans = 0
        var scanPrefetched = 0
        var done: Done? = null
    }

    private val groups = LinkedHashMap<GroupKey, Group>()
    private val ready = LinkedHashSet<GroupKey>()
    private val wakeup = Channel<Unit>(Channel.CONFLATED)
    private var epoch = 0L
    private var queued = 0
    private var completions = 0
    private var priority = RegionPriority(null, emptyMap())
    private var selected: Group? = null
    private var liveSlots = 0
    private var servedScan = false
    private var dataBatches = 0L

    private fun group(layer: SyncLayer, region: RegionKey): Group {
        val key = GroupKey(layer, region)
        return groups.getOrPut(key) { Group(key) }
    }

    private fun updateReady(group: Group) {
        if (group.done != null && group.scans == 0 && group.scanPrefetched == 0 && group.scanPending.isEmpty)
            ready.add(group.key)
        else ready.remove(group.key)
    }

    @Synchronized
    fun beginScan(layer: SyncLayer, region: RegionKey): Scan {
        val group = group(layer, region)
        group.scans++
        updateReady(group)
        return Scan(epoch, layer, region)
    }

    @Synchronized
    fun finishScan(scan: Scan, delta: BitSet?, completion: Done?) {
        if (scan.epoch != epoch) return
        val group = groups[GroupKey(scan.layer, scan.region)] ?: return
        check(group.scans > 0)
        group.scans--
        if (delta != null) {
            val before = group.pending.cardinality()
            group.pending.or(delta)
            group.scanPending.or(delta)
            queued += group.pending.cardinality() - before
        }
        if (completion != null && (group.done?.revision ?: Long.MIN_VALUE) <= completion.revision) {
            if (group.done == null) completions++
            group.done = completion
        }
        updateReady(group)
        cleanup(group)
        wakeup.trySend(Unit)
    }

    @Synchronized
    fun enqueueLiveChunk(layer: SyncLayer, pos: ChunkKey) {
        val group = group(layer, pos.toRegion())
        val index = pos.localX() * MC_REGION_SIZE + pos.localZ()
        if (!group.pending[index]) {
            group.pending.set(index)
            queued++
        }
        group.live.set(index)
        wakeup.trySend(Unit)
    }

    @Synchronized
    internal fun enqueueGeneratedRegion(layer: SyncLayer, region: RegionKey, chunks: BitSet) {
        if (chunks.isEmpty) return
        val group = group(layer, region)
        val before = group.pending.cardinality()
        group.pending.or(chunks)
        queued += group.pending.cardinality() - before
        wakeup.trySend(Unit)
    }

    @Synchronized
    internal fun beginBatch(priority: RegionPriority) {
        this.priority = priority
        selected = null
        liveSlots = 2
        servedScan = false
    }

    private fun chooseGroup(): Group? {
        var bestScan: Group? = null
        var bestLiveOnly: Group? = null
        var scanScore = Double.POSITIVE_INFINITY
        var liveScore = Double.POSITIVE_INFINITY
        for (group in groups.values) {
            if (group.pending.isEmpty) continue
            val score = priority.score(group.key.region)
            if (group.scanPending.isEmpty) {
                if (bestLiveOnly == null || score < liveScore) {
                    bestLiveOnly = group
                    liveScore = score
                }
            } else if (bestScan == null || score < scanScore) {
                bestScan = group
                scanScore = score
            }
        }
        // Live-only regions have a reserved turn, even during long catch-up downloads.
        return if ((dataBatches + 1) % 4 == 0L) bestLiveOnly ?: bestScan
        else bestScan ?: bestLiveOnly
    }

    @Synchronized
    fun poll(): Item? {
        val readyIterator = ready.iterator()
        if (readyIterator.hasNext()) {
            val key = readyIterator.next()
            readyIterator.remove()
            val group = groups.getValue(key)
            val done = checkNotNull(group.done)
            group.done = null
            completions--
            cleanup(group)
            return done
        }

        // Limit payload reads to one region and layer per batch.
        val group = selected ?: (chooseGroup() ?: return null).also {
            selected = it
            dataBatches++
        }
        var index = -1
        if (liveSlots > 0 && (servedScan || group.scanPending.isEmpty)) {
            index = group.live.nextSetBit(0)
            if (index >= 0) liveSlots--
        }
        if (index < 0) index = group.scanPending.nextSetBit(0)
        if (index < 0) index = group.pending.nextSetBit(0)
        if (index < 0) return null

        val blocksCompletion = group.scanPending[index]
        group.pending.clear(index)
        group.live.clear(index)
        if (blocksCompletion) {
            servedScan = true
            group.scanPending.clear(index)
            group.scanPrefetched++
        }
        queued--
        updateReady(group)
        cleanup(group)
        return Chunk(
            group.key.layer,
            ChunkKey.fromLocal(group.key.region, index / MC_REGION_SIZE, index % MC_REGION_SIZE),
            epoch,
            blocksCompletion,
        )
    }

    @Synchronized
    fun releasePrefetch(chunk: Chunk) {
        if (chunk.epoch != epoch || !chunk.blocksCompletion) return
        val group = groups.getValue(GroupKey(chunk.layer, chunk.pos.toRegion()))
        check(group.scanPrefetched > 0)
        group.scanPrefetched--
        updateReady(group)
        cleanup(group)
        wakeup.trySend(Unit)
    }

    private fun cleanup(group: Group) {
        if (group.scans == 0 && group.scanPrefetched == 0 && group.pending.isEmpty && group.done == null) {
            groups.remove(group.key)
            ready.remove(group.key)
        }
    }

    @Synchronized
    fun size() = queued + completions

    @Synchronized
    fun clear() {
        epoch++
        groups.clear()
        ready.clear()
        queued = 0
        completions = 0
        selected = null
    }

    fun signal() = wakeup.trySend(Unit)
    suspend fun awaitSignal() = wakeup.receive()
}
