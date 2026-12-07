package me.ayuilos.miffan.utils

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.Formatter
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import me.ayuilos.miffan.R
import me.ayuilos.miffan.RouteActivity
import me.ayuilos.miffan.data.repository.WorkspaceFileTransfer
import me.ayuilos.miffan.data.repository.WorkspaceTransferKind
import me.ayuilos.miffan.data.repository.WorkspaceTransferStatus
import me.ayuilos.miffan.service.WorkspaceTransferCancelReceiver
import me.ayuilos.miffan.service.WorkspaceTransferForegroundService
import me.rerere.workspace.RemoteTransferChannel

const val OPEN_WORKSPACE_ID_EXTRA = "openWorkspaceId"
const val OPEN_WORKSPACE_AREA_EXTRA = "openWorkspaceArea"
const val OPEN_WORKSPACE_PATH_EXTRA = "openWorkspacePath"
const val OPEN_WORKSPACE_SCOPE_ID_EXTRA = "openWorkspaceScopeId"
const val OPEN_WORKSPACE_HIGHLIGHT_FILE_EXTRA = "openWorkspaceHighlightFile"

/** Notifications for background workspace file exports and cache fetches. */
internal object WorkspaceTransferNotifications {
    const val PROGRESS_ID = 2010
    private const val RESULT_BASE_ID = 2011
    private const val PROGRESS_CHANNEL_ID = "workspace_file_transfers"
    private const val RESULT_CHANNEL_ID = "workspace_file_transfer_results"
    private const val TAG = "WorkspaceTransfer"

