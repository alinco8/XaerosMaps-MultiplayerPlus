package dev.alinco8.xmmp.server

//? if >=26.2 {
/*import dev.alinco8.xmmp.core.common.ServerHost
import dev.alinco8.xmmp.core.MC_CHUNK_SIZE
import dev.alinco8.xmmp.core.MC_REGION_SIZE
import dev.alinco8.xmmp.io.TilePayloadCodec
import io.netty.buffer.ByteBufUtil
import io.netty.buffer.Unpooled
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.NbtUtils
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import obscura.unified.codec.GeneratedTiles
import obscura.unified.codec.RegionBinaryCodec
import obscura.unified.codec.RegionTiles
import obscura.unified.util.CompressionUtil

internal object UnifiedSurfaceReader {
    private const val UXR_MAGIC = 0x55585232
    private const val UXR_VERSION = 1
    private const val TARGET_MAP_FORMAT = 8
    private const val MAX_COMPRESSED_REGION = 32 * 1024 * 1024
    private const val MAX_PAYLOAD_BYTES = 128 * 1024
    private const val HAS_STATE = 1
    private const val HAS_OVERLAYS = 1 shl 1
    private const val EXTERNAL_HEIGHT = 1 shl 6
    private const val HAS_BIOME = 1 shl 20
    private const val INLINE_STATE = 1 shl 21
    private const val INLINE_BIOME = 1 shl 22
    private const val NUMERIC_BIOME = 1 shl 23
    private const val HAS_TOP_HEIGHT = 1 shl 24
    private const val INLINE_OVERLAY_STATE = 1 shl 10
    private val voidBiome = Identifier.parse("minecraft:the_void")

    fun read(path: Path, missing: BitSet): ServerHost.GeneratedSurface {
        val regionBytes = DataInputStream(Files.newInputStream(path).buffered()).use { input ->
            require(input.readInt() == UXR_MAGIC && input.readUnsignedByte() == UXR_VERSION) {
                "Unsupported Unified region header"
            }
            input.readLong()
            val entries = input.readInt()
            require(entries in 0..MC_REGION_SIZE * MC_REGION_SIZE)
            input.skipNBytes(entries.toLong() * 10)
            val length = input.readInt()
            require(length in 1..MAX_COMPRESSED_REGION)
            val compressed = input.readNBytes(length)
            require(compressed.size == length && input.read() == -1) { "Invalid Unified region length" }
            CompressionUtil.decompress(compressed)
        }
        require(RegionBinaryCodec.formatMajorOf(regionBytes) == TARGET_MAP_FORMAT &&
                RegionBinaryCodec.formatMajor() == TARGET_MAP_FORMAT) { "Unsupported Xaero map version" }

        var rejected = 0
        val payloads = buildMap {
            for ((tileIndex, tile) in RegionBinaryCodec.parse(regionBytes).tiles()) {
                require(RegionTiles.isValidTileIndex(tileIndex))
                val localX = RegionTiles.chunkX(0, tileIndex)
                val localZ = RegionTiles.chunkZ(0, tileIndex)
                val index = localX * MC_REGION_SIZE + localZ
                if (!missing[index] || !GeneratedTiles.isGenerated(tile)) continue
                val payload = try {
                    encodeTile(tile)
                } catch (_: IOException) {
                    rejected++
                    continue
                } catch (_: IllegalArgumentException) {
                    rejected++
                    continue
                }
                put(index, payload)
            }
        }
        return ServerHost.GeneratedSurface(payloads, rejected)
    }

    private fun encodeTile(tile: ByteArray): ByteArray = DataInputStream(ByteArrayInputStream(tile)).use { input ->
        // Unified's reader resolves region palettes, leaving NBT states and biome IDs inline.
        // Both tile formats traverse X first and Z within each X column.
        val pixels = Array(MC_CHUNK_SIZE * MC_CHUNK_SIZE) {
            val flags = input.readInt()
            val state = if ((flags and HAS_STATE) != 0) {
                require((flags and INLINE_STATE) != 0)
                readState(input)
            } else Blocks.GRASS_BLOCK.defaultBlockState()

            val height = if ((flags and EXTERNAL_HEIGHT) != 0) input.readUnsignedByte().toShort() else {
                val packed = ((flags ushr 12) and 255) or (((flags ushr 25) and 15) shl 8)
                ((packed shl 20) shr 20).toShort()
            }
            val top = if ((flags and HAS_TOP_HEIGHT) != 0) input.readUnsignedByte().toShort() else height
            val overlays = if ((flags and HAS_OVERLAYS) == 0) emptyList() else {
                val count = input.readUnsignedByte()
                require(count <= TilePayloadCodec.BlockOverlay.MAX_OVERLAYS)
                List(count) {
                    val overlayFlags = input.readInt()
                    val overlay = if ((overlayFlags and HAS_STATE) != 0) {
                        require((overlayFlags and INLINE_OVERLAY_STATE) != 0)
                        readState(input)
                    } else Blocks.WATER.defaultBlockState()
                    TilePayloadCodec.BlockOverlay(
                        overlay, ((overlayFlags ushr 4) and 15).toByte(),
                        overlay.lightEmission > 0, ((overlayFlags ushr 11) and 15).toShort(),
                    )
                }
            }
            val biomeId = if ((flags and HAS_BIOME) == 0) voidBiome else {
                require((flags and INLINE_BIOME) != 0 && (flags and NUMERIC_BIOME) == 0)
                Identifier.parse(input.readUTF())
            }
            TilePayloadCodec.BlockData(
                state, height, top, ResourceKey.create(Registries.BIOME, biomeId),
                ((flags ushr 8) and 15).toByte(), state.lightEmission > 0, overlays,
            )
        }
        val markedInterpretation = input.readUnsignedByte()
        require(markedInterpretation == GeneratedTiles.MARKER)
        require(input.readInt() == Int.MAX_VALUE) { "Expected a surface tile" }
        require(input.readUnsignedByte() == 0 && input.read() == -1)
        val buffer = Unpooled.buffer()
        try {
            TilePayloadCodec.encode(buffer, TilePayloadCodec.TileData(markedInterpretation and 127), pixels)
            require(buffer.readableBytes() <= MAX_PAYLOAD_BYTES)
            ByteBufUtil.getBytes(buffer)
        } finally {
            buffer.release()
        }
    }

    private fun readState(input: DataInputStream): BlockState {
        val tag = NbtIo.read(input, NbtAccounter.create(8192))
        val state = NbtUtils.readBlockState(BuiltInRegistries.BLOCK, tag)
        require(tag.getString("id").orElseThrow { IllegalArgumentException("Absent block ID") } ==
                BuiltInRegistries.BLOCK.getKey(state.block).toString()) { "Unknown rendered block" }
        return state
    }
}
*///? }
