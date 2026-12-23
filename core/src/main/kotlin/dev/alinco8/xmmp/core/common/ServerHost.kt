package dev.alinco8.xmmp.core.common

import dev.alinco8.xmmp.core.ResourceId
import dev.alinco8.xmmp.core.ChunkKey
import dev.alinco8.xmmp.core.network.XMMPPacket
import java.util.UUID

interface ServerHost {
    fun <T : XMMPPacket<T>> sendToPlayer(playerId: UUID, packet: T): Boolean

    /** Validates only the payload, without accessing server-thread state. */
    suspend fun validateChunkBytes(chunkBytes: ByteArray): Boolean

    fun listPlayers(): List<UUID>

    fun getDimension(playerId: UUID): ResourceId?
    fun getPlayerChunkPosition(playerId: UUID): ChunkKey? = null
    fun getAverageTickWorkNanos(): Long = 0L
    fun getTargetTickNanos(): Long = 50_000_000L
    fun disconnectPlayer(playerId: UUID, reason: String)

    fun onDimensionChanged(playerId: UUID, dimension: ResourceId) {}
}
