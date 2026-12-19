package me.ayuilos.miffan.ui.im.computer

import me.ayuilos.miffan.ui.pages.extensions.workspace.screen.rdpServer
import me.ayuilos.miffan.ui.pages.extensions.workspace.screen.usesRdp
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jcraft.jsch.JSchHostKeyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.ayuilos.miffan.data.ai.computer.ComputerHolder
import me.ayuilos.miffan.data.ai.computer.ComputerPermissions
import me.ayuilos.miffan.data.ai.computer.ComputerStatusRecord
import me.ayuilos.miffan.data.ai.computer.ComputerStatusStore
import me.ayuilos.miffan.data.ai.computer.CuaUpdateState
import me.ayuilos.miffan.data.ai.computer.CuaUpdates
import me.ayuilos.miffan.data.ai.computer.CuaSpaceException
import me.ayuilos.miffan.data.ai.computer.CuaSpaceProbe
import me.ayuilos.miffan.data.ai.computer.PartnerComputers
import me.ayuilos.miffan.data.ai.computer.PartnerSpaceSetup
import me.ayuilos.miffan.data.ai.computer.PartnerSpaces
import me.ayuilos.miffan.data.ai.computer.SpaceCapacity
import me.ayuilos.miffan.data.ai.computer.SpaceSetupJob
import me.ayuilos.miffan.data.ai.computer.SpaceTier
import me.ayuilos.miffan.data.ai.computer.RemoteComputerControl
import me.ayuilos.miffan.data.ai.computer.RemoteComputerRegistry
import me.ayuilos.miffan.data.datastore.SettingsStore
import me.ayuilos.miffan.data.datastore.getAssistantById
import me.ayuilos.miffan.data.db.entity.RemoteHostAddress
import me.ayuilos.miffan.data.db.entity.RemoteHostEntity
import me.ayuilos.miffan.data.db.entity.RemoteHostRelay
import me.ayuilos.miffan.data.db.entity.RemoteScreenAuth
import me.ayuilos.miffan.data.db.entity.RemoteScreenEndpoint
import me.ayuilos.miffan.data.db.entity.SshKeyEntity
import me.ayuilos.miffan.data.remote.NearbyComputer
import me.ayuilos.miffan.data.remote.NearbyNameSource
import me.ayuilos.miffan.data.remote.NearbyNetwork
import me.ayuilos.miffan.data.remote.NearbySystem
import me.ayuilos.miffan.data.remote.nearbyBannerSystem
import me.ayuilos.miffan.data.remote.probeNearbySsh
import me.ayuilos.miffan.data.repository.RemoteCommandOutcome
import me.ayuilos.miffan.data.repository.RemoteCuaUpdateCheck
import me.ayuilos.miffan.data.repository.RemoteMachineProbe
import me.ayuilos.miffan.data.repository.KeySignInCheck
import me.ayuilos.miffan.data.repository.RemoteScreenRepository
import me.ayuilos.miffan.ui.pages.extensions.workspace.screen.RemoteStreamSetupController
import me.ayuilos.miffan.data.repository.RemoteSunshinePermission
import me.ayuilos.miffan.data.repository.WorkspaceRepository
import me.ayuilos.miffan.data.repository.relay.OFFICIAL_RELAY_URL
import me.ayuilos.miffan.data.repository.relay.RelayPhoneIdentity
import me.ayuilos.miffan.data.repository.relay.RelayProbe
import me.ayuilos.miffan.data.repository.relay.RelaySetupException
import me.ayuilos.miffan.data.repository.relay.RemoteRelaySetup
import me.ayuilos.miffan.data.repository.relay.parseRelayPairingInput
import me.ayuilos.miffan.data.repository.relay.parseSshHostFingerprint
import me.rerere.workspace.relay.RelayEndpoint
import me.rerere.workspace.relay.RelayException
import me.rerere.workspace.RemoteAuthentication
import me.rerere.workspace.RemoteConnectException
import me.rerere.workspace.RemotePasswordSignInFailure
import me.rerere.workspace.RemoteHostKey
import me.rerere.workspace.RemotePlatform
import kotlin.uuid.Uuid

/** Tries of the setup's relay trip while a just-installed connector comes online, and the wait between. */
private const val AWAY_TRIES = 6
private const val AWAY_RETRY_MILLIS = 3_000L
private const val RELAY_PAIR_TRIES = 4
private const val RELAY_PAIR_RETRY_MILLIS = 2_000L

/** Screens of "connect a computer"; the user moves between them, [ComputerSetupState.history] remembers the way back. */
enum class ComputerSetupStep {
    /** Computers on this Wi-Fi (and, on request, on Tailscale), plus the ones Miffan already knows. */
    FIND,
    /** Type an address; also the connection settings of a saved computer. */
    MANUAL,
    /** Connect directly through a relay (guided script or manual connector CLI) without an initial LAN SSH. */
    RELAY_PAIR,
    /** The account of a Mac or Linux computer; one that already lets Miffan's key in goes straight on. */
    SIGN_IN,
    /** The password for that account, when Miffan's key is not let in yet. */
    PASSWORD,
    /** Run one command on the computer so Miffan's key may sign in. */
    KEY,
    /** Run the setup script on a Windows computer, which also authorizes Miffan's key. */
    WINDOWS,
    /** Only when a saved computer's identity changed: a strong warning before trusting the new one. */
    VERIFY,
    /** Everything the partner needs, checked and fixed in one list. */
    READY,
    /** Whether this computer can also be reached away from home, through a relay; then its setup and a test trip. */
    AWAY,
    /** Who gets the computer, under the live screen. */
    SHARE,
    /** Whether the partners use the computer's own desktop or get their own computer (a cua Space) on it. */
    HOW,
    /** cua is missing, or the computer cannot run Spaces yet: what to install or fix first. */
    SPACE_INSTALL,
    /** The partners' own computers are being made; this goes on after the page closes. */
    SPACE_PREPARE,
    /** Their own computers are made but cannot reach the internet. */
    SPACE_NETWORK,
    SPACE_DONE,
    DONE,
}

/** What binding a computer would replace: the phone's own workspace, or another computer. */
/** A mini box [partnerId] works in now, on [hostName], which the choice on [ComputerSetupStep.HOW] would take it away from. */
data class OldSpace(val partnerId: Uuid, val workspaceId: String, val hostName: String)

sealed interface ReplacedBinding {
    data object Phone : ReplacedBinding
    data class Computer(val name: String) : ReplacedBinding
}

/** Long-running work, shown as progress; at most one runs at a time. */
enum class ComputerSetupTask {
    CREATING_KEY, LOOKING_UP, CONNECTING, VERIFYING, PREPARING, INSTALLING, SAVING, CHECKING, BINDING, OPENING_SETTINGS,
    /** Setting up the relay on [ComputerSetupStep.AWAY]; its own progress list shows the stages. */
    RELAY,
}

/** Reads the Mac's grants every few seconds for just over three minutes (matching `permissions grant`). */
private const val PERMISSION_WATCH_INTERVAL_MS = 3_000L
private const val DOCKER_INSTALL_POLL_MILLIS = 3_000L
private const val PERMISSION_WATCH_ROUNDS = 65

/** Tries with the key when the user comes back from the computer; few, so sshd's failure limits stay far away. */
private const val QUIET_KEY_TRIES = 4

/** Sharing in System Settings; the second form is for macOS 12 and older. */
private const val MAC_SHARING_SETTINGS_COMMAND =
    "open 'x-apple.systempreferences:com.apple.Sharing-Settings.extension' 2>/dev/null || open /System/Library/PreferencePanes/SharingPref.prefPane"

/** The computer being connected, as found nearby or typed in, before or after Miffan saved it. */
data class SetupTarget(
    val name: String,
    val host: String,
    val port: Int,
    val system: NearbySystem = NearbySystem.UNKNOWN,
    val network: NearbyNetwork = NearbyNetwork.LOCAL,
    /** The name came from a network lookup or the address; the computer's own name replaces it after sign-in. */
    val nameGuessed: Boolean = false,
    /** The SSH identity seen while finding it, unverified; tells apart two systems at one address. */
    val hostKey: String? = null,
)

/**
 * The relay setup on [ComputerSetupStep.AWAY]: [stage] 0 installs the connector, 1 allows this
 * phone, 2 tries the relay once, 3 is finished. [failed] means the try did not get through.
 */
data class AwayProgress(val stage: Int, val failed: Boolean = false, val probe: RelayProbe? = null) {
    val finished: Boolean get() = stage >= 3
}

