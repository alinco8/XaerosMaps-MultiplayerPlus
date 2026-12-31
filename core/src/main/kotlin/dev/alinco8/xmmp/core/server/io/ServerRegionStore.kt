package dev.alinco8.xmmp.core.server.io

import dev.alinco8.xmmp.core.ChunkKey
import dev.alinco8.xmmp.core.RegionKey
import dev.alinco8.xmmp.core.io.FileChannelPool
import dev.alinco8.xmmp.core.LOGGER
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.name

class ServerRegionStore internal constructor(
    private val pool: FileChannelPool,
    private val directory: Path,
    private val payloadCache: RegionPayloadCache,
) {
    private val regions = ConcurrentHashMap<RegionKey, RegionFile>()

    companion object {
        const val FILE_EXT = "xmsr"
    }

    private fun regionReadonly(key: ChunkKey) = regionReadonly(key.toRegion())

    fun regionReadonly(key: RegionKey): RegionFile? {
        regions[key]?.let { return it }

        val path = directory.resolve("r.${key.x}.${key.z}.$FILE_EXT")
        if (!Files.exists(path)) {
            return null
        }

        return regions.computeIfAbsent(key) {
            RegionFile(path, pool, payloadCache)
        }
    }

    fun region(key: ChunkKey) =
        region(key.toRegion())

    internal fun region(key: RegionKey) = regions.computeIfAbsent(key) {
        RegionFile(directory.resolve("r.${key.x}.${key.z}.$FILE_EXT"), pool, payloadCache)
    }

    private val fileNamePattern = Regex("""r\.(-?\d+)\.(-?\d+)\.$FILE_EXT""")

    // Called on the IO dispatcher.
    internal suspend fun listRegionRevisions(): Map<RegionKey, Long> {
        val paths =
            if (Files.exists(directory)) Files.list(directory).use { it.toList() }
            else emptyList()

        return buildMap {
            for (path in paths) {
                val match = fileNamePattern.matchEntire(path.name) ?: continue
                val key = RegionKey(
                    match.groupValues[1].toIntOrNull() ?: continue,
                    match.groupValues[2].toIntOrNull() ?: continue,
                )
                val offered = try {
                    region(key).regionRevision()
                } catch (e: IOException) {
                    LOGGER.warn("Failed to read region revision for $path, skipping", e)
                    continue
                }

                if (offered != null) put(key, offered)
            }

            for ((key, region) in regions) {
                if (key in this) continue
                region.cachedRegionRevision()?.let { put(key, it) }
            }
        }
    }

    suspend fun chunkRevision(pos: ChunkKey) = regionReadonly(pos)
        ?.chunkRevision(pos.localX(), pos.localZ())

    suspend fun readChunkWithRevision(pos: ChunkKey) = regionReadonly(pos)
        ?.readChunkWithRevision(pos.localX(), pos.localZ())

    suspend fun writeChunk(pos: ChunkKey, payload: ByteArray) = region(pos)
        .writeChunk(pos.localX(), pos.localZ(), payload)

    suspend fun flush() = regions.values.forEach { it.flush() }
}
