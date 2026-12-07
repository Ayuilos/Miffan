package me.ayuilos.miffan.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import me.ayuilos.miffan.data.repository.WorkspaceFileTransferManager
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/** Handles the cancel action on the workspace file transfer notification without starting an FGS from background. */
class WorkspaceTransferCancelReceiver : BroadcastReceiver(), KoinComponent {
    private val transferManager: WorkspaceFileTransferManager by inject()

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CANCEL) return
        val transferId = intent.getStringExtra(EXTRA_TRANSFER_ID)
        if (transferId != null) {
            transferManager.cancel(transferId)
        } else {
            transferManager.cancelAll()
        }
    }

    companion object {
        const val ACTION_CANCEL = "me.ayuilos.miffan.action.WORKSPACE_TRANSFER_CANCEL"
        const val EXTRA_TRANSFER_ID = "transfer_id"
    }
}
