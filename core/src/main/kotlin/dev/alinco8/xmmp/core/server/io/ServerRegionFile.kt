package dev.alinco8.xmmp.core.server.io

import com.github.luben.zstd.Zstd
import dev.alinco8.xmmp.core.MC_REGION_SIZE
import dev.alinco8.xmmp.core.io.FileChannelPool
import dev.alinco8.xmmp.core.io.PayloadHash
import dev.alinco8.xmmp.core.LOGGER
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.max
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class RegionFile internal constructor(
    private val path: Path,
    private val pool: FileChannelPool,
    private val payloadCache: RegionPayloadCache,
) {
    private val ioMutex = Mutex()
    private var headerLoaded = false
    private var headerReadable = true

    private val maxRevision = AtomicLong(0L)
    private val offset = IntArray(MC_REGION_SIZE * MC_REGION_SIZE)
    private val length = IntArray(MC_REGION_SIZE * MC_REGION_SIZE)
    private val revisions = AtomicLongArray(MC_REGION_SIZE * MC_REGION_SIZE)
    private val used = BitSet().apply { set(0, HEADER_SECTORS) }

    private val pending = ConcurrentHashMap<Int, Pending>()
    private val hashes = AtomicLongArray(MC_REGION_SIZE * MC_REGION_SIZE)
    private var revisionSnapshot: RevisionSnapshot? = null

    internal data class Delta(val chunks: BitSet, val completionRevision: Long)
    private data class RevisionSnapshot(val revision: Long, val chunks: LongArray)

    private data class Pending(val payload: ByteArray, val revision: Long, val hash: Long) {
        override fun equals(other: Any?) =
            other is Pending && revision == other.revision
                    && hash == other.hash && payload.contentEquals(other.payload)

        override fun hashCode() = 31 * hash.hashCode() + revision.hashCode()
    }

    companion object {
        private fun sectors(size: Int) = (size + SECTOR_SIZE - 1) / SECTOR_SIZE

        const val MAGIC = 0x584D5352 // "XMSR"
        const val VERSION = 2

        const val HEADER_SIZE = Int.SIZE_BYTES + Int.SIZE_BYTES +
                MC_REGION_SIZE * MC_REGION_SIZE * (Int.SIZE_BYTES + Int.SIZE_BYTES + Long.SIZE_BYTES + Long.SIZE_BYTES)

        const val SECTOR_SIZE = 4096
        val HEADER_SECTORS = sectors(HEADER_SIZE)
    }

    /**
     * Caller must hold the mutex lock
     */
    private suspend fun ensureHeader() {
        if (headerLoaded) return

        pool.useInIO(path, false) { c ->
            headerReadable = runCatching {
                c == null || loadHeader(c)
            }.getOrElse {
                LOGGER.error("Failed to load region file header from $path", it)
                false
            }
        }
        headerLoaded = true
    }

    private fun loadHeader(c: FileChannel): Boolean {
        val size = c.size()
        val head = ByteBuffer.allocate(HEADER_SECTORS * SECTOR_SIZE)

        if (size == 0L) return true
        if (size < head.capacity() || !c.readFully(head, 0L)) {
            LOGGER.warn(
                "Region file {} is too small to contain a valid header, reinitializing",
                path
            )

            return false
        }
        head.flip()

        if (head.getInt() != MAGIC) {
            LOGGER.warn(
                "Region file {} has invalid magic number, reinitializing",
                path
            )
            return false
        }
        if (head.getInt() != VERSION) {
            LOGGER.warn(
                "Region file {} has invalid version number, reinitializing",
                path
            )
            return false
        }

        var headerMax = 0L
        for (i in 0 until MC_REGION_SIZE * MC_REGION_SIZE) {
            val offset = head.getInt()
            val len = head.getInt()
            val revision = head.getLong()
            val hash = head.getLong()

            this.offset[i] = offset
            this.length[i] = len
            this.revisions.set(i, revision)
            this.hashes.set(i, hash)

            if (offset != 0) used.set(offset, offset + sectors(len))

            if (revision > headerMax) headerMax = revision
        }

        this.maxRevision.updateAndGet { it.coerceAtLeast(headerMax) }
        return true
    }

    private fun index(localChunkX: Int, localChunkZ: Int) =
        localChunkX * MC_REGION_SIZE + localChunkZ

    suspend fun regionRevision(): Long? {
        cachedRegionRevision()?.let { return it }
        return ioMutex.withLock {
            ensureHeader()
            cachedRegionRevision()
        }
    }

    fun cachedRegionRevision() = maxRevision.get().takeIf { it != 0L }

    private fun isMissing(index: Int) = revisions.get(index) == 0L && !pending.containsKey(index)

    internal suspend fun missingChunks(): BitSet = ioMutex.withLock {
        ensureHeader()
        if (!headerReadable) throw IOException("Cannot import into unreadable XMMP region: $path")
        BitSet(revisions.length()).apply {
            for (index in 0 until revisions.length()) if (isMissing(index)) set(index)
        }
    }

    internal suspend fun fillMissing(payloads: Map<Int, ByteArray>): BitSet = ioMutex.withLock {
        ensureHeader()
        if (!headerReadable) throw IOException("Cannot import into unreadable XMMP region: $path")
        BitSet(revisions.length()).apply {
            for ((index, payload) in payloads) {
                require(index in 0 until revisions.length())
                // Recheck after decoding: a player may have uploaded this chunk meanwhile.
                if (!isMissing(index)) continue
                storePending(index, payload, PayloadHash.of(payload))
                set(index)
            }
        }
    }

    private suspend fun snapshot(): RevisionSnapshot? = ioMutex.withLock {
        ensureHeader()
        val revision = maxRevision.get()
        if (revision == 0L) return@withLock null
        revisionSnapshot?.takeIf { it.revision == revision }?.let { return@withLock it }
        val chunks = LongArray(revisions.length()) { index -> pending[index]?.revision ?: revisions.get(index) }
        RevisionSnapshot(revision, chunks).also { revisionSnapshot = it }
    }

    internal suspend fun deltaSince(cursor: Long): Delta? {
        val snapshot = snapshot() ?: return null
        // Fix 2 edge cursors exceed the raw revision and must not skip missing tiles.
        val previous = cursor.takeIf { it in 0..snapshot.revision } ?: 0L
        val chunks = BitSet(snapshot.chunks.size)
        for (index in snapshot.chunks.indices) {
            if (snapshot.chunks[index] > previous) chunks.set(index)
        }
        return Delta(chunks, snapshot.revision)
    }

    suspend fun chunkRevision(localChunkX: Int, localChunkZ: Int): Long? {
        val idx = index(localChunkX, localChunkZ)
        pending[idx]?.let { return it.revision }

        ioMutex.withLock {
            ensureHeader()
            return revisions.get(idx).takeIf { it != 0L }
        }
    }

    suspend fun readChunkWithRevision(localChunkX: Int, localChunkZ: Int): Pair<ByteArray, Long>? {
        val idx = index(localChunkX, localChunkZ)
        pending[idx]?.let { return it.payload to it.revision }

        return ioMutex.withLock {
            ensureHeader()
            pending[idx]?.let { return@withLock it.payload to it.revision }

            val rev = revisions.get(idx).takeIf { it != 0L } ?: return@withLock null
            val payload = payloadCache.get(path, idx, rev) ?: run {
                val data = readFromDisk(idx) ?: return@withLock null
                payloadCache.put(path, idx, rev, data)
                data
            }

            payload to rev
        }
    }

    private suspend fun readFromDisk(idx: Int): ByteArray? {
        val off = offset[idx]
        if (off == 0) return null
        val len = length[idx]

        return pool.useInIO(path, false) { c ->
            if (c == null) return@useInIO null

            val buf = ByteBuffer.allocate(len)
            if (!c.readFully(buf, off.toLong() * SECTOR_SIZE)) return@useInIO null

            runCatching {
                val compressed = buf.array()
                val size = Zstd.getFrameContentSize(compressed)
                if (size !in 0 until Int.MAX_VALUE) return@useInIO null

                Zstd.decompress(compressed, size.toInt())
            }.getOrNull()
        }
    }

    suspend fun writeChunk(localChunkX: Int, localChunkZ: Int, payload: ByteArray): Long? {
        val idx = index(localChunkX, localChunkZ)
        val hash = PayloadHash.of(payload)
        return ioMutex.withLock {
            ensureHeader()
            val storedHash = pending[idx]?.hash ?: hashes.get(idx)
            if (storedHash == hash) return@withLock null

            storePending(idx, payload, hash)
        }
    }

    private fun storePending(index: Int, payload: ByteArray, hash: Long): Long {
        val revision = max(System.currentTimeMillis(), maxRevision.get() + 1)
        pending[index] = Pending(payload, revision, hash)
        maxRevision.set(revision)
        return revision
    }

    suspend fun flush() {
        if (pending.isEmpty()) return

        ioMutex.withLock {
            ensureHeader()

            val batch = pending.toMap()
            if (batch.isEmpty()) return

            pool.useInIO(path, true) { c -> commit(c!!, batch) }
            batch.forEach { (idx, p) -> pending.remove(idx, p) }
        }
    }

    private fun commit(c: FileChannel, batch: Map<Int, Pending>) {
        val toFree = ArrayList<Pair<Int, Int>>()

        for ((idx, p) in batch) {
            val compressed = Zstd.compress(p.payload, 3)
            val need = sectors(compressed.size)
            val newOff = allocate(need)

            c.writeFully(ByteBuffer.wrap(compressed), newOff.toLong() * SECTOR_SIZE)

            if (offset[idx] != 0) toFree.add(offset[idx] to sectors(length[idx]))
            offset[idx] = newOff
            length[idx] = compressed.size
            revisions.set(idx, p.revision)
            hashes.set(idx, p.hash)
        }

        c.force(false)
        writeHeader(c)
        c.force(false)

        for ((off, len) in toFree) used.clear(off, off + len)
    }

    private fun allocate(need: Int): Int {
        var start = HEADER_SECTORS
        while (true) {
            val s = used.nextClearBit(start)
            val e = used.nextSetBit(s)
            if (e == -1 || e - s >= need) {
                used.set(s, s + need)
                return s
            }
            start = e
        }
    }

    private fun writeHeader(c: FileChannel) {
        val buf = ByteBuffer.allocate(HEADER_SECTORS * SECTOR_SIZE)
        buf.putInt(MAGIC)
        buf.putInt(VERSION)

        for (i in 0 until MC_REGION_SIZE * MC_REGION_SIZE) {
            buf.putInt(offset[i])
            buf.putInt(length[i])
            buf.putLong(revisions.get(i))
            buf.putLong(hashes.get(i))
        }

        buf.clear()
        c.writeFully(buf, 0L)
    }
}

private fun FileChannel.readFully(buf: ByteBuffer, position: Long): Boolean {
    var pos = position
    while (buf.hasRemaining()) {
        val n = read(buf, pos)
        if (n < 0) return false
        pos += n
    }

    return true
}

private fun FileChannel.writeFully(buf: ByteBuffer, position: Long) {
    var pos = position
    while (buf.hasRemaining()) {
        pos += write(buf, pos)
    }
}
