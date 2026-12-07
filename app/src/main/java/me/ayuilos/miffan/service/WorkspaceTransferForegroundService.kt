package me.ayuilos.miffan.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.ayuilos.miffan.data.repository.WorkspaceFileTransferManager
import me.ayuilos.miffan.utils.WorkspaceTransferNotifications
import org.koin.android.ext.android.inject

/** Keeps the process alive and mirrors active workspace file transfer progress in the notification shade. */
class WorkspaceTransferForegroundService : Service() {
    companion object {
        const val ACTION_CANCEL = "me.ayuilos.miffan.action.WORKSPACE_TRANSFER_CANCEL"
        const val EXTRA_TRANSFER_ID = "transfer_id"
        private const val TAG = "WorkspaceTransferFGS"

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, WorkspaceTransferForegroundService::class.java),
                )
            }.onFailure { Log.e(TAG, "Unable to start workspace transfer foreground service", it) }
        }
    }

    private val transferManager: WorkspaceFileTransferManager by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observer: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always satisfy startForeground first, even if a quick transfer already finished before delivery.
        try {
            val active = transferManager.transfers.value.filter { it.isActive }
            ServiceCompat.startForeground(
                this,
                WorkspaceTransferNotifications.PROGRESS_ID,
                WorkspaceTransferNotifications.progress(this, active),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        } catch (error: Exception) {
            Log.e(TAG, "Unable to enter foreground", error)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_CANCEL) {
            val transferId = intent.getStringExtra(EXTRA_TRANSFER_ID)
            if (transferId != null) transferManager.cancel(transferId) else transferManager.cancelAll()
        }

        observer?.cancel()
        observer = scope.launch {
            var lastProgressPost = 0L
            var lastActiveCount = -1
            transferManager.transfers.collect { list ->
                val active = list.filter { it.isActive }
                if (active.isEmpty()) {
                    if (stopSelfResult(startId)) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        cancel()
                    }
                    return@collect
                }
                val now = SystemClock.elapsedRealtime()
                if (active.size != lastActiveCount || now - lastProgressPost >= 1_000L) {
                    lastActiveCount = active.size
                    lastProgressPost = now
                    WorkspaceTransferNotifications.updateProgress(this@WorkspaceTransferForegroundService, active)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        transferManager.cancelAll()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