data class ComputerSetupState(
    val step: ComputerSetupStep = ComputerSetupStep.FIND,
    /** Null while [ComputerSetupStep.AWAY] still asks; set once the relay setup started. */
    val away: AwayProgress? = null,
    /** Screens to go back to, most recent last; empty means back leaves the setup. */
    val history: List<ComputerSetupStep> = emptyList(),
    val task: ComputerSetupTask? = null,
    val error: Throwable? = null,
    val target: SetupTarget? = null,
    /** The account typed so far, carried between the sign-in screens. */
    val username: String = "",
    val hostId: String? = null,
    /** Shown on [ComputerSetupStep.VERIFY]: the computer's new identity. */
    val hostKey: RemoteHostKey? = null,
    val workspaceId: String? = null,
    val probe: RemoteMachineProbe? = null,
    /** The host identity [probe] was read from; high-performance setup refuses a different one. */
    val hostRevision: String? = null,
    val install: RemoteCommandOutcome? = null,
    /** macOS grants of the remote cua-driver; null on Linux or before checking. */
    val permissions: ComputerPermissions? = null,
    /** True while polling after `requestMacPermissions()` launched the Mac permission flow. */
    val waitingForMacPermissions: Boolean = false,
    /** The account Screen Sharing signs in with on a Mac, once saved. */
    val macAccount: String? = null,
    /** What the partner saw in the read-only check. */
    val partnerView: Bitmap? = null,
    val partnerChecked: Boolean = false,
    /** Editing a saved computer's connection settings. */
    val editing: Boolean = false,
    /** Windows only: Sunshine is installed, running, encrypted and paired for [hostRevision]. */
    val streamReady: Boolean = false,
    /** The user's choice of whether this computer has a screen to use; null follows what the check found. */
    val wantsScreen: Boolean? = null,
    /** The computer does not take passwords: [ComputerSetupStep.KEY] says so and is the only way in. */
    val passwordRefused: Boolean = false,
    /** [ComputerSetupStep.KEY]: the computer did not accept Miffan's key (yet). */
    val keyRefused: Boolean = false,
    /** [ComputerSetupStep.MANUAL]: nothing answered as a computer with remote login at that address. */
    val unreachable: Boolean = false,
    /** The computer's cua-driver release check; null before it ran or when the computer could not ask. */
    val updateCheck: RemoteCuaUpdateCheck? = null,
    /** Partners picked on [ComputerSetupStep.SHARE], carried to [ComputerSetupStep.HOW]. */
    val sharePartners: List<Uuid> = emptyList(),
    /** [ComputerSetupStep.HOW]: give each partner its own computer (the default) rather than the desktop. */
    val useSpace: Boolean = true,
    /** What the computer offers for Spaces, from the helper. */
    val spaceProbe: CuaSpaceProbe? = null,
    /** Memory already given to other partners' Spaces on this computer. */
    val spaceUsedMemoryMb: Int = 0,
    /** The size the user picked; null follows [recommendedTier]. */
    val pickedTier: SpaceTier? = null,
    /** The Linux family of the computer, read when Docker needs fixing; null when unknown or not read. */
    val spaceFamily: LinuxFamily? = null,
    /** Only mini boxes on this computer: its desktop is neither checked nor offered. */
    val spaceOnly: Boolean = false,
    /** [ComputerSetupStep.HOW]: partners whose old mini box goes once they have their new computer; the others' stay idle. */
    val retireOldSpaces: Set<Uuid> = emptySet(),
) {
    /** What this computer can give the new Spaces; null until the check ran or when it could not tell. */
    val spaceCapacity: SpaceCapacity? get() = SpaceCapacity.from(spaceProbe?.host)
    val recommendedTier: SpaceTier get() =
        spaceCapacity?.recommend(spaceUsedMemoryMb, sharePartners.size) ?: SpaceTier.DEFAULT
    val spaceTier: SpaceTier get() = pickedTier ?: recommendedTier

    val busy: Boolean get() = task != null
    /** The computer's system: what the check found, else what finding it suggested. */
    val system: NearbySystem get() = when (probe?.os) {
        "macos" -> NearbySystem.MAC
        "windows" -> NearbySystem.WINDOWS
        "linux" -> NearbySystem.LINUX
        else -> target?.system ?: NearbySystem.UNKNOWN
    }
    val isMac: Boolean get() = probe?.os?.let { it == "macos" } ?: (target?.system == NearbySystem.MAC)
    val isWindows: Boolean get() = probe?.os?.let { it == "windows" } ?: (target?.system == NearbySystem.WINDOWS)

    val sessionReady: Boolean get() = probe?.session?.present == true
    /**
     * GNOME and KDE need their RDP server installed (Miffan starts it); other desktops need a VNC
     * server, and macOS Screen Sharing must also be switched on (the helper cannot start it).
     */
    val screenServiceReady: Boolean get() = probe?.let { probe ->
        // Sunshine is the only screen a Windows computer has.
        if (probe.os == "windows") return@let streamReady
        if (probe.usesRdp) return@let probe.rdpServer != null
        val vnc = probe.vnc
        vnc.server != null && vnc.server != "none" && (vnc.server != "macos-screen-sharing" || vnc.running)
    } == true
    val cuaReady: Boolean get() = probe?.cua?.ok == true

    /**
     * Whether the partner gets the screen. Off, the computer is used through commands only, as on a
     * server or NAS without a display, and the screen checks are skipped. Until the user chooses, it
     * is on unless the check found no desktop.
     */
    val usesScreen: Boolean get() = wantsScreen ?: probe?.session?.present ?: true

    /** Desktop, screen service and cua-driver: what the probe can see. */
    val machineReady: Boolean get() = sessionReady && screenServiceReady && cuaReady
    val macAccountReady: Boolean get() = !isMac || macAccount != null
    val grantsReady: Boolean get() = !isMac || permissions?.complete == true

    /** Everything [ComputerSetupStep.READY] lists is done, or there is nothing to check. */
    val ready: Boolean get() = probe != null && (!usesScreen || (machineReady && macAccountReady && grantsReady))

    /** Required items of [ComputerSetupStep.READY] still to do; zero when [ready]. */
    val pendingCount: Int get() {
        val probe = probe ?: return 0
        if (!usesScreen) return 0
        val screen = sessionReady && screenServiceReady && probe.session.lockState != "locked"
        return listOf(screen, cuaReady, macAccountReady, grantsReady).count { !it }
    }

    /** A newer cua-driver release a working driver may update to; null when it is current or unknown. */
    val cuaUpdateTo: String? get() = updateCheck?.takeIf { cuaReady && it.updateAvailable }?.latestVersion
        ?.takeIf { it.isNotBlank() && it != probe?.cua?.version }
}

/**
 * Where the setup starts. With [assistantId] it ends by offering the computer to that partner; without
 * it (opened from "my computers") any partners, or none. [hostId] starts on that saved computer: with
 * [edit] at its connection settings, otherwise by connecting and checking it.
 */
data class ComputerSetupArgs(
    val assistantId: Uuid? = null,
    val hostId: String? = null,
    val edit: Boolean = false,
    /** The user turned the screen on for [hostId]: the check starts with it on even without a desktop found. */
    val screen: Boolean = false,
    /**
     * The status page of the saved computer [hostId]: the same checks, read as a report on a computer
     * already set up, with updates offered, and no way on to sharing.
     */
    val status: Boolean = false,
    /**
     * Give [assistantId] a mini box on the saved computer [hostId]: once connected, straight to choosing its
     * size, past the desktop's checks (a mini box needs none of them).
     */
    val space: Boolean = false,
    /** Set up the relay for the saved computer [hostId]: once connected, straight to [ComputerSetupStep.AWAY]. */
    val away: Boolean = false,
)

/**
 * Guides the user through connecting a computer and giving it to partners. The UI shows [state] and
 * collects input; anything that runs software on the computer, stores a credential or changes a
 * partner happens here and only on an explicit user action. A computer's identity is trusted the
 * first time Miffan connects to it; a changed identity stops at [ComputerSetupStep.VERIFY].
 */
