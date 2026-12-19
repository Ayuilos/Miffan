package me.ayuilos.miffan.ui.im.computer

import android.content.res.Resources
import me.ayuilos.miffan.data.repository.relay.relaySessionClose
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.ayuilos.miffan.R
import me.ayuilos.miffan.data.ai.computer.PartnerComputer
import me.ayuilos.miffan.data.ai.computer.PartnerComputers
import me.ayuilos.miffan.data.model.ComputerUseMode
import me.ayuilos.miffan.data.repository.RemoteScreenProblem
import me.ayuilos.miffan.data.repository.RemoteScreenUnavailableException
import me.ayuilos.miffan.utils.workspaceErrorMessage
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun rememberPartnerComputer(assistantId: Uuid): State<PartnerComputer?> {
    val computers: PartnerComputers = koinInject()
    return remember(computers, assistantId) { computers.observe(assistantId) }
        .collectAsStateWithLifecycle(initialValue = null)
}

@Composable
internal fun rememberPartnerUsesPhone(assistantId: Uuid): State<Boolean> {
    val computers: PartnerComputers = koinInject()
    return remember(computers, assistantId) { computers.observeUsesPhone(assistantId) }
        .collectAsStateWithLifecycle(initialValue = false)
}

internal fun computerErrorMessage(resources: Resources, error: Throwable): String =
    (error as? me.ayuilos.miffan.data.ai.computer.DirectCaptureConsentRequiredException)?.let {
        resources.getString(R.string.im_computer_direct_capture_consent_required)
    }
        ?: (error as? me.ayuilos.miffan.data.ai.computer.CuaSpaceException)?.let { spaceErrorMessage(resources, it) }
        // The relay ended a screen that was open (idle, quota…): say so rather than "connection failed".
        ?: error.relaySessionClose()?.let { me.ayuilos.miffan.ui.pages.extensions.workspace.screen.relayScreenEnded(resources, it.reason) }
        ?: (error as? me.ayuilos.miffan.data.repository.relay.RelaySetupException)?.let {
            when (it.reason) {
                "relay_unreachable" -> resources.getString(R.string.im_computer_away_relay_unreachable)
                "bad_pairing_input" -> resources.getString(R.string.im_computer_relay_pair_bad_input)
                "fingerprint_mismatch" -> resources.getString(R.string.im_computer_relay_pair_fingerprint_mismatch, it.message.orEmpty())
                else -> resources.getString(R.string.im_computer_away_install_failed, it.reason ?: it.message.orEmpty())
            }
        }
        ?: when ((error as? RemoteScreenUnavailableException)?.problem) {
        RemoteScreenProblem.NO_GRAPHICAL_SESSION -> resources.getString(R.string.im_computer_no_desktop)
        RemoteScreenProblem.NO_VNC_SERVER -> resources.getString(R.string.im_computer_no_screen_service)
        RemoteScreenProblem.VNC_START_FAILED, RemoteScreenProblem.RDP_START_FAILED -> resources.getString(R.string.im_computer_screen_start_failed)
        RemoteScreenProblem.NO_RDP_SERVER, RemoteScreenProblem.RDP_ALREADY_CONFIGURED, RemoteScreenProblem.RDP_KEYRING_LOCKED,
        RemoteScreenProblem.RDP_CREDENTIAL_SETUP_UNAVAILABLE, RemoteScreenProblem.RDP_CERTIFICATE_CHANGED ->
            me.ayuilos.miffan.ui.pages.extensions.workspace.screen.remoteScreenSetupError(resources, error)
        RemoteScreenProblem.NO_WORKSPACE, RemoteScreenProblem.NOT_ENABLED,
        RemoteScreenProblem.BAD_ENDPOINT, RemoteScreenProblem.PASSWORD_MISSING -> resources.getString(R.string.im_computer_setup_needed)
        RemoteScreenProblem.WINDOWS_NOT_SUPPORTED -> resources.getString(R.string.im_computer_windows_unsupported)
        RemoteScreenProblem.FIREWALL_REVIEW_NEEDED, RemoteScreenProblem.FIREWALL_CHECK_FAILED, RemoteScreenProblem.STREAM_UNAVAILABLE,
        RemoteScreenProblem.RELAY_STREAM_ONLY, RemoteScreenProblem.RELAY_SCREEN_UNAVAILABLE ->
            me.ayuilos.miffan.ui.pages.extensions.workspace.screen.remoteScreenSetupError(resources, error)
        else -> me.ayuilos.miffan.ui.pages.extensions.workspace.screen.remoteSshError(resources, error)
            ?: error.workspaceErrorMessage(resources) ?: resources.getString(R.string.im_computer_connection_failed)
    }

