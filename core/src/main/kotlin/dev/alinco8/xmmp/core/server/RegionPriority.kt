package dev.alinco8.xmmp.core.server

import dev.alinco8.xmmp.core.ChunkKey
import dev.alinco8.xmmp.core.MC_REGION_SIZE
import dev.alinco8.xmmp.core.RegionKey

internal class RegionPriority(
    private val playerPosition: ChunkKey?,
    private val nearbyPlayers: Map<RegionKey, Double>,
) {
    fun score(region: RegionKey): Double {
        val ownDistance = region.distanceSquaredTo(playerPosition)
        if (ownDistance <= NEAR_DISTANCE_SQUARED) return ownDistance
        nearbyPlayers[region]?.let { return TIER_WIDTH + it }
        return 2 * TIER_WIDTH + ownDistance
    }

    companion object {
        // A region is nearby if it comes within 512 blocks (32 chunks) of the player.
        private const val NEAR_DISTANCE = MC_REGION_SIZE
        private const val NEAR_DISTANCE_SQUARED = NEAR_DISTANCE * NEAR_DISTANCE.toDouble()
        private const val TIER_WIDTH = NEAR_DISTANCE_SQUARED + 1

        fun nearbyRegions(positions: Iterable<ChunkKey>): Map<RegionKey, Double> = buildMap {
            for (position in positions) {
                val here = position.toRegion()
                for (x in here.x - 1..here.x + 1) {
                    for (z in here.z - 1..here.z + 1) {
                        val region = RegionKey(x, z)
                        val distance = region.distanceSquaredTo(position)
                        if (distance <= NEAR_DISTANCE_SQUARED &&
                            distance < (get(region) ?: Double.POSITIVE_INFINITY)) {
                            put(region, distance)
                        }
                    }
                }
            }
        }
    }
}

private fun RegionKey.distanceSquaredTo(position: ChunkKey?): Double {
    val p = position ?: return Double.POSITIVE_INFINITY
    val x = this.x.toDouble() * 32
    val z = this.z.toDouble() * 32
    val dx = maxOf(x - p.globalX, p.globalX - (x + 31), 0.0)
    val dz = maxOf(z - p.globalZ, p.globalZ - (z + 31), 0.0)
    return dx * dx + dz * dz
}
