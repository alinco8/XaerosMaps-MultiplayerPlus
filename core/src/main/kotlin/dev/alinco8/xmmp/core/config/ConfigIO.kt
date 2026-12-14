package dev.alinco8.xmmp.core.config

import com.akuleshov7.ktoml.Toml
import com.akuleshov7.ktoml.TomlInputConfig
import com.akuleshov7.ktoml.parsers.TomlParser
import dev.alinco8.xmmp.core.LOGGER
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

object ConfigIO {
    @PublishedApi
    internal val fileToml = Toml(inputConfig = TomlInputConfig(ignoreUnknownNames = true))

    fun loadServerConfig(file: File): ServerConfig {
        val config = loadOrInit(file) { ServerConfig() }
        try {
            val original = file.readText()
            val tree = TomlParser(TomlInputConfig()).parseString(original)
            if (tree.children.none { it.name == "performance" }) {
                val separator = if (original.endsWith('\n')) "\n" else "\n\n"
                val updated = original + separator + "[performance]\n" + Toml.encodeToString(config.performance)
                // Verify the exact text to be written, including its effect on existing values.
                check(fileToml.decodeFromString<ServerConfig>(updated) == config)
                val target = file.toPath().toAbsolutePath()
                val staging = Files.createTempFile(target.parent, file.name, ".tmp")
                try {
                    Files.writeString(staging, updated)
                    Files.move(staging, target, ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(staging)
                }
            }
        } catch (e: Exception) {
            LOGGER.warn("Could not add XMMP performance settings to {}", file.absolutePath, e)
        }
        return config
    }

    inline fun <reified T> load(string: String) = Toml.decodeFromString<T>(string)
    inline fun <reified T> save(file: File, config: T) {
        file.parentFile.mkdirs()
        file.writeText(Toml.encodeToString(config))
    }

    inline fun <reified T> loadOrInit(file: File, default: () -> T) = try {
        if (file.exists()) {
            // Stale settings should never reset the remaining values to defaults.
            fileToml.decodeFromString<T>(file.readText())
        } else {
            val config = default()
            save(file, config)

            config
        }
    } catch (e: Exception) {
        LOGGER.error(
            "Failed to load config from ${file.absolutePath}, backing up and creating a new one",
            e
        )

        try {
            file.copyTo(File(file.absolutePath + ".bak"), overwrite = true)
        } catch (e: Exception) {
            LOGGER.error("Failed to backup config file ${file.absolutePath}", e)
        }

        val config = default()
        save(file, config)

        config
    }
}
