package dev.alinco8.xmmp.core.config

import com.akuleshov7.ktoml.annotations.TomlComments
import dev.alinco8.xmmp.core.network.XMMPStreamCodec
import kotlinx.serialization.Serializable

@Serializable
data class ServerConfig(
    val enableChunkValidation: Boolean = true,
    val regionFlushInterval: Long = 30_000L,
    val maxDownloadWindow: Int = 256,
    val downloadRateLimit: Double = 200.0,
    val downloadBurst: Double = 64.0,
    val shared: SharedConfig = SharedConfig(),
    val performance: PerformanceConfig = PerformanceConfig(),
) {
    @Serializable
    data class PerformanceConfig(
        @TomlComments("Maximum adaptive map download rate per player in KiB/s.")
        val playerDownloadKiBPerSecond: Int = 512,
        @TomlComments("Maximum adaptive map download rate for the entire server in KiB/s.")
        val serverDownloadKiBPerSecond: Int = 1024,
        @TomlComments("Maximum chunks to read ahead per player per batch (1-64).")
        val downloadPrefetchChunks: Int = 8,
        @TomlComments("Maximum map download packets sent by the server per tick (1-256).")
        val downloadPacketsPerTick: Int = 16,
        @TomlComments("Map download sending budget per tick in microseconds (1-50000).")
        val downloadSendBudgetMicros: Int = 1000,
        @TomlComments("Maximum memory for cached map payloads in MiB (0-1024, 0 disables the cache).")
        val regionCacheMiB: Int = 8,
        @TomlComments("Maximum number of cached map payloads (0-65536, 0 disables the cache).")
        val regionCacheEntries: Int = 2048,
        @TomlComments("Interval in seconds for map sync summaries in the server log (0 disables them).")
        val syncReportIntervalSeconds: Int = 30,
        @TomlComments("Allow the Unified surface import when the world contains an explicit import request.")
        val enableUnifiedSurfaceImport: Boolean = true,
    ) {
        init {
            require(playerDownloadKiBPerSecond in 1..65536) { "playerDownloadKiBPerSecond must be 1-65536" }
            require(serverDownloadKiBPerSecond in 1..65536) { "serverDownloadKiBPerSecond must be 1-65536" }
            require(downloadPrefetchChunks in 1..64) { "downloadPrefetchChunks must be 1-64" }
            require(downloadPacketsPerTick in 1..256) { "downloadPacketsPerTick must be 1-256" }
            require(downloadSendBudgetMicros in 1..50000) { "downloadSendBudgetMicros must be 1-50000" }
            require(regionCacheMiB in 0..1024) { "regionCacheMiB must be 0-1024" }
            require(regionCacheEntries in 0..65536) { "regionCacheEntries must be 0-65536" }
            require(syncReportIntervalSeconds >= 0) { "syncReportIntervalSeconds cannot be negative" }
        }
    }

    @Serializable
    data class SharedConfig(
        val syncCaves: Boolean = true,
        val uploadWindow: Int = 64,
        val uploadRateLimit: Double = 200.0,
        val uploadBurst: Double = 64.0,
        val regionRequestRateLimit: Double = 10.0,
        val regionRequestBurst: Double = 20.0,
    ) {
        companion object {
            val codec = with(XMMPStreamCodec) {
                composite(
                    boolean, SharedConfig::syncCaves,
                    int, SharedConfig::uploadWindow,
                    double, SharedConfig::uploadRateLimit,
                    double, SharedConfig::uploadBurst,
                    double, SharedConfig::regionRequestRateLimit,
                    double, SharedConfig::regionRequestBurst,
                    ::SharedConfig
                )
            }
        }
    }
}