/** Ask first / automatic / off, with what the chosen mode means. Automatic confirms first. */
@Composable
internal fun ComputerUseModeSelector(
    mode: ComputerUseMode,
    enabled: Boolean,
    onMode: (ComputerUseMode) -> Unit,
    modifier: Modifier = Modifier,
    /** False for a server or NAS without a screen: the modes then only cover commands and files. */
    screen: Boolean = true,
) {
    var confirmAuto by rememberSaveable { mutableStateOf(false) }
    val modes = listOf(
        ComputerUseMode.ASK to R.string.computer_use_mode_ask,
        ComputerUseMode.AUTO to R.string.computer_use_mode_auto,
        ComputerUseMode.OFF to R.string.computer_use_mode_off,
    )
    // One row per mode; only the chosen one explains itself, so the choice stays readable.
    Column(modifier.selectableGroup()) {
        modes.forEach { (value, label) ->
            val selected = mode == value
            Row(
                Modifier.fillMaxWidth()
                    .selectable(selected = selected, enabled = enabled, role = Role.RadioButton,
                        onClick = { if (value == ComputerUseMode.AUTO && !selected) confirmAuto = true else onMode(value) })
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RadioButton(selected = selected, onClick = null, enabled = enabled)
                Column(Modifier.weight(1f).padding(top = 1.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
                    if (selected) Text(stringResource(when (value) {
                        ComputerUseMode.ASK -> if (screen) R.string.computer_use_mode_ask_help else R.string.computer_use_mode_ask_help_no_screen
                        ComputerUseMode.AUTO -> if (screen) R.string.computer_use_mode_auto_help else R.string.computer_use_mode_auto_help_no_screen
                        ComputerUseMode.OFF -> if (screen) R.string.computer_use_mode_off_help else R.string.computer_use_mode_off_help_no_screen
                    }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (confirmAuto) AlertDialog(onDismissRequest = { confirmAuto = false },
        title = { Text(stringResource(R.string.computer_use_confirm_auto)) },
        text = { Text(stringResource(if (screen) R.string.computer_use_auto_disclosure else R.string.computer_use_auto_disclosure_no_screen)) },
        confirmButton = { TextButton(onClick = { confirmAuto = false; onMode(ComputerUseMode.AUTO) }) { Text(stringResource(R.string.common_confirm)) } },
        dismissButton = { TextButton(onClick = { confirmAuto = false }) { Text(stringResource(R.string.common_cancel)) } })
}

/** The helper's error codes for a partner's own computer (remote-helper/PROTOCOL.md), in plain words. */
private fun spaceErrorMessage(resources: Resources, error: me.ayuilos.miffan.data.ai.computer.CuaSpaceException): String =
    when (error.code) {
        "cua_missing" -> resources.getString(R.string.im_space_error_cua_missing)
        "daemon_failed", "start_failed" -> resources.getString(R.string.im_space_error_daemon)
        "needs_docker" -> resources.getString(R.string.im_space_error_docker)
        "download_failed" -> resources.getString(R.string.im_space_error_download)
        "disk_low" -> resources.getString(R.string.im_space_error_disk)
        // Windows: installing Docker Desktop, starting it in the signed-in session.
        "needs_admin" -> resources.getString(R.string.im_space_error_admin)
        "needs_login" -> resources.getString(R.string.im_space_error_login)
        "needs_restart" -> resources.getString(R.string.im_space_error_restart)
        "docker_install_failed" -> resources.getString(R.string.im_space_error_docker_install, error.message.orEmpty().removePrefix("docker_install_failed: "))
        "timeout" -> resources.getString(R.string.im_space_error_timeout)
        else -> resources.getString(R.string.im_space_error_failed, error.message.orEmpty())
    }

/**
 * In a delete-partner dialog, for a partner with its own computer on [hostName]: delete that too (the default,
 * since nobody else works in it), or keep it idle on the computer's page for another partner.
 */
@Composable
internal fun DeleteSpaceOption(hostName: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Surface(onClick = { onChange(!checked) }, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Row(Modifier.padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked, onChange)
            Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.im_space_delete_with_partner), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(if (checked) R.string.im_space_delete_with_partner_on else R.string.im_space_delete_with_partner_off, hostName),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
