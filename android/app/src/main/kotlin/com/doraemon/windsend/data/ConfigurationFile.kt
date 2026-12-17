package com.doraemon.windsend.data

import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.PortableSettings
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
internal data class Configuration(
    val devices: List<DeviceProfile>,
    val settings: PortableSettings? = null,
)

// One rename is the commit point for both halves of a restore. All callers run off main.
// Read-modify-write against the last committed snapshot so a relay update cannot undo a theme edit.
internal class ConfigurationFile(private val file: File) {
    private val json = Json { encodeDefaults = true }
    private var committed: Configuration? = null

    @Synchronized
    fun read(): Configuration {
        committed?.let { return it }
        val snapshot = if (Files.notExists(file.toPath())) {
            Configuration(emptyList())
        } else {
            val source = file.readText()
            // Existing installations have a bare device list and preferences in SharedPreferences.
            if (source.trimStart().startsWith('[')) Configuration(json.decodeFromString<List<DeviceProfile>>(source))
            else json.decodeFromString<Configuration>(source)
        }
        committed = snapshot
        return snapshot
    }

    @Synchronized
    fun update(change: (Configuration) -> Configuration) {
        val current = read()
        val next = change(current)
        if (next == current) return
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, "${file.name}.tmp")
        try {
            temporary.outputStream().use {
                it.write(json.encodeToString(next).encodeToByteArray())
                it.fd.sync()
            }
            Files.move(
                temporary.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
            committed = next
        } finally {
            temporary.delete()
        }
    }
}
