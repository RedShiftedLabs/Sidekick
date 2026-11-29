package com.genymobile.scrcpy.companion

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.genymobile.scrcpy.companion.data.AdminClient
import com.genymobile.scrcpy.companion.data.AdminConfigStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight Share Sheet target ("Send to Mac (Sidekick)") accepting ACTION_SEND and
 * ACTION_SEND_MULTIPLE from any Android app and streaming files to the active Mac session
 * via the authenticated loopback AdminServer, reporting progress via NotificationCompat.
 */
class ShareToMacActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            return
        }

        val appCtx = applicationContext
        ensureTransferChannel(appCtx)
        val notificationId = NEXT_NOTIFICATION_ID.getAndIncrement()

        val uris = extractSharedUris(intent)
        if (uris.isEmpty()) {
            postResultNotification(
                context = appCtx,
                notificationId = notificationId,
                title = "Transfer failed",
                message = "No file selected to send",
                isError = true,
            )
            finish()
            return
        }

        val config = AdminConfigStore(appCtx).load()
        if (!config.isConfigured) {
            postResultNotification(
                context = appCtx,
                notificationId = notificationId,
                title = "Transfer failed",
                message = "Sidekick daemon is not linked",
                isError = true,
            )
            finish()
            return
        }

        val countLabel = if (uris.size == 1) "file" else "${uris.size} files"
        postProgressNotification(
            context = appCtx,
            notificationId = notificationId,
            title = "Sending $countLabel to Mac…",
            detail = "Preparing transfer",
            progressPercent = 0,
            indeterminate = true,
        )

        Thread({
            val client = AdminClient(config)
            var sentCount = 0
            var lastName = ""
            var lastError: String? = null

            for ((index, uri) in uris.withIndex()) {
                try {
                    val (name, knownSize) = queryDisplayNameAndSize(appCtx, uri)
                    lastName = name
                    val prefix = if (uris.size > 1) "(${index + 1}/${uris.size}) " else ""
                    val ok = if (knownSize > 0L) {
                        val stream = appCtx.contentResolver.openInputStream(uri)
                            ?: throw IOException("Could not open shared file")
                        stream.use { input ->
                            sendWithProgress(
                                client = client,
                                context = appCtx,
                                notificationId = notificationId,
                                title = "Sending $prefix$name",
                                fileName = name,
                                totalSize = knownSize,
                                input = input,
                            )
                        }
                    } else {
                        val tmp = File.createTempFile("sidekick_share_", ".tmp", appCtx.cacheDir)
                        try {
                            val stream = appCtx.contentResolver.openInputStream(uri)
                                ?: throw IOException("Could not open shared file")
                            stream.use { input ->
                                FileOutputStream(tmp).use { out -> input.copyTo(out, 65536) }
                            }
                            val fileLen = tmp.length()
                            FileInputStream(tmp).use { fis ->
                                sendWithProgress(
                                    client = client,
                                    context = appCtx,
                                    notificationId = notificationId,
                                    title = "Sending $prefix$name",
                                    fileName = name,
                                    totalSize = fileLen,
                                    input = fis,
                                )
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
                val isError = sentCount < uris.size
                val title = when {
                    sentCount == uris.size -> "Sent to Mac"
                    sentCount > 0 -> "Partial transfer to Mac"
                    else -> "Failed to send to Mac"
                }
                val msg = when {
                    sentCount == uris.size && sentCount == 1 -> "Sent $lastName to Mac"
                    sentCount == uris.size -> "Sent $sentCount files to Mac"
                    sentCount > 0 -> "Sent $sentCount/${uris.size} files (${lastError ?: "some failed"})"
                    else -> lastError ?: "Unknown error"
                }
                postResultNotification(
                    context = appCtx,
                    notificationId = notificationId,
                    title = title,
                    message = msg,
                    isError = isError,
                )
                if (!isFinishing && !isDestroyed) {
                    finish()
                }
            }
        }, "Sidekick-ShareToMac").start()
    }

    private fun sendWithProgress(
        client: AdminClient,
        context: Context,
        notificationId: Int,
        title: String,
        fileName: String,
        totalSize: Long,
        input: java.io.InputStream,
    ): Boolean {
        var lastReportedBytes = 0L
        postProgressNotification(
            context = context,
            notificationId = notificationId,
            title = title,
            detail = formatProgressText(0L, totalSize),
            progressPercent = 0,
            indeterminate = totalSize <= 0L,
        )
        return client.sendFile(fileName, totalSize, input) { transferred ->
            if (transferred - lastReportedBytes >= PROGRESS_STEP_BYTES || transferred >= totalSize) {
                lastReportedBytes = transferred
                val pct = if (totalSize > 0L) {
                    ((transferred * 100L) / totalSize).toInt().coerceIn(0, 100)
                } else {
                    0
                }
                postProgressNotification(
                    context = context,
                    notificationId = notificationId,
                    title = title,
                    detail = formatProgressText(transferred, totalSize),
                    progressPercent = pct,
                    indeterminate = totalSize <= 0L,
                )
            }
        }
    }

    private fun ensureTransferChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_TRANSFER) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_TRANSFER,
                context.getString(R.string.channel_transfer_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.channel_transfer_desc)
                setShowBadge(false)
            },
        )
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private fun postProgressNotification(
        context: Context,
        notificationId: Int,
        title: String,
        detail: String,
        progressPercent: Int,
        indeterminate: Boolean,
    ) {
        if (!canPostNotifications(context)) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val notification = NotificationCompat.Builder(context, CHANNEL_TRANSFER)
            .setSmallIcon(R.drawable.ic_cast_connected)
            .setContentTitle(title)
            .setContentText(detail)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progressPercent, indeterminate)
            .build()
        nm.notify(notificationId, notification)
    }

    private fun postResultNotification(
        context: Context,
        notificationId: Int,
        title: String,
        message: String,
        isError: Boolean,
    ) {
        if (!canPostNotifications(context)) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val notification = NotificationCompat.Builder(context, CHANNEL_TRANSFER)
            .setSmallIcon(if (isError) R.drawable.ic_warning else R.drawable.ic_check_circle)
            .setContentTitle(title)
            .setContentText(message)
            .setOnlyAlertOnce(false)
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .build()
        nm.notify(notificationId, notification)
    }

    private fun formatProgressText(transferred: Long, total: Long): String {
        if (total <= 0L) return "${transferred / 1024L} KiB"
        val pct = ((transferred * 100L) / total).toInt().coerceIn(0, 100)
        return "$pct% • ${transferred / 1024L} / ${total / 1024L} KiB"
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

    companion object {
        private const val CHANNEL_TRANSFER = "file_transfer"
        private const val PROGRESS_STEP_BYTES = 256L * 1024L
        private val NEXT_NOTIFICATION_ID = AtomicInteger(3000)
    }
}
