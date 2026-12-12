# RagCity XMMP server fixes

This port uses the [XMMP 1.3.0 Fabric release for Minecraft 26.3](https://modrinth.com/mod/xaeros-maps-multiplayer-plus/version/EYkaKWDN).

The server batches map reads and writes, prioritizes regions close to players, and adapts download budgets to client acknowledgments and server tick load. It shares a bounded cache of region payloads across clients. Region indexing reuses its directory listing, and opening an existing region no longer performs a separate existence or directory creation check.

The optional Unified Xaero Worldmap import fills missing surface tiles in existing XMMP regions. Write a line containing either `X Z` or `all` to `xmmp/import-unified-surface.txt` inside the world folder. The coordinates are region coordinates. Finish the Unified render before restarting. The import reads `unified_xaero_worldmap/generated/v2/minecraft+overworld/surface` in the same world and leaves any already stored XMMP tiles intact.

## Server configuration

The Fabric server writes the following settings under `[performance]` in
`config/xmmp-server.toml`. On the first start with an older config, it appends the
documented section while keeping your current settings and comments. Restart after
editing these settings.

| Setting | Default | Effect |
| --- | --- | --- |
| `playerDownloadKiBPerSecond` | 512 | Adaptive bandwidth ceiling per player in KiB/s |
| `serverDownloadKiBPerSecond` | 1024 | Adaptive bandwidth ceiling across the server in KiB/s |
| `downloadPrefetchChunks` | 8 | Map chunks read ahead per player per batch |
| `downloadPacketsPerTick` | 16 | Server-wide map download packet limit per tick |
| `downloadSendBudgetMicros` | 1000 | Map download sending budget per tick in microseconds |
| `regionCacheMiB` | 8 | Shared map payload cache size in MiB. Zero disables caching |
| `regionCacheEntries` | 2048 | Maximum cached map payloads. Zero disables caching |
| `syncReportIntervalSeconds` | 30 | Interval for map sync summaries in the server log. Zero disables summaries |
| `enableUnifiedSurfaceImport` | true | Allow Unified import when the explicit request file is present |

## Build for Fabric 26.3

Use Java 25 to launch Gradle, with Java 17 available for the core toolchain, and Python 3 to package the candidate. Start from the repository root. Supply the official XMMP Fabric JAR, a prepared Minecraft 26.3 server directory containing the unpacked `versions` and `libraries`, and the Unified Xaero Worldmap 2.1.2 Fabric JAR as compile inputs.

```powershell
./gradlew.bat -p core jar
./gradlew.bat -p ragcity/adapter jar "-PupstreamJar=$xmmpJar" "-PminecraftServerDir=$minecraftServerDir" "-PunifiedJar=$unifiedJar"
python ragcity/build_candidate.py --original $xmmpJar
```

The packager verifies the official JAR's SHA-512. It checks the ZIP contents and limits replacements to the server implementation, tile payload codec, and Fabric metadata. The decoder checks entry counts against the tile format and available bytes before allocating arrays. The packager writes the candidate's SHA-256. The Minecraft-facing adapter resolves Unified only when the import runs.

Use the candidate in place of the official XMMP JAR on the dedicated server. Clients use the official XMMP release. Back up the world's `xmmp` directory before testing the import.
