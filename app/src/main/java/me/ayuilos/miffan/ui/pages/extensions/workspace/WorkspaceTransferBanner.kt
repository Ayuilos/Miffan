package me.ayuilos.miffan.ui.pages.extensions.workspace

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.ayuilos.miffan.R
import me.ayuilos.miffan.data.repository.WorkspaceFileTransfer
import me.ayuilos.miffan.data.repository.WorkspaceTransferKind
import me.ayuilos.miffan.data.repository.WorkspaceTransferStatus
import me.ayuilos.miffan.ui.theme.CustomColors
import me.ayuilos.miffan.utils.formatTransferDuration
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AlertCircle
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.workspace.RemoteTransferChannel

@Composable
internal fun WorkspaceTransferBanner(
    transfers: List<WorkspaceFileTransfer>,
    onCancel: (String) -> Unit,
    onDismiss: (String) -> Unit,
    onOpenLocation: ((WorkspaceFileTransfer) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (transfers.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        transfers.forEach { transfer ->
            WorkspaceTransferCard(
                transfer = transfer,
                onCancel = { onCancel(transfer.id) },
                onDismiss = { onDismiss(transfer.id) },
                onOpenLocation = onOpenLocation?.let { open -> { open(transfer) } },
            )
        }
    }
}

@Composable
private fun WorkspaceTransferCard(
    transfer: WorkspaceFileTransfer,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onOpenLocation: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpenLocation != null) Modifier.clickable(onClick = onOpenLocation) else Modifier),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                when (transfer.status) {
                    WorkspaceTransferStatus.COMPLETED -> Icon(
                        imageVector = HugeIcons.CheckmarkCircle02,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    WorkspaceTransferStatus.FAILED -> Icon(
                        imageVector = HugeIcons.AlertCircle,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                    else -> Unit
                }
                Text(
                    text = transfer.fileName,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (transfer.isActive) {
                    if (transfer.p2pDirect) {
                        TransferBadge(stringResource(R.string.workspace_screen_p2p_direct_badge))
                    } else if (transfer.relayMedia) {
                        TransferBadge(stringResource(R.string.workspace_transfer_badge_relay_media))
                    }
                    when (transfer.channel) {
                        RemoteTransferChannel.SSH_GZIP_STREAM ->
                            TransferBadge(stringResource(R.string.workspace_transfer_badge_gzip))
                        RemoteTransferChannel.SSH_STREAM ->
                            TransferBadge(stringResource(R.string.workspace_transfer_badge_stream))
                        else -> Unit
                    }
                }
                IconButton(
                    onClick = if (transfer.isActive) onCancel else onDismiss,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.common_cancel),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            if (transfer.directoryPath.isNotBlank()) {
                Text(
                    text = transfer.directoryPath,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 8.dp),
                )
            }

            when (transfer.status) {
                WorkspaceTransferStatus.RUNNING -> {
                    val fraction = transfer.progressFraction
                    if (fraction != null) {
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 8.dp),
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 8.dp),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val transferred = Formatter.formatShortFileSize(context, transfer.transferredBytes)
                        val total = transfer.totalBytes?.let { Formatter.formatShortFileSize(context, it) }
                        val percent = fraction?.let { " (${(it * 100f).toInt().coerceIn(0, 100)}%)" }.orEmpty()
                        Text(
                            text = if (total != null) "$transferred / $total$percent" else transferred,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val speedAndEta = buildSpeedAndEta(context, transfer)
                        if (speedAndEta != null) {
                            Text(
                                text = speedAndEta,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
                WorkspaceTransferStatus.COMPLETED -> {
                    val size = Formatter.formatShortFileSize(context, transfer.totalBytes ?: transfer.transferredBytes)
                    val duration = formatTransferDuration(transfer.elapsedMillis)
                    val summaryRes = if (transfer.kind == WorkspaceTransferKind.EXPORT) {
                        R.string.workspace_transfer_done_summary
                    } else {
                        R.string.workspace_transfer_ready_summary
                    }
                    Text(
                        text = stringResource(summaryRes, size, duration),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                }
                WorkspaceTransferStatus.FAILED -> {
                    Text(
                        text = transfer.errorMessage ?: stringResource(R.string.workspace_export_files_failed),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                }
                WorkspaceTransferStatus.CANCELLED -> {
                    Text(
                        text = stringResource(R.string.workspace_transfer_cancelled),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TransferBadge(label: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

private fun buildSpeedAndEta(context: android.content.Context, transfer: WorkspaceFileTransfer): String? {
    val speed = transfer.bytesPerSecond
    if (speed <= 0L) return null
    val speedLabel = "${Formatter.formatShortFileSize(context, speed)}/s"
    val total = transfer.totalBytes ?: return speedLabel
    val remaining = (total - transfer.transferredBytes).coerceAtLeast(0L)
    if (remaining == 0L) return speedLabel
    val etaMillis = (remaining * 1000L) / speed
    return "$speedLabel · ~${formatTransferDuration(etaMillis)}"
}
