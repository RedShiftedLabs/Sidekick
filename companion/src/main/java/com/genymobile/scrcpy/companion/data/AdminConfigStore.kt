package com.genymobile.scrcpy.companion.data

import android.content.Context
import java.io.File
import java.util.Properties

/**
 * Private-storage store for the loopback admin port and bearer token.
 * Stored inside app-internal filesDir (MODE_PRIVATE) and excluded from backup.
 * Secrets are NEVER written to Logcat.
 */
class AdminConfigStore(private val filesDir: File) {

    constructor(context: Context) : this(context.filesDir)

    private val configFile: File
        get() = File(filesDir, CONFIG_FILENAME)

    fun load(): AdminConfig {
        val file = configFile
        if (!file.isFile) {
            return AdminConfig()
        }
        val props = Properties()
        return try {
            file.inputStream().use { props.load(it) }
            val port = props.getProperty("port")?.trim()?.toIntOrNull()
                ?: AdminConfig.DEFAULT_ADMIN_PORT
            val token = props.getProperty("token")?.trim().orEmpty()
            AdminConfig(port = port, token = token)
        } catch (_: Exception) {
            AdminConfig()
        }
    }

    fun save(config: AdminConfig) {
        require(config.port in 1..65535) { "Invalid admin port" }
        require(AdminProtocol.isValidToken(config.token)) { "Invalid admin token" }

        val tmp = File(filesDir, "$CONFIG_FILENAME.tmp")
        val content = "port=${config.port}\ntoken=${config.token.trim()}\n"
        tmp.writeText(content, Charsets.UTF_8)
        tmp.setReadable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(false, false)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(configFile)) {
            configFile.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun clear() {
        configFile.delete()
    }

    companion object {
        const val CONFIG_FILENAME = "admin_config.properties"
    }
}
