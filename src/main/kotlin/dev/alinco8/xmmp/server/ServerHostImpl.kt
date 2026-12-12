package dev.alinco8.xmmp.server

import dev.alinco8.xmmp.core.ChunkKey
import dev.alinco8.xmmp.core.common.ServerHost
import dev.alinco8.xmmp.core.network.XMMPPacket
import dev.alinco8.xmmp.id
import dev.alinco8.xmmp.io.TilePayloadCodec
import dev.alinco8.xmmp.server.network.ServerPacketSender
import io.netty.buffer.Unpooled
//? if >=26.2 {
/*import java.io.IOException
import java.nio.file.Path
import java.util.BitSet
*///? }
import java.util.UUID
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer

class ServerHostImpl(private val server: MinecraftServer) : ServerHost {
    override fun <T : XMMPPacket<T>> sendToPlayer(
        playerId: UUID,
        packet: T,
    ) = server.playerList.getPlayer(playerId)?.let {
        ServerPacketSender.sendToPlayer(it, packet)
    } ?: false

    override suspend fun validateChunkBytes(chunkBytes: ByteArray): Boolean {
        val buffer = Unpooled.wrappedBuffer(chunkBytes)
        return try {
            TilePayloadCodec.decode(buffer) != null
        } catch (_: Exception) {
            false
        } finally {
            buffer.release()
        }
    }

    override fun listPlayers() = server.playerList.players.map { it.uuid }

    override fun getDimension(playerId: UUID) =
        server.playerList.getPlayer(playerId)?.level()?.dimension()?.id()

    override fun getPlayerChunkPosition(playerId: UUID): ChunkKey? =
        server.playerList.getPlayer(playerId)?.blockPosition()?.let { ChunkKey(it.x shr 4, it.z shr 4) }

    //? if >=1.20.5 {
    override fun getAverageTickWorkNanos() = server.getAverageTickTimeNanos()

    override fun getTargetTickNanos() = server.tickRateManager().nanosecondsPerTick()
    //? } else {
    /*override fun getAverageTickWorkNanos() = (server.averageTickTime * 1_000_000L).toLong()
    *///? }

    //? if >=26.2 {
    /*override fun readUnifiedSurface(path: Path, missing: BitSet): ServerHost.GeneratedSurface {
        try {
            return UnifiedSurfaceReader.read(path, missing)
        } catch (e: LinkageError) {
            throw IOException("A compatible Unified Xaero Worldmap installation is required", e)
        }
    }
    *///? }

    override fun disconnectPlayer(playerId: UUID, reason: String) {
        server.playerList.getPlayer(playerId)?.connection?.disconnect(
            Component.literal(
                reason
            )
        )
    }
}