class ComputerSetupVM(
    private val args: ComputerSetupArgs,
    private val workspaces: WorkspaceRepository,
    private val screens: RemoteScreenRepository,
    private val registry: RemoteComputerRegistry,
    private val settingsStore: SettingsStore,
    private val partnerComputers: PartnerComputers,
    private val cuaUpdates: CuaUpdates,
    private val statuses: ComputerStatusStore,
    private val control: RemoteComputerControl,
    private val spaces: PartnerSpaces,
    private val spaceSetup: PartnerSpaceSetup,
    private val relaySetup: RemoteRelaySetup,
) : ViewModel() {
    /** The partner this setup is for; null when opened from "my computers". */
    val assistantId: Uuid? get() = args.assistantId

    private val _state = MutableStateFlow(
        if (args.hostId != null && args.edit) ComputerSetupState(
            step = ComputerSetupStep.MANUAL, hostId = args.hostId, editing = true,
        ) else ComputerSetupState(),
    )
    val state: StateFlow<ComputerSetupState> = _state.asStateFlow()

    /** Computers Miffan already knows. */
    val hosts: StateFlow<List<RemoteHostEntity>> = workspaces.listHostsFlow()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Miffan's own key, made on first need; the key and Windows screens show its public half. */
    private val _appKey = MutableStateFlow<SshKeyEntity?>(null)
    val appKey: StateFlow<SshKeyEntity?> = _appKey.asStateFlow()

    /** This phone's public relay device identity, loaded on demand for relay-first pairing. */
    private val _relayPhone = MutableStateFlow<RelayPhoneIdentity?>(null)
    val relayPhone: StateFlow<RelayPhoneIdentity?> = _relayPhone.asStateFlow()

    /**
     * What the partner is bound to now, when it is not the workspace being set up; binding replaces
     * it, so the UI says so before the user confirms.
     */
    val replacedBinding: StateFlow<ReplacedBinding?> = combine(settingsStore.settingsFlow, workspaces.listFlow(), hosts, _state) { settings, list, hostList, state ->
        val bound = settings.getAssistantById(assistantId ?: return@combine null)?.workspaceId?.toString() ?: return@combine null
        if (bound == state.workspaceId) return@combine null
        val workspace = list.find { it.id == bound } ?: return@combine null
        if (!workspace.isRemote) ReplacedBinding.Phone
        else ReplacedBinding.Computer(hostList.find { it.id == workspace.remoteHostId }?.name ?: workspace.name)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * The picked partners' mini boxes that the choice on [ComputerSetupStep.HOW] leaves without a partner: any of
     * them for new mini boxes, those on other computers for this desktop (partners already on this computer keep theirs).
     */
    val oldSpaces: StateFlow<List<OldSpace>> = combine(settingsStore.settingsFlow, workspaces.listFlow(), hosts, _state) { settings, list, hostList, state ->
        state.sharePartners.mapNotNull { partnerId ->
            val bound = settings.getAssistantById(partnerId)?.workspaceId?.toString() ?: return@mapNotNull null
            val workspace = list.find { it.id == bound }?.takeIf { it.isSpace } ?: return@mapNotNull null
            if (!state.useSpace && workspace.remoteHostId == state.hostId) return@mapNotNull null
            OldSpace(partnerId, workspace.id, hostList.find { it.id == workspace.remoteHostId }?.name ?: workspace.name)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Partners already bound to a workspace of the computer being set up. */
    val boundPartnerIds: StateFlow<Set<Uuid>> = combine(
        settingsStore.settingsFlow, workspaces.listFlow(), _state,
    ) { settings, list, state ->
        val hostId = state.hostId ?: return@combine emptySet()
        val workspaceIds = list.filter { it.isRemote && it.remoteHostId == hostId }.map { it.id }.toSet()
        settings.assistants.filter { it.workspaceId?.toString() in workspaceIds }.map { it.id }.toSet()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private var job: Job? = null

    /**
     * The password this setup signed in with, kept in memory only: a Mac's Screen Sharing signs in
     * with the same account, so the setup does not ask again.
     */
    private var signInPassword: String? = null
    /** Miffan's key, authorized through the session the password opens; see [switchToKey]. */
    private var keyToAuthorize: String? = null
    private var permissionWatch: Job? = null
    /** Workspace whose direct-capture consent was explicitly rejected by `get_desktop_state`. */
    private var consentMissingForWorkspace: String? = null
    private var rejectedVerificationAt: String? = null
    private var directCaptureProbeAttemptedFor: String? = null
    private var quietKeyTries = 0
    /** A computer saved in this setup under a guessed name, renamed once it says what it is called. */
    private var guessedNameHostId: String? = null

    /** This computer's cua-driver update, running or finished; null when there is none. */
    val cuaUpdate: StateFlow<CuaUpdateState?> = combine(cuaUpdates.states, _state) { updates, state -> state.hostId?.let { updates[it] } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The partner turn using this computer now; updating would cut it off. */
    val partnerUsing: StateFlow<ComputerHolder?> = combine(control.holders, _state) { holders, state -> state.hostId?.let { holders[it] } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val streamSetup = RemoteStreamSetupController(screens, viewModelScope)
    /** Optional high-performance mode for the computer being set up; see [RemoteStreamSetupController]. */
    val streamSetups = streamSetup.states

    init {
        // Windows readiness depends on Sunshine, which the stream controller tracks per host and revision.
        viewModelScope.launch {
            streamSetup.states.collect { setups ->
                _state.update { current ->
                    val setup = current.hostId?.let { setups[it] }?.takeIf { it.connectionRevision == current.hostRevision }
                    current.copy(streamReady = setup?.streamReady == true)
                }
            }
        }
        // An update that finished (here or after leaving) brings the computer's state as it is now.
        viewModelScope.launch {
            cuaUpdate.collect { update ->
                val probe = when (update) {
                    is CuaUpdateState.Updated -> update.probe
                    is CuaUpdateState.Failed -> update.probe
                    else -> null
                } ?: return@collect
                _state.update { if (it.step == ComputerSetupStep.READY) it.copy(probe = probe, updateCheck = null) else it }
                if (_state.value.step == ComputerSetupStep.READY) {
                    try {
                        afterProbe()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                    }
                }
            }
        }
        // The computer's page shows what the last check found without connecting.
        viewModelScope.launch {
            _state.map { state ->
                val hostId = state.hostId
                if (hostId == null || state.step != ComputerSetupStep.READY || state.probe == null || state.busy) null
                else Triple(hostId, state.pendingCount, state.cuaUpdateTo)
            }.distinctUntilChanged().collect { found ->
                val (hostId, pending, updateTo) = found ?: return@collect
                statuses.put(hostId, ComputerStatusRecord(System.currentTimeMillis(), pending, updateTo))
            }
        }
        when {
            args.hostId != null && args.edit -> viewModelScope.launch {
                workspaces.getHostById(args.hostId)?.let { host -> _state.update { it.copy(target = host.target(), username = host.username) } }
            }
            args.hostId != null -> chooseHost(args.hostId)
        }
        if (args.hostId != null && args.away) viewModelScope.launch {
            val connected = _state.first { it.hostId == args.hostId && it.workspaceId != null && !it.busy }
            if (connected.error == null) _state.update { it.copy(step = ComputerSetupStep.AWAY, history = emptyList()) }
        }
    }

    /** Opened only for the relay (see [ComputerSetupArgs.away]): leaving the step leaves the page. */
    val awayOnly: Boolean get() = args.away

    private fun withProbedHost(action: (hostId: String, revision: String) -> Unit) {
        val state = _state.value
        action(state.hostId ?: return, state.hostRevision ?: return)
    }
    fun checkStream() = withProbedHost(streamSetup::check)
    fun pairStream(interruptActiveStream: Boolean = false) =
        withProbedHost { hostId, revision -> streamSetup.pair(hostId, revision, interruptActiveStream) }
    fun dismissStreamInterrupt() = _state.value.hostId?.let(streamSetup::dismissInterrupt)
    fun cancelStreamPairing() = streamSetup.cancelPairing()
    /** Called only from the confirmation that shows exactly what changes on the computer. */
    fun enforceStreamEncryption() = withProbedHost(streamSetup::enforceEncryption)
    fun enableStream() = withProbedHost { hostId, _ -> streamSetup.setEnabled(hostId, true) }
    fun startSunshine() = withProbedHost(streamSetup::start)
    fun openSunshineSettings(permission: RemoteSunshinePermission) =
        withProbedHost { hostId, revision -> streamSetup.openPermissionSettings(hostId, revision, permission) }

    /** Whether this is a saved computer's status page; see [ComputerSetupArgs.status]. */
    val statusPage: Boolean get() = args.status

    /** The user is looking at the status; finished updates notify only when nobody is. */
    fun watchUpdates(): () -> Unit = _state.value.hostId?.let(cuaUpdates::watch) ?: {}

    /**
     * Updates the installed cua-driver, now or once [partnerUsing] is done with the computer; call only
     * after the user confirmed [cuaInstallCommand]. The update goes on after this page closes.
     */
    fun updateCuaDriver() {
        val state = _state.value
        val cua = state.probe?.cua ?: return
        cuaUpdates.start(state.hostId ?: return, state.hostRevision ?: return, cua.path, cua.version,
            state.cuaUpdateTo ?: state.updateCheck?.latestVersion)
    }

    fun cancelWaitingUpdate() = _state.value.hostId?.let(cuaUpdates::cancelWaiting)

    /** The exact command [installCuaDriver] runs, for the confirmation dialog. */
    fun cuaInstallCommand(): String = RemoteScreenRepository.cuaDriverCommand(
        if (_state.value.probe?.os == "windows") RemotePlatform.WINDOWS else RemotePlatform.POSIX)

    fun dismissError() = _state.update { it.copy(error = null) }

    /** Back one screen; false when there is none and the setup should close. Saved computers stay saved. */
    fun back(): Boolean {
        val state = _state.value
        if (state.busy || state.history.isEmpty()) return false
        _state.update {
            val step = it.history.last()
            // Back at the checks, the desktop is on offer again.
            it.copy(step = step, history = it.history.dropLast(1), error = null, keyRefused = false, unreachable = false,
                spaceOnly = it.spaceOnly && step != ComputerSetupStep.READY)
        }
        return true
    }

    private fun go(step: ComputerSetupStep, update: (ComputerSetupState) -> ComputerSetupState = { it }) = _state.update {
        val next = update(it)
        if (it.step == step) next.copy(error = null) else next.copy(step = step, history = next.history + it.step, error = null)
    }

    // ---- Finding the computer ----

    /** A computer found nearby: a saved one is checked again, a new one asks for the account. */
    fun pickNearby(computer: NearbyComputer) {
        if (_state.value.busy) return
        hosts.value.savedMatch(computer)?.let {
            chooseHost(it.id, fromList = true)
            return
        }
        val target = SetupTarget(computer.name ?: defaultComputerName(computer.host), computer.host, computer.port,
            computer.system, computer.network, nameGuessed = computer.nameSource != NearbyNameSource.MDNS, hostKey = computer.hostKey)
        go(if (computer.system == NearbySystem.WINDOWS) ComputerSetupStep.WINDOWS else ComputerSetupStep.SIGN_IN) {
            // Another computer's account is no guess for this one.
            val sameComputer = it.hostId == null && it.target?.host == computer.host
            it.copy(target = target, hostId = null, passwordRefused = false, keyRefused = false,
                username = if (sameComputer) it.username else "")
        }
    }

    fun addManually() = go(ComputerSetupStep.MANUAL) { it.copy(unreachable = false, username = if (it.hostId == null) it.username else "") }

    fun pairViaRelay() = go(ComputerSetupStep.RELAY_PAIR) { it.copy(unreachable = false, keyRefused = false) }

    /** Ensures Miffan's SSH key and this phone's relay device public identity are loaded. */
    fun ensureRelayPairReady() {
        ensureAppKey()
        if (_relayPhone.value != null) return
        viewModelScope.launch {
            try {
                _relayPhone.value = relaySetup.phoneIdentity()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(error = error) }
            }
        }
    }

    /**
     * An address typed in: asks the port whether it is a computer with remote login, without
     * signing in, and continues with the screen that fits its system.
     */
    fun submitManual(address: String, port: Int, username: String, name: String) = run(ComputerSetupTask.LOOKING_UP) {
        val banner = probeNearbySsh(address, port, connectTimeoutMillis = 4_000, bannerTimeoutMillis = 4_000)
        if (banner == null) {
            _state.update { it.copy(unreachable = true, target = SetupTarget(name.ifBlank { defaultComputerName(address) }, address, port)) }
            return@run
        }
        val system = nearbyBannerSystem(banner).system
        val target = SetupTarget(name.ifBlank { defaultComputerName(address) }, address, port, system, nameGuessed = name.isBlank())
        go(if (system == NearbySystem.WINDOWS) ComputerSetupStep.WINDOWS else ComputerSetupStep.SIGN_IN) {
            it.copy(target = target, username = username.ifBlank { it.username }, unreachable = false)
        }
    }

    /** Nothing answered: a Windows computer gets remote login from the setup script. */
    fun continueAsWindows() = go(ComputerSetupStep.WINDOWS) {
        it.copy(target = it.target?.copy(system = NearbySystem.WINDOWS), unreachable = false)
    }

    /** Saves a saved computer's address, port, account and name, then checks it again. */
    fun saveConnection(name: String, address: String, port: Int, username: String) = run(ComputerSetupTask.SAVING) {
        val hostId = requireNotNull(_state.value.hostId)
        val finalName = name.trim().ifBlank {
            if (address.isNotBlank()) defaultComputerName(address) else currentHost().name
        }
        check(workspaces.updateHost(hostId, finalName, address, port, username)) { "Computer not found" }
        if (name.isNotBlank()) guessedNameHostId = null
        connect(requireNotNull(workspaces.getHostById(hostId)) { "Computer not found" })
    }

    /** Connection settings: sign in again, with a password, key, or relay pairing. */
    fun changeSignIn() {
        val state = _state.value
        val target = state.target ?: return
        go(when {
            target.host.isBlank() -> ComputerSetupStep.RELAY_PAIR
            target.system == NearbySystem.WINDOWS -> ComputerSetupStep.WINDOWS
            else -> ComputerSetupStep.SIGN_IN
        })
    }

    /** A saved computer: connect and check it. */
    fun chooseHost(hostId: String, fromList: Boolean = false) = run(ComputerSetupTask.CONNECTING) {
        val host = requireNotNull(workspaces.getHostById(hostId)) { "Computer not found" }
        _state.update {
            // Checking a saved computer opens straight on its checks, which show the connection.
            val base = if (fromList) it else ComputerSetupState(step = ComputerSetupStep.READY)
            base.copy(hostId = host.id, target = host.target(), username = host.username, task = ComputerSetupTask.CONNECTING,
                wantsScreen = true.takeIf { args.screen && hostId == args.hostId })
        }
        connect(host)
    }

    // ---- Signing in ----

    fun setUsername(username: String) = _state.update { it.copy(username = username) }

    /**
     * The account, first: a computer that still has Miffan's key (added before, deleted from the phone
     * but not from the computer) signs in with it and never asks for the password.
     */
    fun continueWithAccount(username: String) = run(ComputerSetupTask.CONNECTING) {
        val target = requireNotNull(_state.value.target) { "No computer chosen" }
        _state.update { it.copy(username = username) }
        val keyId = _appKey.value?.id ?: workspaces.listSshKeysFlow().first().firstOrNull()?.id
        val accepted = keyId != null &&
            workspaces.checkKeySignIn(target.host, target.port, username, keyId) == KeySignInCheck.ACCEPTED
        if (accepted) connect(saveHost(username, authentication = null, sshKeyId = keyId))
        else go(ComputerSetupStep.PASSWORD)
    }

    /** Sign in with Miffan's key instead of a password. */
    fun useKey() = go(ComputerSetupStep.KEY) { it.copy(passwordRefused = false, keyRefused = false) }

    /** Leave this computer and look for another; anything already saved stays saved. */
    fun findAnother() {
        if (_state.value.busy) return
        signInPassword = null
        keyToAuthorize = null
        quietKeyTries = 0
        _state.value = ComputerSetupState()
    }

    /** Windows set up without a found address: what the script printed. */
    fun setWindowsAddress(address: String) {
        val parsed = parseSshTarget(address)
        val host = parsed?.host ?: address
        _state.update {
            it.copy(target = SetupTarget(defaultComputerName(host), host, parsed?.port ?: 22, NearbySystem.WINDOWS, nameGuessed = true),
                username = parsed?.username ?: it.username)
        }
    }

    /** Makes Miffan's key if there is none yet; reuses the first one otherwise. */
    fun ensureAppKey() {
        if (_appKey.value != null) return
        viewModelScope.launch {
            try {
                _appKey.value = appKeyId().let { workspaces.getSshKeyById(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(error = error) }
            }
        }
    }

    /** Signs in once with the password, puts Miffan's key on the computer and signs in with that from then on. */
    fun signIn(username: String, password: String) = run(ComputerSetupTask.CONNECTING) {
        val keyId = appKeyId()
        signInPassword = password
        keyToAuthorize = keyId
        _state.update { it.copy(username = username) }
        connect(saveHost(username, RemoteAuthentication.Password(password), sshKeyId = null))
    }

    /**
     * The user ran the key command (or the Windows script): signs in with Miffan's key. [quiet] is
     * the automatic try when the user comes back to the app; it shows no progress and keeps quiet
     * about a refusal.
     */
    fun signInWithKey(username: String, quiet: Boolean = false) {
        if (quiet) {
            val state = _state.value
            if (state.busy || quietKeyTries >= QUIET_KEY_TRIES || username.isBlank() ||
                state.step !in setOf(ComputerSetupStep.KEY, ComputerSetupStep.WINDOWS)) return
            quietKeyTries++
        }
        run(ComputerSetupTask.CONNECTING) {
            signInPassword = null
            keyToAuthorize = null
            _state.update { it.copy(username = username, keyRefused = it.keyRefused && quiet) }
            try {
                connect(saveHost(username, authentication = null, sshKeyId = appKeyId()), quiet = quiet)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!quiet) throw error
            }
        }
    }

    /**
     * Pairs and connects to a computer directly over a relay, without an initial LAN SSH connection.
     * Verifies an out-of-band SSH fingerprint when supplied, or discovers the live host key over the
     * relay and asks the user to confirm it on [ComputerSetupStep.VERIFY] before signing in.
     */
    fun connectViaRelay(
        pairingInput: String,
        usernameInput: String,
        nameInput: String,
        customUrl: String?,
        accessCode: String?,
        fingerprintInput: String?,
    ) = run(ComputerSetupTask.CONNECTING) {
        val parsed = parseRelayPairingInput(pairingInput)
            ?: throw RelaySetupException("bad_pairing_input", "Invalid pairing code or connector hostId")
        val relayUrl = customUrl?.trim()?.takeIf { it.isNotEmpty() } ?: parsed.relayUrl ?: OFFICIAL_RELAY_URL
        val endpoint = RelayEndpoint(relayUrl, accessCode?.trim()?.takeIf { it.isNotEmpty() })
        val finalUser = usernameInput.trim().ifBlank { parsed.username.orEmpty() }
        require(finalUser.isNotEmpty()) { "Username is required" }
        val candidates = (listOfNotNull(fingerprintInput?.let(::parseSshHostFingerprint)) + parsed.fingerprints).distinct()
        val rawName = nameInput.trim().ifBlank { parsed.name?.trim().orEmpty() }
        val nameGuessed = rawName.isEmpty()

        try {
            relaySetup.checkRelay(endpoint)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw RelaySetupException("relay_unreachable", error.message ?: "Relay unreachable")
        }

        val keyId = appKeyId()
        val liveKey = discoverRelayKeyWithRetry(endpoint, parsed.hostId)
        if (candidates.isNotEmpty() && liveKey.sha256Fingerprint !in candidates) {
            throw RelaySetupException("fingerprint_mismatch", liveKey.sha256Fingerprint)
        }

        val relay = RemoteHostRelay(
            url = endpoint.baseUrl,
            hostId = parsed.hostId,
            accessToken = endpoint.accessToken?.takeIf { it.isNotEmpty() },
        )
        val existing = _state.value.hostId?.let { workspaces.getHostById(it) }
            ?: hosts.value.find { it.relay?.hostId == parsed.hostId }
        val trustedSha = liveKey.sha256Fingerprint.takeIf {
            candidates.isNotEmpty() || existing?.trustedHostKeySha256 == liveKey.sha256Fingerprint
        }
        val host = if (existing != null) {
            val keepName = nameInput.trim().ifBlank { existing.name }
            check(workspaces.updateRelayHost(existing.id, keepName, finalUser, keyId, relay, trustedSha)) { "Computer not found" }
            requireNotNull(workspaces.getHostById(existing.id)) { "Computer not found" }
        } else {
            val baseName = rawName.ifBlank { "Relay ${parsed.hostId.take(6)}" }
            val finalName = if (nameInput.isBlank()) uniqueRelayHostName(baseName) else baseName
            workspaces.createRelayHost(finalName, finalUser, keyId, relay, trustedSha).also {
                if (nameGuessed) guessedNameHostId = it.id
            }
        }
        _state.update { it.copy(hostId = host.id, target = host.target(), username = finalUser, keyRefused = false) }
        if (trustedSha == null) {
            go(ComputerSetupStep.VERIFY) { it.copy(hostKey = liveKey) }
        } else {
            connectAndProbe(host.id)
        }
    }

    private suspend fun discoverRelayKeyWithRetry(endpoint: RelayEndpoint, relayHostId: String): RemoteHostKey {
        for (attempt in 1..RELAY_PAIR_TRIES) {
            try {
                return workspaces.discoverHostKeyThroughRelay(endpoint, relayHostId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val offline = generateSequence<Throwable>(error) { it.cause }.take(16)
                    .filterIsInstance<RelayException>()
                    .any { it.reason == "host_offline" || it.reason == "host_timeout" }
                if (offline && attempt < RELAY_PAIR_TRIES) {
                    delay(RELAY_PAIR_RETRY_MILLIS)
                    continue
                }
                throw error
            }
        }
        error("Unreachable relay discovery loop")
    }

    private fun uniqueRelayHostName(base: String): String {
        val taken = hosts.value.mapTo(hashSetOf()) { it.name.lowercase() }
        if (base.lowercase() !in taken) return base
        return generateSequence(2) { it + 1 }.map { "$base $it" }.first { it.lowercase() !in taken }
    }

    /** Trusts the changed identity the user was warned about; refused if the live key differs from it. */
    fun trustAndConnect() = run(ComputerSetupTask.VERIFYING) {
        val host = currentHost()
        val key = requireNotNull(_state.value.hostKey) { "No fingerprint to trust" }
        check(workspaces.trustHostKey(host.id, key.sha256Fingerprint)) { "Computer not found" }
        connectAndProbe(host.id)
    }

    /** Before the screens that sign in; same key as the command shows. */
    private suspend fun appKeyId(): String {
        _appKey.value?.let { return it.id }
        val existing = workspaces.listSshKeysFlow().first()
        val key = existing.firstOrNull() ?: run {
            val taken = existing.map { it.name }.toSet()
            val name = generateSequence(1) { it + 1 }.map { if (it == 1) "Miffan" else "Miffan $it" }.first { it !in taken }
            workspaces.generateSshKey(name)
        }
        _appKey.value = key
        return key.id
    }

    /**
     * The computer being set up, saved with this sign-in: the one already saved in this setup or
     * with the same address and account, else a new one.
     */
    private suspend fun saveHost(username: String, authentication: RemoteAuthentication?, sshKeyId: String?): RemoteHostEntity {
        val state = _state.value
        val target = requireNotNull(state.target) { "No computer chosen" }
        val existing = state.hostId?.let { workspaces.getHostById(it) }
            ?: hosts.value.find {
                it.host == target.host && it.port == target.port && it.username == username &&
                    (target.hostKey == null || it.trustedHostKeySha256 == null || it.trustedHostKeySha256 == target.hostKey)
            }
        val host = if (existing != null) {
            check(workspaces.updateHost(existing.id, existing.name, existing.host, existing.port, username,
                authentication = authentication, sshKeyId = sshKeyId)) { "Computer not found" }
            requireNotNull(workspaces.getHostById(existing.id)) { "Computer not found" }
        } else {
            workspaces.createHost(target.name, target.host, target.port, username, authentication = authentication, sshKeyId = sshKeyId)
                .also { if (target.nameGuessed) guessedNameHostId = it.id }
        }
        if (target.system == NearbySystem.WINDOWS) workspaces.noteUnverifiedHostPlatform(host.id, RemotePlatform.WINDOWS)
        _state.update { it.copy(hostId = host.id) }
        return host
    }

    /** Trusts a computer's identity the first time, then connects; see [connectAndProbe]. */
    private suspend fun connect(host: RemoteHostEntity, quiet: Boolean = false) {
        if (host.trustedHostKeySha256 == null) {
            val key = workspaces.discoverHostKey(host.id)
            check(workspaces.trustHostKey(host.id, key.sha256Fingerprint)) { "Computer not found" }
        }
        connectAndProbe(host.id, quiet)
    }

    private suspend fun connectAndProbe(hostId: String, quiet: Boolean = false) {
        if (!quiet) _state.update { it.copy(task = ComputerSetupTask.CONNECTING) }
        try {
            check(workspaces.testHost(hostId)) { "Connection failed" }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val chain = generateSequence<Throwable>(error) { it.cause }
            val connect = chain.firstNotNullOfOrNull { it as? RemoteConnectException }
            when {
                chain.any { it is JSchHostKeyException } -> {
                    // A saved computer answered with another identity: warn, never trust silently.
                    val key = workspaces.discoverHostKey(hostId)
                    go(ComputerSetupStep.VERIFY) { it.copy(hostKey = key) }
                }
                connect?.passwordSignIn == RemotePasswordSignInFailure.NOT_OFFERED ->
                    go(ComputerSetupStep.KEY) { it.copy(passwordRefused = true, keyRefused = false) }
                // A saved computer that no longer accepts its sign-in (a changed password, a wrong
                // account) asks to sign in again instead of stopping at an error.
                !quiet && _state.value.step == ComputerSetupStep.FIND && connect != null &&
                    (connect.passwordSignIn != null || connect.message?.startsWith("Auth ") == true) -> {
                    val keyed = workspaces.getHostById(hostId)?.sshKeyId != null
                    if (keyed) go(ComputerSetupStep.KEY) { it.copy(passwordRefused = false, keyRefused = true) }
                    else {
                        go(ComputerSetupStep.PASSWORD) { it.copy(passwordRefused = false, keyRefused = false) }
                        _state.update { it.copy(error = error) }
                    }
                }
                _state.value.step in setOf(ComputerSetupStep.KEY, ComputerSetupStep.WINDOWS, ComputerSetupStep.RELAY_PAIR) &&
                    connect != null && connect.passwordSignIn == null && connect.message?.startsWith("Auth ") == true ->
                    _state.update { it.copy(keyRefused = !quiet || it.keyRefused) }
                _state.value.step == ComputerSetupStep.VERIFY && connect != null && connect.passwordSignIn == null &&
                    connect.message?.startsWith("Auth ") == true && workspaces.getHostById(hostId)?.host.isNullOrBlank() ->
                    go(ComputerSetupStep.RELAY_PAIR) { it.copy(keyRefused = true) }
                quiet -> Unit
                else -> throw error
            }
            return
        }
        val workspaceId = partnerComputers.ensureComputerWorkspace(hostId)
        keyToAuthorize?.let { keyId ->
            keyToAuthorize = null
            switchToKey(hostId, workspaceId, keyId)
        }
        // A screen already in use stays on even if the desktop is signed out right now.
        val host = workspaces.getHostById(hostId)
        val macAccount = savedMacAccount(hostId)
        _state.update {
            // Back from the checks leads to choosing another computer, never to signing in again.
            it.copy(step = ComputerSetupStep.READY,
                history = listOfNotNull(ComputerSetupStep.FIND.takeIf { _ -> it.step == ComputerSetupStep.FIND || ComputerSetupStep.FIND in it.history }),
                error = null, workspaceId = workspaceId, passwordRefused = false, keyRefused = false, macAccount = macAccount,
                target = host?.target() ?: it.target, wantsScreen = it.wantsScreen ?: true.takeIf { host?.screenEnabled == true })
        }
        probe()
        val partner = args.assistantId
        if (args.space && partner != null && hostId == args.hostId && _state.value.probe != null) {
            _state.update { it.copy(spaceOnly = true, useSpace = true) }
            showHow(setOf(partner))
            // Back from choosing leaves the setup: the user came for the mini box only.
            _state.update { it.copy(history = emptyList()) }
        }
    }

    /**
     * Password sign-in: authorizes Miffan's key through the session the password opened, then signs
     * in with the key, which also deletes the saved password. Anything going wrong keeps the
     * password, which is known to work.
     */
    private suspend fun switchToKey(hostId: String, workspaceId: String, keyId: String) {
        val password = signInPassword ?: return
        val host = workspaces.getHostById(hostId) ?: return
        var keyed = false
        val switched = try {
            val key = workspaces.getSshKeyById(keyId) ?: return
            val result = workspaces.executeCommand(workspaceId, authorizeKeyCommand(key.publicKey), timeoutMillis = 20_000)
            if (result.exitCode != 0 || result.timedOut) return
            check(workspaces.updateHost(hostId, host.name, host.host, host.port, host.username, sshKeyId = keyId))
            keyed = true
            workspaces.testHost(hostId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (switched || !keyed) return
        workspaces.updateHost(hostId, host.name, host.host, host.port, host.username,
            authentication = RemoteAuthentication.Password(password))
        check(workspaces.testHost(hostId)) { "Connection failed" }
    }

    // ---- Getting ready ----

    /** Checks again; on the status page also asks for a newer cua-driver afresh. */
    fun reprobe() = run(ComputerSetupTask.PREPARING) {
        _state.value.hostId?.let(cuaUpdates::clear)
        directCaptureProbeAttemptedFor = null
        probe(freshUpdateCheck = true)
    }

    /**
     * Checks again without showing progress, while the user fixes something at the computer; the
     * result is dropped if the user started anything meanwhile. Failures are ignored: the visible
     * check reports them.
     */
    fun quietRecheck() {
        val start = _state.value
        if (start.busy || start.step != ComputerSetupStep.READY || start.ready || !start.usesScreen) return
        // Windows' screen is Sunshine, which its own setup flow checks; the probe would not see it change.
        val machineDone = start.sessionReady && start.cuaReady && (start.isWindows || start.screenServiceReady)
        if (machineDone) {
            if (!start.isMac || !start.macAccountReady || start.grantsReady) return
            if (permissionWatch?.isActive == true) return
            val workspaceId = start.workspaceId ?: return
            viewModelScope.launch {
                val grants = try {
                    readMacPermissions(workspaceId, allowScreenshotProbe = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@launch
                } ?: return@launch
                _state.update {
                    if (it.busy || it.step != ComputerSetupStep.READY || it.workspaceId != workspaceId || it.permissions?.complete == true) it
                    else it.copy(permissions = grants)
                }
            }
            return
        }
        val hostId = start.hostId ?: return
        val previousRevision = start.hostRevision
        viewModelScope.launch {
            val host = workspaces.getHostById(hostId) ?: return@launch
            val probe = try {
                screens.probeHost(host.id, host.connectionRevision)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch
            }
            var changed = false
            _state.update {
                if (it.busy || it.step != ComputerSetupStep.READY || it.hostId != hostId) it
                else it.copy(probe = probe, hostRevision = host.connectionRevision).also { changed = true }
            }
            if (changed) {
                if (host.connectionRevision != previousRevision && probe.os in setOf("linux", "macos", "windows")) {
                    streamSetup.check(host.id, host.connectionRevision)
                }
                try {
                    afterProbe()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
        }
    }

    fun setWantsScreen(wants: Boolean) {
        if (_state.value.busy) return
        _state.update { it.copy(wantsScreen = wants, error = null) }
        if (wants) viewModelScope.launch { afterProbe() }
    }

    /** Installs or upgrades cua-driver; call only after the user confirmed [cuaInstallCommand]. */
    fun installCuaDriver() = run(ComputerSetupTask.INSTALLING) {
        val host = currentHost()
        val outcome = screens.installCuaDriverOnHost(host.id, host.connectionRevision)
        _state.update { it.copy(install = outcome) }
        probe()
    }

    /** macOS: opens Sharing in System Settings on the Mac, where Screen Sharing is switched on. */
    fun openMacSharingSettings() = run(ComputerSetupTask.OPENING_SETTINGS) {
        val workspaceId = ensureWorkspaceId()
        val result = workspaces.executeCommand(workspaceId, MAC_SHARING_SETTINGS_COMMAND, timeoutMillis = 15_000)
        check(result.exitCode == 0 && !result.timedOut) { result.stderr.ifBlank { "Could not open System Settings" } }
    }

    /** Saves the macOS account Screen Sharing signs in with. */
    fun saveMacAccount(username: String, password: String) = run(ComputerSetupTask.SAVING) {
        val host = currentHost()
        screens.updateConfig(host.id, enabled = true, endpoint = RemoteScreenEndpoint.Helper,
            auth = RemoteScreenAuth.MACOS_ACCOUNT, username = username.ifBlank { host.username }, password = password)
        _state.update { it.copy(macAccount = username.ifBlank { host.username }) }
        afterProbe()
    }

    /**
     * macOS: launch `cua-driver permissions grant` outside the MCP tool path (0.77+ refuses
     * `check_permissions(prompt=true)` over MCP), then keep reading the grants (read-only) while
     * the user answers them.
     */
    fun requestMacPermissions() = run(ComputerSetupTask.CHECKING) {
        val workspaceId = ensureWorkspaceId()
        directCaptureProbeAttemptedFor = null
        screens.requestMacPermissions(workspaceId)
        val grants = runCatching { readMacPermissions(workspaceId, allowScreenshotProbe = false) }.getOrNull()
        if (grants != null) {
            _state.update {
                if (it.workspaceId == workspaceId && it.permissions?.complete != true) it.copy(permissions = grants) else it
            }
        }
        if (_state.value.permissions?.complete != true) watchMacPermissions(workspaceId)
    }

    private fun watchMacPermissions(workspaceId: String) {
        permissionWatch?.cancel()
        _state.update { if (it.workspaceId == workspaceId) it.copy(waitingForMacPermissions = true) else it }
        permissionWatch = viewModelScope.launch {
            try {
                repeat(PERMISSION_WATCH_ROUNDS) {
                    delay(PERMISSION_WATCH_INTERVAL_MS)
                    val current = _state.value
                    if (current.step != ComputerSetupStep.READY || current.workspaceId != workspaceId || current.spaceOnly) return@launch
                    if (current.busy) return@repeat
                    val grants = try {
                        readMacPermissions(workspaceId, allowScreenshotProbe = false)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        return@repeat
                    } ?: return@launch
                    _state.update {
                        if (it.workspaceId == workspaceId && !it.busy && !it.spaceOnly && it.permissions?.complete != true) {
                            it.copy(permissions = grants)
                        } else it
                    }
                    if (grants.complete) return@launch
                }
            } finally {
                _state.update { if (it.workspaceId == workspaceId) it.copy(waitingForMacPermissions = false) else it }
            }
        }
    }

    /**
     * Reads macOS grants via MCP (read-only). `check_permissions(prompt=false)` never probes
     * ScreenCaptureKit and reports `"not_checked"` when no verification file exists (e.g. macOS
     * 13/14 manual grants or upgraded Macs); when base grants are on, run a single non-prompting
     * screenshot probe so those Macs are not falsely stuck. If `get_desktop_state` explicitly
     * refused direct capture, keep `directCaptureReady = false` until a fresh verification
     * timestamp arrives or an explicit probe succeeds.
     */
    private suspend fun readMacPermissions(workspaceId: String, allowScreenshotProbe: Boolean): ComputerPermissions? {
        val raw = registry.permissions(workspaceId, prompt = false) ?: return null
        val consentMissing = consentMissingForWorkspace == workspaceId
        if (consentMissing) {
            val freshVerification = raw.directCaptureReady && raw.verifiedAt != null && raw.verifiedAt != rejectedVerificationAt
            if (freshVerification) {
                consentMissingForWorkspace = null
                rejectedVerificationAt = null
                directCaptureProbeAttemptedFor = null
                return raw
            }
            if (!allowScreenshotProbe) return raw.copy(directCaptureReady = false)
        }
        val needsProbe = (raw.baseGranted && !raw.directCaptureReady) || (consentMissing && allowScreenshotProbe)
        if (needsProbe && (allowScreenshotProbe || directCaptureProbeAttemptedFor != workspaceId)) {
            directCaptureProbeAttemptedFor = workspaceId
            try {
                registry.desktopScreenshot(workspaceId)
                if (consentMissingForWorkspace == workspaceId) {
                    consentMissingForWorkspace = null
                    rejectedVerificationAt = null
                }
                return raw.copy(directCaptureReady = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: me.ayuilos.miffan.data.ai.computer.DirectCaptureConsentRequiredException) {
                consentMissingForWorkspace = workspaceId
                rejectedVerificationAt = raw.verifiedAt
                return raw.copy(directCaptureReady = false)
            } catch (_: Exception) {
                return if (consentMissing) raw.copy(directCaptureReady = false) else raw
            }
        }
        return if (consentMissing) raw.copy(directCaptureReady = false) else raw
    }

    /**
     * From [ComputerSetupStep.READY] before the desktop is ready: the user wants mini boxes only, which need
     * none of its checks. On to the partners (or, for one partner, how), leaving the screen settings as they are.
     */
    fun onlySpaces() {
        if (_state.value.busy) return
        _state.update { it.copy(spaceOnly = true, useSpace = true) }
        val partner = args.assistantId
        if (partner != null) showHow(setOf(partner)) else go(ComputerSetupStep.SHARE)
    }

    /** Leaves [ComputerSetupStep.READY] once everything is in place. */
    fun continueToShare() = run(ComputerSetupTask.SAVING) {
        check(_state.value.ready) { "The computer is not ready yet" }
        // Saved screen settings stay, so turning the screen back on only needs the check.
        if (!_state.value.usesScreen) screens.setScreenEnabled(currentHost().id, false)
        // Windows becomes ready only once Sunshine is paired, after the probe already ran.
        else afterProbe()
        go(if (offersAway()) ComputerSetupStep.AWAY else ComputerSetupStep.SHARE)
    }

    // ---- Away from home ----

    /** A key-signed computer without a relay is offered one; a password never goes through a relay. */
    private suspend fun offersAway(): Boolean {
        val host = workspaces.getHostById(_state.value.hostId ?: return false) ?: return false
        return host.relay == null && host.authType != "PASSWORD" && _state.value.workspaceId != null
    }

    /**
     * Installs the connector for the official relay, or for [customUrl] with [accessCode], allows
     * this phone and tries the relay once. A failed try still keeps the relay: it may work later.
     */
    fun enableAway(customUrl: String?, accessCode: String?) {
        val url = customUrl?.trim()?.takeIf { it.isNotEmpty() } ?: OFFICIAL_RELAY_URL
        val endpoint = runCatching { RelayEndpoint(url, accessCode?.trim()?.takeIf { it.isNotEmpty() }) }.getOrElse { error ->
            _state.update { it.copy(error = error) }
            return
        }
        run(ComputerSetupTask.RELAY) {
            val state = _state.value
            val hostId = requireNotNull(state.hostId)
            _state.update { it.copy(away = AwayProgress(0)) }
            try {
                relaySetup.enable(ensureWorkspaceId(), hostId, endpoint) { stage ->
                    _state.update { it.copy(away = AwayProgress(stage)) }
                }
            } catch (error: Throwable) {
                _state.update { it.copy(away = null) }
                throw error
            }
            tryAway(hostId)
        }
    }

    /** Tries the relay again after a failed try. */
    fun retryAway() = run(ComputerSetupTask.RELAY) { tryAway(requireNotNull(_state.value.hostId)) }

    /**
     * One trip through the relay. A connector that was just installed needs a few seconds to come
     * online, so "computer offline" is tried again a few times before the trip counts as failed.
     */
    private suspend fun tryAway(hostId: String) {
        _state.update { it.copy(away = AwayProgress(2)) }
        var probe: RelayProbe? = null
        for (attempt in 1..AWAY_TRIES) {
            probe = try {
                relaySetup.probe(hostId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val offline = generateSequence<Throwable>(error) { it.cause }.take(16)
                    .filterIsInstance<me.rerere.workspace.relay.RelayException>()
                    .any { it.reason == "host_offline" || it.reason == "host_timeout" }
                if (offline && attempt < AWAY_TRIES) {
                    delay(AWAY_RETRY_MILLIS)
                    continue
                }
                null
            }
            break
        }
        _state.update { it.copy(away = AwayProgress(3, failed = probe == null, probe = probe)) }
    }

    /** On to the partners, with or without the relay. */
    fun leaveAway() {
        if (_state.value.busy) return
        go(ComputerSetupStep.SHARE)
    }

    /**
     * Once the machine is ready, saves what the screen signs in with (on a Mac the saved account or
     * the password this setup signed in with) and reads the Mac's grants, so the list fills itself.
     */
    private suspend fun afterProbe() {
        val state = _state.value
        if (!state.usesScreen || !state.machineReady) return
        val host = workspaces.getHostById(state.hostId ?: return) ?: return
        if (state.isMac) {
            val workspaceId = ensureWorkspaceId()
            if (_state.value.macAccount == null) {
                val password = signInPassword ?: return
                screens.updateConfig(host.id, enabled = true, endpoint = RemoteScreenEndpoint.Helper,
                    auth = RemoteScreenAuth.MACOS_ACCOUNT, username = host.username, password = password)
                _state.update { it.copy(macAccount = host.username) }
            } else if (!host.screenEnabled) {
                screens.setScreenEnabled(host.id, true)
            }
            if (_state.value.permissions?.complete != true) {
                val grants = runCatching { readMacPermissions(workspaceId, allowScreenshotProbe = true) }.getOrNull()
                _state.update { if (it.workspaceId == workspaceId && it.permissions?.complete != true) it.copy(permissions = grants ?: it.permissions) else it }
            }
        } else if (!host.screenEnabled) {
            // A screen the user already set up in professional mode keeps its settings.
            screens.updateConfig(host.id, enabled = true, endpoint = RemoteScreenEndpoint.Helper,
                auth = RemoteScreenAuth.NONE, username = "", password = null)
        }
    }

    // ---- Sharing ----

    /** The partner's read-only look: one desktop screenshot. Nothing on the computer changes. */
    fun checkPartner() = run(ComputerSetupTask.CHECKING) {
        val workspaceId = ensureWorkspaceId()
        _state.update { it.copy(partnerChecked = false) }
        val png = try {
            registry.desktopScreenshot(workspaceId)
        } catch (error: me.ayuilos.miffan.data.ai.computer.DirectCaptureConsentRequiredException) {
            consentMissingForWorkspace = workspaceId
            rejectedVerificationAt = _state.value.permissions?.verifiedAt
            directCaptureProbeAttemptedFor = workspaceId
            _state.update { it.copy(permissions = it.permissions?.copy(directCaptureReady = false)) }
            throw error
        } ?: error("cua-driver returned no screenshot")
        if (consentMissingForWorkspace == workspaceId) {
            consentMissingForWorkspace = null
            rejectedVerificationAt = null
        }
        val bitmap = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(png, 0, png.size) }
            ?: error("Unreadable screenshot")
        _state.update { it.copy(partnerView = bitmap, partnerChecked = true) }
    }

    /**
     * Binds the partners to this computer with approval kept on. The UI shows what that means
     * (screenshots go to the model provider) before calling this.
     */
    fun bind(assistantIds: Set<Uuid>, retire: Collection<String> = emptyList()): Unit = run(ComputerSetupTask.BINDING) {
        partnerComputers.bind(requireNotNull(_state.value.hostId), assistantIds)
        spaceSetup.retire(retire)
        _state.update { it.copy(step = ComputerSetupStep.DONE, history = emptyList()) }
    }

    // ---- A partner's own computer ----

    /** The Space run on this computer, if one was started (here or earlier). */
    val spaceJob: StateFlow<SpaceSetupJob?> = combine(spaceSetup.jobs, _state) { jobs, state -> state.hostId?.let(jobs::get) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        // The run moves the screens on: to the network fix or to done.
        viewModelScope.launch {
            spaceJob.collect { job ->
                val step = _state.value.step
                if (job == null || job.stage != SpaceSetupJob.Stage.DONE) return@collect
                if (step == ComputerSetupStep.SPACE_PREPARE || step == ComputerSetupStep.SPACE_NETWORK) {
                    _state.update {
                        it.copy(step = if (job.online) ComputerSetupStep.SPACE_DONE else ComputerSetupStep.SPACE_NETWORK,
                            history = emptyList(), error = null)
                    }
                }
            }
        }
    }

    /** After picking partners: asks how they use the computer; with nobody picked, the choice is the desktop. */
    fun share(assistantIds: Set<Uuid>) {
        if (_state.value.busy) return
        if (assistantIds.isEmpty()) {
            bind(assistantIds)
            return
        }
        showHow(assistantIds)
    }

    private fun showHow(assistantIds: Set<Uuid>) {
        go(ComputerSetupStep.HOW) { it.copy(sharePartners = assistantIds.toList()) }
        // The size line on the Space option needs the host's size; the choice itself never waits for it.
        viewModelScope.launch {
            val hostId = _state.value.hostId ?: return@launch
            val probe = runCatching { spaces.probe(hostId) }.getOrNull() ?: return@launch
            val used = runCatching { spaces.usedMemoryMb(hostId) }.getOrDefault(0)
            _state.update { it.copy(spaceProbe = probe, spaceUsedMemoryMb = used) }
        }
    }

    fun pickTier(tier: SpaceTier) = _state.update { it.copy(pickedTier = tier) }

    fun chooseSpace(useSpace: Boolean) = _state.update { it.copy(useSpace = useSpace) }

    fun retireOldSpace(partnerId: Uuid, retire: Boolean) =
        _state.update { it.copy(retireOldSpaces = if (retire) it.retireOldSpaces + partnerId else it.retireOldSpaces - partnerId) }

    /** Partner → its old mini box, for those the user chose to delete on [ComputerSetupStep.HOW]. */
    private fun retiring(): Map<Uuid, String> {
        val chosen = _state.value.retireOldSpaces
        return oldSpaces.value.filter { it.partnerId in chosen }.associate { it.partnerId to it.workspaceId }
    }

    /** [ComputerSetupStep.HOW]'s main action: bind to the desktop, or check the computer for Spaces. */
    fun continueHow() {
        val state = _state.value
        if (!state.useSpace) {
            bind(state.sharePartners.toSet(), retiring().values)
            return
        }
        run(ComputerSetupTask.PREPARING) {
            val probe = spaces.probe(requireNotNull(state.hostId))
            val family = if (probe.docker?.ok == false) readLinuxFamily() else null
            _state.update { it.copy(spaceProbe = probe, spaceFamily = family ?: it.spaceFamily) }
            if (probe.cuaInstalled && probe.docker?.ok != false) startSpaces() else go(ComputerSetupStep.SPACE_INSTALL)
        }
    }

    /** `ID` and `ID_LIKE` of the computer's /etc/os-release (a read, nothing is changed); null when it cannot be read. */
    private suspend fun readLinuxFamily(): LinuxFamily? {
        val workspaceId = _state.value.workspaceId ?: return null
        val result = runCatching {
            workspaces.executeCommand(workspaceId, "sed -n '/^ID=/p;/^ID_LIKE=/p' /etc/os-release", timeoutMillis = 10_000)
        }.getOrNull() ?: return null
        return if (result.exitCode == 0 && !result.timedOut) linuxFamily(result.stdout) else null
    }

    /**
     * Installs cua on the computer (the user confirmed on [ComputerSetupStep.SPACE_INSTALL]), then goes on.
     * On Windows the helper installs Docker Desktop too when it is missing: in the background on the computer,
     * which can take up to an hour on a slow network, so this follows its progress until it is done. Leaving
     * the page stops only the following; the step picks it up again when shown.
     */
    fun installCua() = run(ComputerSetupTask.INSTALLING) {
        val hostId = requireNotNull(_state.value.hostId)
        val before = _state.value.spaceProbe
        if (before?.cuaInstalled != true || _state.value.isWindows && before.docker?.ok == false) {
            var reply = spaces.install(hostId)
            var job = reply.dockerInstall
            while (job?.running == true) {
                val cua = reply.cua
                _state.update { it.copy(spaceProbe = it.spaceProbe?.copy(cua = cua ?: it.spaceProbe.cua, dockerInstall = job)) }
                delay(DOCKER_INSTALL_POLL_MILLIS)
                reply = spaces.probe(hostId)
                job = reply.dockerInstall
            }
            when (job?.stage) {
                "restart" -> throw CuaSpaceException("needs_restart", null)
                "failed" -> throw CuaSpaceException("docker_install_failed", job.error)
            }
        }
        val probe = spaces.probe(hostId)
        _state.update { it.copy(spaceProbe = probe) }
        if (probe.cuaInstalled && probe.docker?.ok != false) startSpaces()
    }

    /** Checks again after the user fixed something on the computer (Docker) themselves. */
    fun recheckSpaces() = run(ComputerSetupTask.PREPARING) {
        val probe = spaces.probe(requireNotNull(_state.value.hostId))
        _state.update { it.copy(spaceProbe = probe) }
        if (probe.cuaInstalled && probe.docker?.ok != false) startSpaces()
    }

    private fun startSpaces() {
        val state = _state.value
        spaceSetup.start(requireNotNull(state.hostId), state.sharePartners, state.spaceTier, retiring())
        // No way back into a run that is under way.
        _state.update { it.copy(step = ComputerSetupStep.SPACE_PREPARE, history = emptyList(), error = null) }
    }

    /** A failed run: try the partners that have no computer yet again. */
    fun retrySpaces() {
        val state = _state.value
        val job = spaceJob.value ?: return
        spaceSetup.start(requireNotNull(state.hostId), job.partnerIds.filter { it !in job.created }, job.tier, job.retire)
    }

    fun recheckNetwork() {
        _state.value.hostId?.let(spaceSetup::recheckNetwork)
    }

    /** Go on without the internet for now; the computer's page can check again later. */
    fun skipNetwork() = _state.update { it.copy(step = ComputerSetupStep.SPACE_DONE, history = emptyList(), error = null) }

    // ---- Addresses ----

    private val learning = mutableSetOf<Pair<String, String>>()

    /**
     * A saved computer seen with its own identity at an address it does not have yet (its Tailscale
     * address while it was saved over Wi-Fi): remembered, so it is reachable from either network.
     */
    fun learnAddresses(computers: List<NearbyComputer>) {
        computers.forEach { computer ->
            val key = computer.hostKey ?: return@forEach
            val host = hosts.value.find { it.trustedHostKeySha256 == key } ?: return@forEach
            if (host.addresses.any { it.host == computer.host && it.port == computer.port }) return@forEach
            if (!learning.add(host.id to "${computer.host}:${computer.port}")) return@forEach
            viewModelScope.launch {
                try {
                    workspaces.learnHostAddress(host.id, computer.host, computer.port, key)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Learning is a convenience; the address can still be added by hand.
                }
            }
        }
    }

    /** Adds an address typed on the connection settings, `host` or `host:port`. */
    fun addAddress(input: String) {
        val hostId = _state.value.hostId ?: return
        val parsed = parseSshTarget(normalizeAddressInput(input))
        val address = parsed?.host ?: input.trim()
        if (address.isBlank()) return
        val port = parsed?.port ?: mainPort(hostId)
        editAddresses { check(workspaces.addHostAddress(hostId, address, port)) { "Computer not found" } }
    }

    fun removeAddress(address: RemoteHostAddress) {
        val hostId = _state.value.hostId ?: return
        editAddresses { check(workspaces.removeHostAddress(hostId, address.host, address.port)) { "Computer not found" } }
    }

    private fun mainPort(hostId: String): Int = hosts.value.find { it.id == hostId }?.port ?: 22

    private fun editAddresses(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(error = error) }
            }
        }
    }

    // ---- Helpers ----

    private suspend fun savedMacAccount(hostId: String): String? = try {
        val config = screens.getConfig(hostId)
        config?.username?.ifBlank { null }?.takeIf { config.auth == RemoteScreenAuth.MACOS_ACCOUNT && config.hasPassword }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun probe(freshUpdateCheck: Boolean = false) {
        _state.update { it.copy(task = ComputerSetupTask.PREPARING) }
        val host = currentHost()
        ensureWorkspaceId()
        val probe = screens.probeHost(host.id, host.connectionRevision)
        _state.update { it.copy(probe = probe, hostRevision = host.connectionRevision) }
        // Beside the checks, never holding them up; the status page is where updates are offered.
        if (args.status && probe.cua.ok) viewModelScope.launch {
            val check = cuaUpdates.check(host.id, host.connectionRevision, fresh = freshUpdateCheck)
            _state.update { if (it.hostId == host.id && it.hostRevision == host.connectionRevision) it.copy(updateCheck = check) else it }
        }
        adoptComputerName(host, probe.hostname)
        // Sunshine is optional on Linux and macOS and required on Windows; its check runs beside the others.
        if (probe.os in setOf("linux", "macos", "windows")) streamSetup.check(host.id, host.connectionRevision)
        afterProbe()
    }

    /**
     * A computer saved here under a name guessed from the network (a DNS alias, an address) takes the
     * name it calls itself, and so does its partner workspace if that still carries the guess.
     */
    private suspend fun adoptComputerName(host: RemoteHostEntity, hostname: String?) {
        val name = hostname?.trim()?.takeIf { it.isNotEmpty() }
            // The same machine may already be saved under its own name (another address for it): keep the guess.
            ?.takeIf { candidate -> hosts.value.none { it.id != host.id && it.name == candidate } }
        if (host.id == guessedNameHostId && name != null && name != host.name) {
            guessedNameHostId = null
            workspaces.updateHost(host.id, name, host.host, host.port, host.username)
            _state.value.workspaceId?.let { id ->
                val workspace = workspaces.getById(id)
                if (workspace?.name == host.name && !workspaces.isNameTaken(name, id)) workspaces.rename(id, name)
            }
        }
        // The probe also recorded the computer's system.
        workspaces.getHostById(host.id)?.let { saved -> _state.update { it.copy(target = saved.target()) } }
    }

    private fun RemoteHostEntity.target() = SetupTarget(name, host, port, system())


    private suspend fun currentHost(): RemoteHostEntity =
        requireNotNull(_state.value.hostId?.let { workspaces.getHostById(it) }) { "Computer not found" }

    /**
     * The workspace easy chat uses for this computer. The checks can be on screen before the sign-in
     * path that normally sets it ran (a status page whose first connection failed, then a recheck), so
     * it is looked up, or made, on demand instead of assumed.
     */
    private suspend fun ensureWorkspaceId(): String {
        _state.value.workspaceId?.let { return it }
        val hostId = requireNotNull(_state.value.hostId) { "Computer not found" }
        val workspaceId = partnerComputers.ensureComputerWorkspace(hostId)
        val macAccount = _state.value.macAccount ?: savedMacAccount(hostId)
        _state.update {
            if (it.hostId == hostId) it.copy(workspaceId = workspaceId, macAccount = it.macAccount ?: macAccount) else it
        }
        return workspaceId
    }

    override fun onCleared() {
        // The outcome was on screen; the computer's page goes back to the last check.
        _state.value.hostId?.let(cuaUpdates::clear)
    }

    private fun run(task: ComputerSetupTask, block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(task = task, error = null) }
        job = viewModelScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _state.update { it.copy(error = error) }
            } finally {
                _state.update { it.copy(task = null) }
            }
        }
    }
}

/**
 * The saved computer [computer] is. Its identity decides when known, so the same computer is recognised
 * over another network and a dual-boot computer's other system, at the same address, is not mistaken
 * for the saved one; the address decides otherwise.
 */
internal fun List<RemoteHostEntity>.savedMatch(computer: NearbyComputer): RemoteHostEntity? {
    val key = computer.hostKey ?: return find { it.reachedAt(computer) }
    return find { it.trustedHostKeySha256 == key } ?: find { it.reachedAt(computer) && it.trustedHostKeySha256 == null }
}

/** A saved computer at [computer]'s address that is not [computer]: on a dual-boot machine, its other system. */
internal fun List<RemoteHostEntity>.sharingAddressWith(computer: NearbyComputer): RemoteHostEntity? =
    if (savedMatch(computer) != null) null else find { it.reachedAt(computer) }

private fun RemoteHostEntity.reachedAt(computer: NearbyComputer) =
    addresses.any { it.host == computer.host && it.port == computer.port }

/** A saved computer's system, from what its screen check or connection found. */
internal fun RemoteHostEntity.system(): NearbySystem = when {
    screenPlatform == "macos" -> NearbySystem.MAC
    screenPlatform == "linux" -> NearbySystem.LINUX
    screenPlatform == "windows" || platform == RemotePlatform.WINDOWS.storageName -> NearbySystem.WINDOWS
    else -> NearbySystem.UNKNOWN
}