    private fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                PROGRESS_CHANNEL_ID,
                context.getString(R.string.workspace_transfer_channel_progress),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        manager.createNotificationChannel(
            NotificationChannel(
                RESULT_CHANNEL_ID,
                context.getString(R.string.workspace_transfer_channel_result),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    private fun openAppIntent(
        context: Context,
        requestCode: Int,
        transfer: WorkspaceFileTransfer? = null,
    ): PendingIntent = PendingIntent.getActivity(
        context,
        requestCode,
        Intent(context, RouteActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (transfer != null) {
                putExtra(OPEN_WORKSPACE_ID_EXTRA, transfer.workspaceId)
                putExtra(OPEN_WORKSPACE_AREA_EXTRA, transfer.area.name)
                putExtra(OPEN_WORKSPACE_PATH_EXTRA, transfer.directoryPath)
                putExtra(OPEN_WORKSPACE_HIGHLIGHT_FILE_EXTRA, transfer.fileName)
                if (transfer.scopeId != null) {
                    putExtra(OPEN_WORKSPACE_SCOPE_ID_EXTRA, transfer.scopeId)
                }
            }
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun progress(context: Context, activeTransfers: List<WorkspaceFileTransfer>): Notification {
        ensureChannels(context)
        val primary = activeTransfers.firstOrNull()
        val cancelIntent = Intent(context, WorkspaceTransferCancelReceiver::class.java)
            .setAction(WorkspaceTransferCancelReceiver.ACTION_CANCEL)
            .apply {
                if (activeTransfers.size == 1 && primary != null) {
                    putExtra(WorkspaceTransferCancelReceiver.EXTRA_TRANSFER_ID, primary.id)
                }
            }
        val cancelPending = PendingIntent.getBroadcast(
            context,
            PROGRESS_ID,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
            .setSmallIcon(context.notificationSmallIcon())
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(context, PROGRESS_ID, primary))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (primary == null) {
            return builder
                .setContentTitle(context.getString(R.string.workspace_exporting))
                .setProgress(100, 0, true)
                .build()
        }

        if (activeTransfers.size == 1) {
            val titleRes = if (primary.kind == WorkspaceTransferKind.EXPORT) {
                R.string.workspace_transfer_exporting_title
            } else {
                R.string.workspace_transfer_preparing_title
            }
            val percent = primary.progressFraction?.let { (it * 100f).toInt().coerceIn(0, 100) }
            val parts = buildList {
                val transferred = Formatter.formatShortFileSize(context, primary.transferredBytes)
                val total = primary.totalBytes?.let { Formatter.formatShortFileSize(context, it) }
                add(if (total != null) "$transferred / $total" else transferred)
                if (primary.bytesPerSecond > 0L) {
                    add("${Formatter.formatShortFileSize(context, primary.bytesPerSecond)}/s")
                }
                if (primary.p2pDirect) {
                    add(context.getString(R.string.workspace_screen_p2p_direct_badge))
                } else if (primary.relayMedia) {
                    add(context.getString(R.string.workspace_transfer_badge_relay_media))
                }
                if (primary.channel == RemoteTransferChannel.SSH_GZIP_STREAM) {
                    add(context.getString(R.string.workspace_transfer_badge_gzip))
                }
            }
            builder
                .setContentTitle(context.getString(titleRes, primary.fileName))
                .setContentText(parts.joinToString(" · "))
                .setProgress(100, percent ?: 0, percent == null)
                .addAction(0, context.getString(R.string.common_cancel), cancelPending)
        } else {
            val totalKnown = activeTransfers.all { (it.totalBytes ?: 0L) > 0L }
            val aggregateTotal = activeTransfers.sumOf { it.totalBytes ?: 0L }
            val aggregateTransferred = activeTransfers.sumOf { it.transferredBytes }
            val percent = if (totalKnown && aggregateTotal > 0L) {
                (aggregateTransferred.toDouble() / aggregateTotal * 100.0).toInt().coerceIn(0, 100)
            } else null
            val totalSpeed = activeTransfers.sumOf { it.bytesPerSecond }
            val speedText = if (totalSpeed > 0L) " · ${Formatter.formatShortFileSize(context, totalSpeed)}/s" else ""
            builder
                .setContentTitle(context.getString(R.string.workspace_transfer_multi_title, activeTransfers.size))
                .setContentText("${primary.fileName}$speedText")
                .setProgress(100, percent ?: 0, percent == null)
                .addAction(0, context.getString(R.string.workspace_transfer_cancel_all), cancelPending)
        }
        return builder.build()
    }

    fun updateProgress(context: Context, activeTransfers: List<WorkspaceFileTransfer>) =
        post(context, PROGRESS_ID, progress(context, activeTransfers))

    fun completed(context: Context, transfer: WorkspaceFileTransfer) {
        if (transfer.status != WorkspaceTransferStatus.COMPLETED && transfer.status != WorkspaceTransferStatus.FAILED) return
        runCatching {
            ensureChannels(context)
            val resultId = RESULT_BASE_ID + (transfer.id.hashCode() and 0x3FF)
            val builder = NotificationCompat.Builder(context, RESULT_CHANNEL_ID)
                .setSmallIcon(context.notificationSmallIcon())
                .setAutoCancel(true)
                .setContentIntent(openAppIntent(context, resultId, transfer))

            when (transfer.status) {
                WorkspaceTransferStatus.COMPLETED -> {
                    val size = Formatter.formatShortFileSize(context, transfer.totalBytes ?: transfer.transferredBytes)
                    val duration = formatTransferDuration(transfer.elapsedMillis)
                    val summaryRes = if (transfer.kind == WorkspaceTransferKind.EXPORT) {
                        R.string.workspace_transfer_done_summary
                    } else {
                        R.string.workspace_transfer_ready_summary
                    }
                    builder
                        .setContentTitle(context.getString(R.string.workspace_transfer_completed_title))
                        .setContentText("${transfer.fileName} · ${context.getString(summaryRes, size, duration)}")
                }
                WorkspaceTransferStatus.FAILED -> {
                    builder
                        .setContentTitle(context.getString(R.string.workspace_transfer_failed_title))
                        .setContentText("${transfer.fileName}: ${transfer.errorMessage.orEmpty()}")
                }
                WorkspaceTransferStatus.RUNNING,
                WorkspaceTransferStatus.CANCELLED,
                -> return
            }
            post(context, resultId, builder.build())
        }.onFailure { Log.e(TAG, "Unable to show workspace transfer notification", it) }
    }

    private fun post(context: Context, id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        try {
            context.getSystemService(NotificationManager::class.java).notify(id, notification)
        } catch (error: SecurityException) {
            Log.e(TAG, "Workspace transfer notification permission revoked", error)
        }
    }
}

internal fun formatTransferDuration(elapsedMillis: Long): String {
    val totalSeconds = (elapsedMillis / 1000L).coerceAtLeast(0L)
    if (totalSeconds < 1L) return "<1s"
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return when {
        hours > 0L -> "${hours}h ${minutes}m"
        minutes > 0L -> "${minutes}m ${seconds}s"
        else -> "${seconds}s"
    }
}
