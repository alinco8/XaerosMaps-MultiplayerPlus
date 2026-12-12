package dev.alinco8.xmmp.core.server

import dev.alinco8.xmmp.core.ChunkKey
import dev.alinco8.xmmp.core.LOGGER
import dev.alinco8.xmmp.core.RegionKey
import dev.alinco8.xmmp.core.ResourceId
import dev.alinco8.xmmp.core.SyncLayer
import dev.alinco8.xmmp.core.TickDispatcher
import dev.alinco8.xmmp.core.common.ServerHost
import dev.alinco8.xmmp.core.config.ServerConfig
import dev.alinco8.xmmp.core.io.FileChannelPool
import dev.alinco8.xmmp.core.network.CreditWindow
import dev.alinco8.xmmp.core.network.packet.C2SChunkUpload
import dev.alinco8.xmmp.core.network.packet.C2SHandshake
import dev.alinco8.xmmp.core.network.packet.S2CChunkData
import dev.alinco8.xmmp.core.network.packet.S2CHandshake
import dev.alinco8.xmmp.core.network.packet.S2CRegionIndex
import dev.alinco8.xmmp.core.network.packet.S2CRegionSyncDone
import dev.alinco8.xmmp.core.network.packet.S2CUploadAck
import dev.alinco8.xmmp.core.server.io.RegionPayloadCache
import dev.alinco8.xmmp.core.server.io.ServerRegionStore
import dev.alinco8.xmmp.core.server.network.ServerPacketHandlers
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.LockSupport
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

