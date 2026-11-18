package com.genymobile.scrcpy.companion.data

import android.content.Context
import com.genymobile.scrcpy.companion.p2p.BleP2pCrypto
import java.io.File
import java.util.Properties

/**
 * Private-storage store for the loopback admin port, bearer token, and Stage 4 BLE P2P key/counter.
 * Stored inside app-internal filesDir (MODE_PRIVATE, 0600) and excluded from backup.
 * Secrets are NEVER written to Logcat.
 */
class AdminConfigStore(private val filesDir: File) {

    constructor(context: Context) : this(context.filesDir)

    private val configFile: File
        get() = File(filesDir, CONFIG_FILENAME)

    private val counterFile: File
        get() = File(filesDir, BLE_COUNTER_FILENAME)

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
            val rawBle = props.getProperty("ble_key")?.trim().orEmpty()
            val bleKey = if (BleP2pCrypto.isValidHexKey(rawBle)) rawBle.lowercase() else ""
            val p2pEnabled = props.getProperty("p2p_enabled")?.trim()?.let {
                it != "0" && !it.equals("false", ignoreCase = true)
            } ?: true
            AdminConfig(port = port, token = token, bleKey = bleKey, p2pEnabled = p2pEnabled)
        } catch (_: Exception) {
            AdminConfig()
        }
    }

    fun save(config: AdminConfig) {
        require(config.port in 1..65535) { "Invalid admin port" }
        require(AdminProtocol.isValidToken(config.token)) { "Invalid admin token" }

        // Preserve existing ble_key if caller only updated port/token via UI link dialog
        val existing = load()
        val effectiveBleKey = if (BleP2pCrypto.isValidHexKey(config.bleKey)) {
            config.bleKey.trim().lowercase()
        } else {
            existing.bleKey
        }

        val sb = StringBuilder()
        sb.append("port=").append(config.port).append('\n')
        sb.append("token=").append(config.token.trim()).append('\n')
        if (effectiveBleKey.isNotEmpty()) {
            sb.append("ble_key=").append(effectiveBleKey).append('\n')
        }
        sb.append("p2p_enabled=").append(if (config.p2pEnabled) "true" else "false").append('\n')
        writePrivateAtomically(configFile, sb.toString())
    }

    fun setP2pEnabled(enabled: Boolean) {
        val existing = load()
        if (!existing.isConfigured) return
        save(existing.copy(p2pEnabled = enabled))
    }

    fun loadBleCounter(): Long {
        val file = counterFile
        if (!file.isFile) return 0L
        return runCatching { file.readText(Charsets.UTF_8).trim().toLong().coerceAtLeast(0L) }
            .getOrDefault(0L)
    }

    fun saveBleCounter(counter: Long) {
        if (counter < 0L) return
        writePrivateAtomically(counterFile, "$counter\n")
    }

    fun clear() {
        configFile.delete()
        counterFile.delete()
    }

    private fun writePrivateAtomically(target: File, content: String) {
        val tmp = File(filesDir, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        tmp.setReadable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(false, false)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            target.setReadable(false, false)
            target.setReadable(true, true)
            target.setWritable(false, false)
            target.setWritable(true, true)
            tmp.delete()
        }
    }

    companion object {
        const val CONFIG_FILENAME = "admin_config.properties"
        const val BLE_COUNTER_FILENAME = "ble_counter.txt"
    }
}
