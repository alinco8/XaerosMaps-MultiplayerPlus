package dev.alinco8.xmmp.core.server

import dev.alinco8.xmmp.core.LOGGER
import dev.alinco8.xmmp.core.RegionKey
import dev.alinco8.xmmp.core.common.ServerHost
import dev.alinco8.xmmp.core.server.io.ServerRegionStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal class UnifiedSurfaceImport(
    private val xmmpDir: Path,
    private val host: ServerHost,
    private val io: CoroutineDispatcher,
) {
    private val requestFile = xmmpDir.resolve("import-unified-surface.txt")
    private val sourceDir = xmmpDir.resolveSibling("unified_xaero_worldmap")
        .resolve("generated/v2/minecraft+overworld/surface")

    suspend fun run(
        getStore: () -> ServerRegionStore,
        publish: (RegionKey, BitSet) -> Unit,
    ) {
        val request = withContext(io) {
            if (Files.isRegularFile(requestFile)) Files.newBufferedReader(requestFile).use { it.readLine()?.trim() }
            else null
        } ?: return
        val sources = withContext(io) { sourcesFor(request) }
        require(sources.isNotEmpty()) { "No rendered Unified surface regions found for request '$request'" }

        LOGGER.info("XMMP Unified import started: {} rendered regions, fill only", sources.size)
        val store = getStore()
        var added = 0L
        var rejected = 0L
        var failed = 0
        for ((key, path) in sources) {
            while (host.getAverageTickWorkNanos() >= 40_000_000L) delay(2.seconds)
            val (inserted, rejectedHere) = try {
                withContext(io) {
                    val region = store.region(key)
                    val missing = region.missingChunks()
                    if (missing.isEmpty) return@withContext BitSet() to 0
                    val decoded = host.readUnifiedSurface(path, missing)
                    val addedHere = region.fillMissing(decoded.payloads)
                    if (!addedHere.isEmpty) region.flush()
                    addedHere to decoded.rejected
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                LOGGER.warn("XMMP Unified import skipped region {}", key, e)
                delay(2.seconds)
                continue
            }
            val count = inserted.cardinality()
            added += count
            rejected += rejectedHere
            if (sources.size == 1 || count > 0 || rejectedHere > 0)
                LOGGER.info("XMMP Unified import region {}: added={}, rejected={}", key, count, rejectedHere)
            if (count > 0) publish(key, inserted)
            delay(2.seconds)
        }
        LOGGER.info("XMMP Unified import finished: added={}, rejected={}, failed_regions={}", added, rejected, failed)
        if (failed == 0) {
            withContext(io) {
                // Keep the submitted request as a record. Incomplete runs can be retried on restart.
                if (Files.isRegularFile(requestFile) &&
                    Files.newBufferedReader(requestFile).use { it.readLine()?.trim() } == request) {
                    Files.move(requestFile, requestFile.resolveSibling("import-unified-surface-${System.currentTimeMillis()}.done"))
                }
            }
        }
    }

    private fun sourcesFor(request: String): List<Pair<RegionKey, Path>> {
        if (request != "all") {
            val parts = request.split(Regex("""\s+"""))
            require(parts.size == 2) { "Expected 'all' or two region coordinates" }
            val x = parts[0].toInt()
            val z = parts[1].toInt()
            require(x in -60_000..60_000 && z in -60_000..60_000)
            val path = sourceDir.resolve("${x}_${z}.uxr")
            return if (Files.isRegularFile(path)) listOf(RegionKey(x, z) to path) else emptyList()
        }
        if (!Files.isDirectory(sourceDir)) return emptyList()
        val name = Regex("""(-?\d+)_(-?\d+)\.uxr""")
        return Files.list(sourceDir).use { paths ->
            paths.iterator().asSequence().mapNotNull { path ->
                val match = name.matchEntire(path.fileName.toString()) ?: return@mapNotNull null
                val x = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val z = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
                if (x !in -60_000..60_000 || z !in -60_000..60_000 || !Files.isRegularFile(path)) return@mapNotNull null
                RegionKey(x, z) to path
            }.sortedWith(compareBy<Pair<RegionKey, Path>> { (key, _) ->
                key.x.toLong() * key.x + key.z.toLong() * key.z
            }.thenBy { it.first.x }.thenBy { it.first.z }).toList()
        }
    }
}
