package com.genymobile.scrcpy.companion

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.Toast
import com.genymobile.scrcpy.companion.data.AdminClient
import com.genymobile.scrcpy.companion.data.AdminConfigStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * Lightweight Share Sheet target ("Send to Mac (Sidekick)") accepting ACTION_SEND and
 * ACTION_SEND_MULTIPLE from any Android app and streaming files to the active Mac session
 * via the authenticated loopback AdminServer.
 */
class ShareToMacActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            return
        }

        val uris = extractSharedUris(intent)
        if (uris.isEmpty()) {
            Toast.makeText(applicationContext, "No file selected to send", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val appCtx = applicationContext
        val config = AdminConfigStore(appCtx).load()
        if (!config.isConfigured) {
            Toast.makeText(appCtx, "Sidekick daemon is not linked", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val countLabel = if (uris.size == 1) "file" else "${uris.size} files"
        Toast.makeText(appCtx, "Sending $countLabel to Mac…", Toast.LENGTH_SHORT).show()

        Thread({
            val client = AdminClient(config)
            var sentCount = 0
            var lastName = ""
            var lastError: String? = null

            for (uri in uris) {
                try {
                    val (name, knownSize) = queryDisplayNameAndSize(appCtx, uri)
                    lastName = name
                    val ok = if (knownSize > 0L) {
                        val stream = appCtx.contentResolver.openInputStream(uri)
                            ?: throw IOException("Could not open shared file")
                        stream.use { input ->
                            client.sendFile(name, knownSize, input)
                        }
                    } else {
                        val tmp = File.createTempFile("sidekick_share_", ".tmp", appCtx.cacheDir)
                        try {
                            val stream = appCtx.contentResolver.openInputStream(uri)
                                ?: throw IOException("Could not open shared file")
                            stream.use { input ->
                                FileOutputStream(tmp).use { out -> input.copyTo(out, 65536) }
                            }
                            FileInputStream(tmp).use { fis ->
                                client.sendFile(name, tmp.length(), fis)
                            }
                        } finally {
                            tmp.delete()
                        }
                    }
                    if (ok) {
                        sentCount++
                    } else {
                        lastError = "No active Mac session"
                    }
                } catch (e: Exception) {
                    lastError = e.message ?: "Transfer failed"
                }
            }

            Handler(Looper.getMainLooper()).post {
                val msg = when {
                    sentCount == uris.size && sentCount == 1 -> "Sent $lastName to Mac"
                    sentCount == uris.size -> "Sent $sentCount files to Mac"
                    sentCount > 0 -> "Sent $sentCount/${uris.size} files to Mac"
                    else -> "Failed to send to Mac: ${lastError ?: "unknown error"}"
                }
                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                if (!isFinishing && !isDestroyed) {
                    finish()
                }
            }
        }, "Sidekick-ShareToMac").start()
    }

    private fun extractSharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val list = when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                raw?.filterNotNull().orEmpty()
            }
            else -> emptyList()
        }
        if (list.isNotEmpty()) {
            return list
        }
        val clip = intent.clipData ?: return emptyList()
        val fromClip = ArrayList<Uri>(clip.itemCount)
        for (i in 0 until clip.itemCount) {
            clip.getItemAt(i)?.uri?.let { fromClip.add(it) }
        }
        return fromClip
    }

    private fun queryDisplayNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = -1L
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        name = cursor.getString(nameIdx)
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        } catch (_: Exception) {
            // Fall back to URI lastPathSegment and temp-file stream sizing
        }
        val fallback = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "shared_file"
        return Pair(name?.ifBlank { null } ?: fallback, size)
    }
}
