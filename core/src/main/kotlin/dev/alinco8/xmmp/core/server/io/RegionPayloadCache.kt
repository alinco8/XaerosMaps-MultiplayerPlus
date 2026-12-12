package dev.alinco8.xmmp.core.server.io

import java.nio.file.Path

internal class RegionPayloadCache {
    private data class Key(val file: Path, val index: Int)
    private data class Entry(val revision: Long, val payload: ByteArray)

    private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)
    private var bytes = 0

    @Synchronized
    fun get(file: Path, index: Int, revision: Long): ByteArray? =
        entries[Key(file, index)]?.takeIf { it.revision == revision }?.payload

    @Synchronized
    fun put(file: Path, index: Int, revision: Long, payload: ByteArray) {
        if (payload.size > MAX_BYTES) return
        val replaced = entries.put(Key(file, index), Entry(revision, payload))
        bytes += payload.size - (replaced?.payload?.size ?: 0)
        val oldest = entries.values.iterator()
        while (bytes > MAX_BYTES || entries.size > MAX_ENTRIES) {
            bytes -= oldest.next().payload.size
            oldest.remove()
        }
    }

    private companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
        const val MAX_ENTRIES = 2048
    }
}