class ServerSession(
    private val serverConfig: ServerConfig,
    private val worldDataDir: Path,
    val host: ServerHost,
    val standalone: Boolean = false,
) : AutoCloseable {
    val handlers = ServerPacketHandlers(this)

    private val performance = serverConfig.performance
    private val mapIo = Dispatchers.IO.limitedParallelism(4)
    private val uploadValidation = Dispatchers.Default.limitedParallelism(2)
    private val pool = FileChannelPool(64, mapIo)
    private val payloadCache = RegionPayloadCache(performance.regionCacheMiB * 1024 * 1024, performance.regionCacheEntries)

    private val dispatcher = TickDispatcher()
    private val rootJob = SupervisorJob()
    private val scope = CoroutineScope(dispatcher + rootJob)
    private val downloadBudget = ServerDownloadBudget(performance)
    private var lastSyncReport = System.nanoTime()
    private val syncReportInterval = performance.syncReportIntervalSeconds.seconds.inWholeNanoseconds
    private val nearbyRegionsByDimension = HashMap<ResourceId, Map<RegionKey, Double>>()

    private val playerStates = ConcurrentHashMap<UUID, PlayerState>()
    private val regionStores =
        ConcurrentHashMap<Pair<ResourceId, SyncLayer>, ServerRegionStore>()

    init {
        Files.createDirectories(worldDataDir)
        LOGGER.info(
            "XMMP map download limits: player={} KiB/s, server={} KiB/s; Unified surface import allowed={}",
            performance.playerDownloadKiBPerSecond, performance.serverDownloadKiBPerSecond,
            performance.enableUnifiedSurfaceImport,
        )

        if (performance.enableUnifiedSurfaceImport) {
            scope.launch {
                val overworld = ResourceId("minecraft", "overworld")
                try {
                    UnifiedSurfaceImport(worldDataDir, host, mapIo).run(
                        { getRegionStore(overworld, SyncLayer.SURFACE) },
                        { region, chunks ->
                            for (state in playerStates.values) {
                                if (state.enableWorldMapSync && state.syncedDimension == overworld)
                                    state.outbound.enqueueGeneratedRegion(SyncLayer.SURFACE, region, chunks)
                            }
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOGGER.warn("XMMP Unified import could not start or finish", e)
                }
            }
        }

        scope.launch {
            while (isActive) {
                delay(serverConfig.regionFlushInterval.milliseconds)

                try {
                    withContext(mapIo) { regionStores.values.forEach { it.flush() } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOGGER.error("Failed to flush region stores", e)
                }
            }
        }
    }

    private fun getPlayerState(playerId: UUID) =
        playerStates[playerId] ?: error("Player state not found for player ${playerId}")

    private fun getRegionStore(dimension: ResourceId, layer: SyncLayer): ServerRegionStore {
        val dimensionDir = worldDataDir
            .resolve("world_map")
            .resolve(dimension.namespace)
            .resolve(dimension.path)

        return regionStores.computeIfAbsent(dimension to layer) {
            ServerRegionStore(pool, layer.dirName(dimensionDir), payloadCache)
        }
    }

    fun onTickPost() {
        val tickStart = System.nanoTime()
        val elapsed = downloadBudget.beginTick(tickStart, host.getAverageTickWorkNanos(), host.getTargetTickNanos())
        if (elapsed != null) {
            playerStates.values.forEach { state ->
                state.downloadAllowance.update(tickStart, elapsed, state.downloadSentInFlight, downloadBudget.serverHealthy)
            }
        }
        nearbyRegionsByDimension.clear()
        downloadBudget.drain()
        dispatcher.pump()
        val now = System.nanoTime()
        if (syncReportInterval > 0 && now - lastSyncReport >= syncReportInterval) {
            val intervalMillis = (now - lastSyncReport) / 1_000_000
            lastSyncReport = now
            playerStates.forEach { (id, state) ->
                val queued = state.outbound.size()
                if (state.downloadChunksSent > 0 || state.downloadChunksAcked > 0 || queued > 0 ||
                    state.downloadSentInFlight > 0 || state.telemetry.download.hasActivity) {
                    LOGGER.info(
                        "XMMP download player={} interval_ms={} chunks={} acked={} payload_KiB={} queued={} awaiting_ack={} player_KiB_s={} global_KiB_s={} tps={} mspt={} {}",
                        id, intervalMillis, state.downloadChunksSent, state.downloadChunksAcked,
                        state.downloadPayloadBytesSent / 1024, queued, state.downloadSentInFlight,
                        state.downloadAllowance.bytes.rate / 1024, downloadBudget.globalRate / 1024,
                        kotlin.math.round(downloadBudget.tps * 10) / 10, kotlin.math.round(downloadBudget.mspt * 10) / 10,
                        state.telemetry.download.drainReport(now)
                    )
                }
                state.telemetry.upload.drainReport()?.let { report ->
                    LOGGER.info("XMMP upload player={} interval_ms={} {}", id, intervalMillis, report)
                }
                state.downloadChunksSent = 0
                state.downloadChunksAcked = 0
                state.downloadPayloadBytesSent = 0
            }
        }
    }

    private fun regionPriority(playerId: UUID, dimension: ResourceId): RegionPriority {
        val nearby = nearbyRegionsByDimension.getOrPut(dimension) {
            RegionPriority.nearbyRegions(host.listPlayers().mapNotNull { id ->
                if (host.getDimension(id) == dimension) host.getPlayerChunkPosition(id) else null
            })
        }
        return RegionPriority(host.getPlayerChunkPosition(playerId), nearby)
    }

    fun onPlayerJoin(playerId: UUID) {
        val state = PlayerState(scope, serverConfig)
        playerStates[playerId] = state

        state.scope.launch { runUploadWorker(playerId, state) }
        state.scope.launch { runDownloadWorker(playerId, state) }

        state.scope.launch {
            val sent = host.sendToPlayer(
                playerId,
                S2CHandshake(serverConfig.shared)
            )

            if (sent) state.handshakeSent = true
        }
    }

    fun onPlayerChangedDimension(
        playerId: UUID,
    ) {
        val state = playerStates[playerId] ?: return

        state.syncedDimension = null
        state.downloadGeneration++
        state.downloadReadJob?.cancel()
        state.failedDownloadRegions.clear()
        state.outbound.clear()
        state.telemetry.download.resumeFromCredit(System.nanoTime())
    }

    fun onPlayerLeave(playerId: UUID) {
        playerStates.remove(playerId)?.close()
    }

    fun onPlayerChannelsReady(playerId: UUID) {
        val state = playerStates[playerId] ?: return
        if (state.handshakeSent) return

        val sent = host.sendToPlayer(
            playerId,
            S2CHandshake(serverConfig.shared)
        )
        if (sent) state.handshakeSent = true
    }

    fun onHandshake(playerId: UUID, packet: C2SHandshake) {
        val state = playerStates[playerId] ?: return
        if (state.downloadHandshakeReceived) return
        state.downloadHandshakeReceived = true

        state.enableWorldMapSync = packet.enableWorldMapSync
        state.downloadCredits = CreditWindow(
            minOf(packet.downloadWindow, serverConfig.maxDownloadWindow)
        )
        state.outbound.signal()
    }

    fun onDimensionSync(playerId: UUID, syncId: Int) {
        val playerState = getPlayerState(playerId)
        if (!playerState.downloadHandshakeReceived || !playerState.enableWorldMapSync) return
        val dimension = host.getDimension(playerId) ?: return

        playerState.outbound.clear()
        playerState.telemetry.download.resumeFromCredit(System.nanoTime())
        playerState.downloadGeneration++
        playerState.downloadReadJob?.cancel()
        playerState.failedDownloadRegions.clear()
        playerState.syncedDimension = dimension
        playerState.syncId = syncId
        playerState.outbound.signal()
        val generation = playerState.downloadGeneration

        playerState.scope.launch {
            val syncCaves = serverConfig.shared.syncCaves
            SyncLayer.entries.forEach { layer ->
                if (!syncCaves && layer == SyncLayer.FULL_CAVE) return@forEach

                val priority = regionPriority(playerId, dimension)
                val ordered = withContext(mapIo) {
                    getRegionStore(dimension, layer).listRegionRevisions()
                        .entries
                        .map { it to priority.score(it.key) }
                        .sortedBy { it.second }
                        .associateTo(LinkedHashMap()) { (entry, _) -> entry.key to entry.value }
                }
                if (playerState.downloadGeneration != generation || playerState.syncedDimension != dimension)
                    return@launch
                host.sendToPlayer(playerId, S2CRegionIndex(dimension, layer, ordered))
            }
        }
    }

    fun onChunkUpload(playerId: UUID, packet: C2SChunkUpload) {
        val dimension = host.getDimension(playerId)
        if (dimension != packet.dimension) {
            LOGGER.warn(
                "Player {} sent chunk upload for dimension {} but is in {}, ignoring",
                playerId,
                packet.dimension,
                dimension
            )
            return
        }

        val state = playerStates[playerId] ?: return
        val upload = PlayerState.PendingUpload(
            packet.dimension,
            packet.layer,
            packet.chunkPos,
            packet.seq,
            packet.payload
        )
        if (state.uploads.trySend(upload).isFailure) {
            LOGGER.warn(
                "Player {} exceeded the upload window, disconnecting",
                playerId
            )
            host.disconnectPlayer(playerId, "[XMMP] Upload window exceeded")
        } else {
            state.telemetry.upload.recordReceived(upload.payload.size)
        }
    }

    private suspend fun runUploadWorker(uploaderId: UUID, state: PlayerState) {
        val batch = ArrayList<PlayerState.PendingUpload>()
        val maxBatch = serverConfig.shared.uploadBurst.toInt().coerceAtLeast(1)

        for (first in state.uploads) {
            batch.add(first)
            while (batch.size < maxBatch) batch += state.uploads.tryReceive().getOrNull() ?: break

            val limitStart = System.nanoTime()
            state.uploadLimiter.waitForTokens(batch.size.toDouble())

            val validateStart = System.nanoTime()
            val syncCaves = serverConfig.shared.syncCaves
            val targets = if (syncCaves) batch else batch.filter { it.layer != SyncLayer.FULL_CAVE }
            val validated = if (serverConfig.enableChunkValidation && targets.isNotEmpty()) {
                withContext(uploadValidation) {
                    targets.filter {
                        ensureActive()
                        host.validateChunkBytes(it.payload)
                    }
                }
            } else targets

            val stageStart = System.nanoTime()
            val changed = if (validated.isEmpty()) emptyList() else withContext(mapIo) {
                validated.filter { upload ->
                    try {
                        getRegionStore(upload.dimension, upload.layer).writeChunk(upload.chunkPos, upload.payload) != null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LOGGER.error("Failed to process upload from player {} for chunk {}", uploaderId, upload.chunkPos, e)
                        false
                    }
                }
            }
            val stagedAt = System.nanoTime()
            for (upload in changed) {
                for ((playerId, s) in playerStates) {
                    if (playerId == uploaderId || !s.enableWorldMapSync || s.syncedDimension != upload.dimension) continue
                    s.outbound.enqueueLiveChunk(upload.layer, upload.chunkPos)
                }
            }

            host.sendToPlayer(uploaderId, S2CUploadAck(batch.last().seq))
            state.telemetry.upload.recordProcessed(
                batch.size, targets.size - validated.size, changed.size,
                validateStart - limitStart, stageStart - validateStart, stagedAt - stageStart,
            )
            batch.clear()
        }
    }

    private sealed interface PreparedDownload {
        data class Chunk(val packet: S2CChunkData) : PreparedDownload
        data class Done(val packet: S2CRegionSyncDone) : PreparedDownload
        data class Missing(val item: Outbound.Chunk) : PreparedDownload
    }

    private class DownloadBatch(
        val items: List<Outbound.Item>,
        val selectedNanos: Long,
        val scheduledAt: Long,
        val ready: Deferred<ReadDownloadBatch>,
    ) {
        var reservedCredits = items.size
    }

    private data class ReadDownloadBatch(
        val packets: List<PreparedDownload>,
        val startedAt: Long,
        val finishedAt: Long,
    )

    private fun CoroutineScope.prefetchDownloadBatch(
        playerId: UUID,
        state: PlayerState,
        dimension: ResourceId,
        credits: CreditWindow,
    ): DownloadBatch? {
        if (state.outbound.size() == 0 || credits.available < 1 || host.getDimension(playerId) != dimension)
            return null

        val selectionStart = System.nanoTime()
        state.outbound.beginBatch(regionPriority(playerId, dimension))
        val batch = ArrayList<Outbound.Item>(performance.downloadPrefetchChunks)
        while (batch.size < performance.downloadPrefetchChunks && credits.tryAcquire()) {
            val item = state.outbound.poll()
            if (item == null) {
                credits.release(1)
                break
            }
            batch.add(item)
        }
        if (batch.isEmpty()) return null

        val scheduledAt = System.nanoTime()
        val ready = async(mapIo) {
            val startedAt = System.nanoTime()
            val packets = batch.map { item ->
                when (item) {
                    is Outbound.Chunk -> {
                        val data = try {
                            getRegionStore(dimension, item.layer).readChunkWithRevision(item.pos)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            LOGGER.warn("XMMP failed reading map chunk {} for player {}", item.pos, playerId, e)
                            null
                        }
                        if (data == null) PreparedDownload.Missing(item)
                        else PreparedDownload.Chunk(
                            S2CChunkData(dimension, item.layer, item.pos, data.second, data.first)
                        )
                    }
                    is Outbound.Done -> PreparedDownload.Done(
                        S2CRegionSyncDone(dimension, item.layer, item.region, item.revision, item.syncId)
                    )
                }
            }
            ReadDownloadBatch(packets, startedAt, System.nanoTime())
        }
        state.downloadReadJob = ready
        return DownloadBatch(batch, scheduledAt - selectionStart, scheduledAt, ready)
    }

    private suspend fun releaseBatch(state: PlayerState, credits: CreditWindow, batch: DownloadBatch) {
        try {
            if (!batch.ready.isCompleted) batch.ready.cancelAndJoin()
        } finally {
            if (state.downloadReadJob === batch.ready) state.downloadReadJob = null
            credits.release(batch.reservedCredits)
            for (item in batch.items) if (item is Outbound.Chunk) state.outbound.releasePrefetch(item)
        }
    }

    private suspend fun runDownloadWorker(playerId: UUID, state: PlayerState): Unit = supervisorScope {
        while (true) {
            state.outbound.awaitSignal()
            state.telemetry.download.resumeFromCredit(System.nanoTime())
            if (!state.downloadHandshakeReceived || !state.enableWorldMapSync) continue
            val dimension = state.syncedDimension ?: continue
            val credits = state.downloadCredits
            val syncId = state.syncId
            val generation = state.downloadGeneration
            fun isCurrent() = state.downloadGeneration == generation &&
                    state.syncedDimension == dimension && state.syncId == syncId &&
                    state.downloadCredits === credits

            var next: DownloadBatch? = null
            try {
                while (isCurrent()) {
                    val current = next ?: prefetchDownloadBatch(playerId, state, dimension, credits)
                    if (current == null) {
                        if (state.outbound.size() > 0 && credits.available < 1) {
                            state.telemetry.download.waitForCredit(System.nanoTime())
                        }
                        break
                    }
                    next = null
                    try {
                        val alreadyReady = current.ready.isCompleted
                        val waitStarted = System.nanoTime()
                        val read = try {
                            current.ready.await()
                        } catch (e: CancellationException) {
                            if (!isCurrent()) break
                            throw e
                        }
                        state.telemetry.download.recordBatch(
                            current.items.size, current.selectedNanos, read.finishedAt - current.scheduledAt,
                            read.finishedAt - read.startedAt, System.nanoTime() - waitStarted, alreadyReady,
                        )
                        if (!isCurrent()) break

                        // Reserve only spare client credits for one lookahead. Sends still use
                        // the existing tick admission and run in the same order as the reads.
                        next = prefetchDownloadBatch(playerId, state, dimension, credits)
                        sendDownloadBatch(playerId, state, credits, current, read.packets, ::isCurrent)
                    } finally {
                        releaseBatch(state, credits, current)
                    }
                }
            } finally {
                next?.let { releaseBatch(state, credits, it) }
            }
        }
    }

    private suspend fun sendDownloadBatch(
        playerId: UUID,
        state: PlayerState,
        credits: CreditWindow,
        batch: DownloadBatch,
        prepared: List<PreparedDownload>,
        isCurrent: () -> Boolean,
    ) {
        for (entry in prepared) {
            if (!isCurrent()) break
            if (entry is PreparedDownload.Missing) {
                val region = entry.item.layer to entry.item.pos.toRegion()
                if (!entry.item.blocksCompletion)
                    LOGGER.warn("XMMP unreadable live map update for player {} in region {}", playerId, region)
                else if (state.failedDownloadRegions.add(region))
                    LOGGER.warn("XMMP unreadable chunk for player {} in region {}; withholding completion", playerId, region)
                credits.release(1)
                batch.reservedCredits--
                continue
            }
            if (entry is PreparedDownload.Done &&
                (entry.packet.layer to entry.packet.regionPos) in state.failedDownloadRegions) {
                credits.release(1)
                batch.reservedCredits--
                continue
            }
            val payloadBytes = (entry as? PreparedDownload.Chunk)?.packet?.payload?.size ?: 0

            var sent = false
            while (isCurrent() && !sent) {
                sent = downloadBudget.awaitSend(state, payloadBytes + 128, entry is PreparedDownload.Chunk, isCurrent) {
                    val startedAt = System.nanoTime()
                    var handedOff = false
                    try {
                        handedOff = when (entry) {
                            is PreparedDownload.Chunk -> host.sendToPlayer(playerId, entry.packet)
                            is PreparedDownload.Done -> host.sendToPlayer(playerId, entry.packet)
                            is PreparedDownload.Missing -> error("Missing entries do not send packets")
                        }
                    } finally {
                        state.telemetry.download.recordHandoff(downloadBudget.finishSend(startedAt), handedOff)
                    }
                    if (handedOff) {
                        if (entry is PreparedDownload.Done) credits.release(1)
                        else {
                            state.downloadAllowance.recordSent(payloadBytes + 128, System.nanoTime(), state.downloadSentInFlight)
                            state.downloadSentInFlight++
                            state.downloadChunksSent++
                            state.downloadPayloadBytesSent += payloadBytes
                        }
                        // Transfer successful chunk credits before resuming the producer.
                        batch.reservedCredits--
                    }
                    handedOff
                }
                if (!sent && isCurrent()) yield()
            }
            if (!sent) break
        }
    }

    fun onRegionSync(playerId: UUID, layer: SyncLayer, regionPos: RegionKey, cursor: Long) {
        if (!serverConfig.shared.syncCaves && layer == SyncLayer.FULL_CAVE) return

        val playerState = getPlayerState(playerId)
        if (!playerState.downloadHandshakeReceived || !playerState.enableWorldMapSync) return
        val dimension = host.getDimension(playerId) ?: return
        if (playerState.syncedDimension != dimension) return
        if (!playerState.regionRequestLimiter.tryConsume(1.0)) {
            LOGGER.warn(
                "Player {} sent region sync for ({}, {}) but is rate limited, ignoring",
                playerId, regionPos.x, regionPos.z
            )
            return
        }

        val syncId = playerState.syncId
        val generation = playerState.downloadGeneration
        fun isCurrentRequest() = playerState.downloadGeneration == generation &&
                playerState.syncedDimension == dimension
        val scan = playerState.outbound.beginScan(layer, regionPos)
        playerState.scope.launch {
            var delta: BitSet? = null
            var completion: Outbound.Done? = null
            try {
                val prepared = withContext(mapIo) {
                    val snapshot = getRegionStore(dimension, layer).regionReadonly(regionPos)
                        ?.deltaSince(cursor)
                        ?: return@withContext null
                    snapshot.chunks to Outbound.Done(layer, regionPos, snapshot.completionRevision, syncId)
                } ?: return@launch
                if (!isCurrentRequest()) return@launch

                delta = prepared.first
                completion = prepared.second
            } catch (e: IOException) {
                if (isCurrentRequest()) playerState.failedDownloadRegions.add(layer to regionPos)
                LOGGER.warn("XMMP failed reading region {} for player {}; withholding completion", regionPos, playerId, e)
            } finally {
                playerState.outbound.finishScan(scan, delta, completion)
            }
        }
    }

    fun onDownloadAck(playerId: UUID, completed: Int) {
        if (completed <= 0) return

        val state = playerStates[playerId] ?: return
        val acknowledged = minOf(completed, state.downloadSentInFlight)
        state.downloadAllowance.recordAck(acknowledged, System.nanoTime())
        state.downloadChunksAcked += acknowledged
        state.downloadSentInFlight -= acknowledged
        state.downloadCredits.release(acknowledged)
        state.outbound.signal()
    }

    override fun close() {
        playerStates.values.forEach { it.close() }
        rootJob.cancel()

        val deadline = System.nanoTime() + 5.seconds.inWholeNanoseconds
        while (!rootJob.isCompleted && System.nanoTime() < deadline) {
            dispatcher.pump()
            LockSupport.parkNanos(1_000_000)
        }
        if (!rootJob.isCompleted)
            LOGGER.warn("Server session did not shut down cleanly, some tasks may still be running")
        dispatcher.close()

        runBlocking {
            withTimeoutOrNull(30.seconds) {
                runCatching {
                    regionStores.values.forEach { it.flush() }
                }.onFailure {
                    LOGGER.error("Failed to flush region stores", it)
                }

                pool.close()
            }
        }
    }
}
