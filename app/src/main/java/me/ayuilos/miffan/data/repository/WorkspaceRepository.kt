package me.ayuilos.miffan.data.repository

import me.rerere.cuaspace.SpaceClient
import android.content.res.Resources
import me.ayuilos.miffan.R
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.ayuilos.miffan.data.datastore.SettingsStore
import me.ayuilos.miffan.data.db.dao.WorkspaceDAO
import me.ayuilos.miffan.data.db.dao.RemoteHostDAO
import me.ayuilos.miffan.data.db.dao.SshKeyDAO
import me.ayuilos.miffan.data.db.entity.RELAY_LAST_ADDRESS
import me.ayuilos.miffan.data.db.entity.RemoteHostAddress
import me.ayuilos.miffan.data.db.entity.RemoteHostRelay
import me.ayuilos.miffan.data.db.entity.encodeRemoteHostRelay
import me.ayuilos.miffan.data.repository.relay.RelayAccess
import me.ayuilos.miffan.data.repository.relay.RelayDgramStatus
import me.ayuilos.miffan.data.repository.relay.RelayPhoneIdentity
import me.ayuilos.miffan.data.repository.relay.RouteWinner
import me.ayuilos.miffan.data.repository.relay.raceRoutes
import me.ayuilos.miffan.data.repository.relay.relaySessionClose
import me.ayuilos.miffan.data.repository.relay.shouldPreconnect
import me.rerere.workspace.FileTransferProgress
import me.rerere.workspace.RemoteRoute
import me.rerere.workspace.RemoteTransferChannel
import me.rerere.workspace.relay.P2pTunnelDeadException
import me.rerere.workspace.relay.RelayChannel
import me.rerere.workspace.relay.RelayDatagramSession
import me.rerere.workspace.relay.RelayEndpoint
import me.rerere.workspace.relay.RelayException
import me.rerere.workspace.relay.RelayIds
import me.rerere.workspace.relay.RelayP2pQuicTunnel
import me.rerere.workspace.relay.RelayPolicy
import me.rerere.workspace.relay.RelayReady
import me.rerere.workspace.relay.RelaySocket
import me.ayuilos.miffan.data.repository.relay.RelayProbe
import me.ayuilos.miffan.data.db.entity.encodeRemoteHostAddresses
import me.ayuilos.miffan.data.db.entity.RemoteHostEntity
import me.ayuilos.miffan.data.db.entity.SshKeyEntity
import me.ayuilos.miffan.data.db.entity.WorkspaceEntity
import me.ayuilos.miffan.data.model.withWorkspaceBinding
import me.ayuilos.miffan.data.model.withWorkspaceShellApproval
import me.ayuilos.miffan.utils.JsonInstant
import me.rerere.workspace.RootfsCatalog
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceScope
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.NativeSshWorkspaceTransport
import me.rerere.workspace.RemoteAuthentication
import me.rerere.workspace.isRemoteNetworkFailure
import me.rerere.workspace.tryRemoteAddresses
import me.rerere.workspace.isRemoteKeyAuthenticationRefused
import me.rerere.workspace.RemoteHostConfig
import me.rerere.workspace.RemoteHostKey
import me.rerere.workspace.RemoteTerminal
import me.rerere.workspace.RemoteWorkspaceFiles
import me.rerere.workspace.SpaceWorkspaceFiles
import me.rerere.workspace.RemoteWorkspaceSession
import me.rerere.workspace.RemoteWorkspaceDirectoryException
import me.rerere.workspace.RemoteFileTimeoutException
import me.rerere.workspace.SshKeyCodec
import me.rerere.workspace.SshKeyMaterial
import me.rerere.ai.ui.WorkspaceToolTargetSnapshot
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpException
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A resource opened on a leased remote connection; closing it releases the lease once. */
class LeasedRemote<T : Closeable> internal constructor(
    val value: T,
    private val release: () -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try { value.close() } finally { release() }
        }
    }
}

class WorkspaceRepository(
    private val dao: WorkspaceDAO,
    private val manager: WorkspaceManager,
    private val rootfsInstaller: RootfsInstaller,
    private val networkBroker: WorkspaceNetworkBroker,
    private val settingsStore: SettingsStore,
    private val hostDao: RemoteHostDAO,
    private val credentialStore: RemoteHostCredentialStore,
    private val remoteTransport: NativeSshWorkspaceTransport,
    private val sshKeyDao: SshKeyDAO,
    private val sshKeyCredentialStore: SshKeyCredentialStore,
    private val workspaceStrings: Resources,
    private val sunshineUnpair: RemoteSunshineUnpair? = null,
    private val cuaSpaces: CuaSpaceSessions? = null,
    private val relayAccess: RelayAccess? = null,
) {
    private val localWorkspaceCreator = LocalWorkspaceCreator(dao, manager)
    private val remoteRuntime = RemoteWorkspaceRuntimeTracker()
    private val p2pPool = relayAccess?.let { RemoteHostP2pPool(it.client) }
    private val remoteConnections = RemoteWorkspaceConnectionPool<RemoteWorkspaceSession>(
        connected = { it.isConnected },
    ).also { pool ->
        // On another network the computer may be reachable directly again (back home): idle relay
        // and P2P QUIC sessions close, so the next use races the direct addresses afresh.
        relayAccess?.network?.watch {
            relayAccess.client.forgetEdges()
            p2pPool?.onNetworkChanged()
            pool.retireIdle { it.route is RemoteRoute.Relay || it.route is RemoteRoute.P2pQuic }
            // Sessions in use most likely died with the old network: find out now (in the
            // background), so their users reconnect at once rather than after missed pongs.
            relayAccess.client.checkLiveSessions()
        }
    }
    private val directRelayHosts = MutableSharedFlow<String>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Ids of computers set up for a relay that just connected directly (the home network): the time to
     * maintain their connector, which a session through the relay could not survive.
     */
    val directConnectionsWithRelay: SharedFlow<String> = directRelayHosts.asSharedFlow()

    private val terminalLock = Any()
    private val activeTerminals = mutableMapOf<String, MutableSet<RemoteTerminalConnection>>()
    private val activeLeased = mutableMapOf<String, MutableSet<LeasedRemote<*>>>()
    private val conversationShells = RemoteConversationShells(
        open = { target -> openRemoteTerminal(
            id = target.workspaceId, expectedHostId = target.remoteHostId,
            expectedHostRevision = target.hostConnectionRevision, expectedRemoteRoot = target.remoteRoot,
            expectedTarget = target, persistentCommands = true,
        ) },
        validate = { target -> validateWorkspaceToolTarget(target, target.workspaceId, requireShell = true) },
        singleExecution = { target -> !supportsInteractiveTerminal(target.workspaceId) },
        executeSingle = { target, command, cwd, timeout ->
            executeCommand(target.workspaceId, command, cwd, timeout, scopeId = target.scopeId, expectedTarget = target)
        },
    )
    val conversationShellStates get() = conversationShells.states

    suspend fun executeInConversationTerminal(
        target: WorkspaceToolTargetSnapshot,
        command: String,
        cwd: String? = null,
        defaultCwd: String? = null,
        timeoutMillis: Long? = 30_000,
        onOutput: suspend (ByteArray) -> Unit = {},
        onReady: suspend (RemoteConversationShellHandle) -> Unit = {},
    ): RemoteConversationCommandResult = conversationShells.execute(
        target, command, cwd, defaultCwd, timeoutMillis, onOutput, onReady,
    )

    suspend fun closeConversationTerminal(conversationId: String, expectedSessionId: String? = null) =
        conversationShells.close(conversationId, expectedSessionId)

    suspend fun closeAssistantTerminals(assistantId: String) = conversationShells.closeAssistant(assistantId)

    val remoteHostStates: StateFlow<Map<String, RemoteHostRuntimeState>> = remoteRuntime.hostStates
    val remoteWorkspaceStates: StateFlow<Map<String, RemoteWorkspaceRuntimeState>> = remoteRuntime.workspaceStates
    val remoteConnectionStates: StateFlow<Map<String, RemoteConnectionStatus>> = remoteConnections.states

    /** UI and tool factories can inspect this without trying to open a PTY. */
    suspend fun supportsInteractiveTerminal(id: String): Boolean {
        val workspace = dao.getById(id) ?: return false
        return !workspace.isRemote || workspace.remoteHostId?.let { hostDao.getById(it)?.supportsInteractiveTerminal } == true
    }

    private fun remoteIdentity(workspace: WorkspaceEntity, host: RemoteHostEntity) =
        RemoteConnectionIdentity(workspace.id, host.id, host.connectionRevision,
            requireNotNull(workspace.sshRoot) { "Remote workspace has no root path" })

    private suspend fun openLeasedConnection(
        identity: RemoteConnectionIdentity,
        config: RemoteHostConfig,
        verifyPath: Boolean = true,
        explicit: Boolean = true,
    ): RemoteWorkspaceConnectionPool<RemoteWorkspaceSession>.Lease =
        remoteConnections.acquire(identity, explicit = explicit) {
            var attempt = 0
            while (true) {
                val opened = AtomicReference<RemoteWorkspaceSession?>()
                val disposed = AtomicBoolean(false)
                try {
                    val result = connectSavedHost(identity.hostId, config, identity.connectionRevision) { session ->
                        if (disposed.get()) session.close()
                        else {
                            opened.set(session)
                            if (disposed.get()) opened.getAndSet(null)?.close()
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (verifyPath && result.resolvedRoot != identity.remotePath) {
                        throw WorkspaceToolTargetChangedException()
                    }
                    hostDao.updateDetectedPlatform(identity.hostId, identity.connectionRevision, result.platform.storageName)
                    opened.compareAndSet(result, null)
                    return@acquire result
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (attempt++ > 0 || !error.retryableConnectionFailure()) throw error
                    delay(250)
                } finally {
                    disposed.set(true)
                    opened.getAndSet(null)?.close()
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable SSH connection retry state")
        }

    /** Only the initial handshake is retried, never a dispatched file or shell operation. */
    private fun Throwable.retryableConnectionFailure(): Boolean = isRemoteNetworkFailure(this)

    /**
     * All saved-host SSH opens share address order, pin checks, and success bookkeeping. Direct
     * addresses and the computer's relay (if any) race; only the winner is recorded and passed to
     * [onOpened].
     */
    private suspend fun connectSavedHost(
        hostId: String,
        config: RemoteHostConfig,
        revision: String,
        onOpened: (RemoteWorkspaceSession) -> Unit = {},
    ): RemoteWorkspaceSession {
        val host = hostDao.getById(hostId)
            ?: error(workspaceStrings.getString(R.string.workspace_error_host_not_found, hostId))
        if (host.connectionRevision != revision || host.trustedHostKeySha256 != config.trustedHostKeySha256 ||
            host.username != config.username) {
            throw WorkspaceToolTargetChangedException()
        }
        var directAddress: RemoteHostAddress? = null
        // Through a relay only key sign-in is used: a password never leaves for a path through a third party.
        val relay = host.relay?.takeIf { it.enabled && relayAccess != null && config.authentication is RemoteAuthentication.PrivateKey }
        val networkKey = relayAccess?.network?.current()
        val discoveredAddresses = if (networkKey != null) p2pPool?.discoveredAddresses(host.id, networkKey).orEmpty() else emptyList()
        val addresses = if (discoveredAddresses.isEmpty()) {
            host.connectionAddresses
        } else {
            (host.connectionAddresses + discoveredAddresses).distinctBy { "${it.host}:${it.port}" }
        }
        val (session, winner) = if (addresses.isEmpty()) {
            val activeRelay = requireNotNull(relay) { workspaceStrings.getString(R.string.workspace_error_host_address_required) }
            openThroughP2pOrRelay(host.id, activeRelay, config, RelayChannel.CONTROL) to RouteWinner.RELAY
        } else {
            raceRoutes(
                direct = {
                    // The next address starts 250 ms after the previous one (or as soon as it fails), so one
                    // that is down does not hold up the others for its whole connect timeout.
                    val (opened, address) = me.rerere.workspace.raceRemoteAddresses(addresses, staggerMillis = 250L,
                        close = { (lost, _) -> withContext(NonCancellable + Dispatchers.IO) { lost.close() } }) { address ->
                        val timeout = addressTimeoutMillis(host, address)
                        // Losing the race must end a blocked connect now, not at its timeout.
                        val sockets = me.rerere.workspace.CancellableSocketFactory(timeout)
                        openGuarded(onCancel = sockets::cancel) {
                            remoteTransport.open(config.copy(host = address.host, port = address.port),
                                timeoutMillis = timeout, socketFactory = sockets)
                        } to address
                    }
                    directAddress = address
                    opened
                },
                relay = relay?.let { { openThroughP2pOrRelay(host.id, relay, config, RelayChannel.CONTROL) } },
                relayHeadStartMillis = if (host.lastViaRelay) RELAY_HEAD_START_AFTER_RELAY_MILLIS else RELAY_HEAD_START_MILLIS,
                close = { withContext(NonCancellable + Dispatchers.IO) { it.close() } },
                preferError = { direct, relayError -> if (isRemoteNetworkFailure(direct)) relayError else direct },
            )
        }
        try {
            currentCoroutineContext().ensureActive()
            when (winner) {
                RouteWinner.DIRECT -> {
                    directAddress?.let { recordSuccessfulAddress(host, it) }
                    if (host.relay != null) directRelayHosts.tryEmit(host.id)
                }
                RouteWinner.RELAY -> {
                    recordRelaySuccess(host)
                    val relayRoute = session.route as? RemoteRoute.Relay
                    if (relay != null && relayRoute != null && relayRoute.socket.ready.capabilities?.p2p != null) {
                        scheduleHostP2pUpgrade(host.id, relay)
                    }
                }
            }
            onOpened(session)
            return session
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { session.close() }
            throw error
        }
    }

    /**
     * Opens one SSH session; a session that finishes opening after cancellation is closed, not leaked.
     * [onCancel] runs as soon as the caller is cancelled, to unblock a socket that ignores interrupts.
     */
    @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
    private suspend fun openGuarded(onCancel: (() -> Unit)? = null, open: () -> RemoteWorkspaceSession): RemoteWorkspaceSession {
        val opened = AtomicReference<RemoteWorkspaceSession?>()
        val disposed = AtomicBoolean(false)
        val cancellationHook = onCancel?.let { cancel ->
            currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
                if (cause != null) runCatching { cancel() }
            }
        }
        try {
            val session = runRemoteInterruptible {
                open().also {
                    if (disposed.get()) it.close()
                    else {
                        opened.set(it)
                        if (disposed.get()) opened.getAndSet(null)?.close()
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            opened.compareAndSet(session, null)
            return session
        } finally {
            cancellationHook?.dispose()
            disposed.set(true)
            opened.getAndSet(null)?.let { session ->
                withContext(NonCancellable + Dispatchers.IO) { session.close() }
            }
        }
    }

    /**
     * An SSH session through [relay]. No SSH keepalives: the relay socket checks liveness with
     * text pings, which do not wake the relay's state (relay/PROTOCOL.md §5.4). Every round trip
     * crosses the relay, so key sign-in skips JSch's probing requests, and a second session to the
     * same computer ([sameHostAs]) skips checking its root.
     */
    private suspend fun openThroughRelay(hostId: String, relay: RemoteHostRelay, config: RemoteHostConfig, channel: RelayChannel,
        sameHostAs: RemoteWorkspaceSession? = null): RemoteWorkspaceSession {
        val access = requireNotNull(relayAccess) { "Relay access is unavailable" }
        val signer = withContext(Dispatchers.IO) { access.deviceKeys.signer() }
        val networkKey = access.network.current()
        val socket = AtomicReference<RelaySocket?>()
        val factory = access.client.jschSocketFactory(relay.endpoint, relay.hostId, channel, signer, networkKey,
            timeoutMillis = RELAY_OPEN_TIMEOUT_MILLIS) { opened ->
            socket.set(opened)
            opened.addCloseListener { closed -> closed.closedByRelay?.let { access.recordClose(hostId, it) } }
        }
        return openGuarded {
            remoteTransport.open(config.copy(host = relay.hostId, port = 22), timeoutMillis = RELAY_SSH_TIMEOUT_MILLIS,
                socketFactory = factory, keepAlive = false,
                route = { RemoteRoute.Relay(relay.endpoint, relay.hostId, requireNotNull(socket.get()) { "Relay socket was not opened" }) },
                fewerRoundTrips = true, sameHostAs = sameHostAs)
        }.also { session -> (session.route as? RemoteRoute.Relay)?.let { access.record(hostId, it.socket.ready) } }
    }

    /** Opens an SSH session over an already-punched host-level P2P QUIC tunnel. */
    private suspend fun openThroughP2pQuic(
        relay: RemoteHostRelay,
        config: RemoteHostConfig,
        tunnel: RelayP2pQuicTunnel,
        ready: RelayReady,
        sameHostAs: RemoteWorkspaceSession? = null,
    ): RemoteWorkspaceSession {
        val factory = tunnel.jschSocketFactory()
        return openGuarded {
            remoteTransport.open(
                config.copy(host = relay.hostId, port = 22),
                timeoutMillis = RELAY_SSH_TIMEOUT_MILLIS,
                socketFactory = factory,
                keepAlive = false,
                route = { RemoteRoute.P2pQuic(relay.endpoint, relay.hostId, ready, tunnel) },
                fewerRoundTrips = true,
                sameHostAs = sameHostAs,
            )
        }
    }

    private fun Throwable.isP2pTunnelDead(): Boolean =
        generateSequence(this) { it.cause }.take(16).any { it is P2pTunnelDeadException }

    /** Uses a live P2P QUIC tunnel when available for [hostId], falling back instantly to relay on failure. */
    private suspend fun openThroughP2pOrRelay(
        hostId: String,
        relay: RemoteHostRelay,
        config: RemoteHostConfig,
        channel: RelayChannel,
        sameHostAs: RemoteWorkspaceSession? = null,
    ): RemoteWorkspaceSession {
        val pool = p2pPool
        val access = relayAccess
        if (pool != null && access != null) {
            val networkKey = access.network.current()
            val live = pool.liveEntry(hostId, networkKey)
            if (live != null) {
                try {
                    return openThroughP2pQuic(relay, config, live.tunnel, live.ready, sameHostAs)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    val tunnelDead = !live.tunnel.isAlive || error.isP2pTunnelDead()
                    Log.d(TAG, "P2P QUIC SSH open failed for host=$hostId (tunnelDead=$tunnelDead); falling back to relay: ${error.message}")
                    if (tunnelDead) {
                        pool.evict(hostId, live.tunnel)
                    }
                }
            }
        }
        return openThroughRelay(hostId, relay, config, channel, sameHostAs)
    }

    private fun scheduleHostP2pUpgrade(hostId: String, relay: RemoteHostRelay) {
        val access = relayAccess ?: return
        val pool = p2pPool ?: return
        val networkKey = access.network.current()
        pool.scheduleUpgrade(
            hostId = hostId,
            relay = relay,
            signerProvider = { access.deviceKeys.signer() },
            networkKey = networkKey,
            onUpgraded = {
                remoteConnections.retireWhenIdle { (it.route as? RemoteRoute.Relay)?.hostId == relay.hostId }
            },
        )
    }

    /**
     * Returns a live P2P QUIC tunnel for [hostId], automatically triggering a fresh `ch=p2p`
     * negotiation (subject to 30s failure backoff) if the previous tunnel died or was evicted.
     */
    private suspend fun ensureHostP2pTunnel(
        hostId: String,
        relay: RemoteHostRelay,
        ready: RelayReady,
        waitMillis: Long,
    ): RemoteHostP2pPool.LiveP2pTunnel? {
        if (ready.capabilities?.p2p == null) return null
        val access = relayAccess ?: return null
        val pool = p2pPool ?: return null
        val networkKey = access.network.current()
        pool.liveEntry(hostId, networkKey)?.let { return it }
        scheduleHostP2pUpgrade(hostId, relay)
        return pool.awaitOrLive(hostId, networkKey, waitMillis = waitMillis)
    }

    /**
     * A second SSH session for screen traffic when [control] runs through a relay, on the relay's
     * media channel (RELAY_PLAN §4). Returns null for a direct session, which carries screen
     * traffic itself. Throws [me.rerere.workspace.relay.RelayException] `media_disabled` when the
     * relay offers no screen channel.
     */
    suspend fun openRelayMediaSession(
        hostId: String,
        control: RemoteWorkspaceSession,
        allowP2pWait: Boolean = true,
    ): RemoteWorkspaceSession? {
        val route = control.route as? RemoteRoute.Relay ?: return null
        val host = hostDao.getById(hostId) ?: return null
        val relay = host.relay?.takeIf { it.hostId == route.hostId } ?: return null
        val live = if (allowP2pWait) {
            ensureHostP2pTunnel(hostId, relay, route.socket.ready, waitMillis = 2_500L)
        } else {
            relayAccess?.let { p2pPool?.liveEntry(hostId, it.network.current()) }
        }
        if (live != null) {
            try {
                return openThroughP2pQuic(relay, host.config(), live.tunnel, live.ready, sameHostAs = control)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                val tunnelDead = !live.tunnel.isAlive || error.isP2pTunnelDead()
                Log.d(TAG, "P2P QUIC screen session failed for host=$hostId (tunnelDead=$tunnelDead); falling back to relay media: ${error.message}")
                if (tunnelDead) {
                    p2pPool?.evict(hostId, live.tunnel)
                }
            }
        }
        if (!route.socket.ready.policy.media.allowed) throw RelayException("media_disabled")
        return openThroughRelay(host.id, relay, host.config(), RelayChannel.MEDIA, sameHostAs = control)
    }

    /**
     * Best-effort borrow of a `ch=media` SSH session rooted at [workspace]'s root for large relayed
     * file exports. Returns null on any non-cancellation failure so the caller falls back to [control].
     */
    private suspend fun tryOpenRelayMediaWorkspaceSession(
        workspace: WorkspaceEntity,
        control: RemoteWorkspaceSession,
    ): RemoteWorkspaceSession? {
        val route = control.route as? RemoteRoute.Relay ?: return null
        if (!route.socket.ready.policy.media.allowed) return null
        val hostId = workspace.remoteHostId ?: return null
        val root = workspace.sshRoot ?: return null
        return try {
            val host = hostDao.getById(hostId) ?: return null
            val relay = host.relay?.takeIf { it.enabled && it.hostId == route.hostId } ?: return null
            openThroughRelay(host.id, relay, host.config(root), RelayChannel.MEDIA, sameHostAs = control)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.d(TAG, "Relay media channel unavailable for bulk export; falling back to control: ${error.message}")
            null
        }
    }

    /** True when [control] is backed by a relay supporting UDP datagram streaming (relayed or P2P-only). */
    fun relaySupportsDatagram(control: RemoteWorkspaceSession): Boolean {
        val ready = when (val route = control.route) {
            is RemoteRoute.Relay -> route.socket.ready
            is RemoteRoute.P2pQuic -> route.ready
            RemoteRoute.Direct -> return false
        }
        val caps = ready.capabilities ?: return false
        return if (caps.dgram == "udp") ready.policy.media.allowed else caps.p2pDgram
    }

    /** Opens a `ch=media-dgram` session alongside [control] for relayed/P2P Sunshine UDP streaming. */
    suspend fun openRelayDatagramSession(hostId: String, control: RemoteWorkspaceSession): RelayDatagramSession? {
        val (relayHostId, ready) = when (val route = control.route) {
            is RemoteRoute.Relay -> route.hostId to route.socket.ready
            is RemoteRoute.P2pQuic -> route.hostId to route.ready
            RemoteRoute.Direct -> return null
        }
        val caps = ready.capabilities
        val udpRelay = caps?.dgram == "udp"
        val p2pOnlyDgram = caps?.p2pDgram == true
        if (!udpRelay && !p2pOnlyDgram) throw RelayException("dgram_disabled")
        if (udpRelay && !ready.policy.media.allowed) throw RelayException("media_disabled")
        val host = hostDao.getById(hostId) ?: return null
        val relay = host.relay?.takeIf { it.hostId == relayHostId } ?: return null
        val access = requireNotNull(relayAccess)
        val signer = withContext(Dispatchers.IO) { access.deviceKeys.signer() }
        val networkKey = access.network.current()
        val session = withContext(Dispatchers.IO) {
            runInterruptible {
                access.client.openDatagram(
                    relay.endpoint,
                    relay.hostId,
                    signer,
                    networkKey,
                    timeoutMillis = RELAY_OPEN_TIMEOUT_MILLIS,
                )
            }
        }
        try {
            currentCoroutineContext().ensureActive()
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { session.close() }
            throw error
        }
        if (!session.p2pOnly) {
            session.controlSocket.addCloseListener { closed ->
                closed.closedByRelay?.let { access.recordClose(hostId, it) }
            }
        }
        access.record(hostId, session.ready)
        return session
    }

    /**
     * Connects through the computer's relay only (no direct addresses), runs one trivial command
     * and closes again. For setup confirmation and relay diagnostics.
     */
    suspend fun probeRelay(hostId: String): RelayProbe {
        val host = hostDao.getById(hostId) ?: error(workspaceStrings.getString(R.string.workspace_error_host_not_found, hostId))
        val relay = requireNotNull(host.relay) { "This computer has no relay" }
        val config = host.config()
        val started = System.nanoTime()
        val session = openThroughRelay(host.id, relay, config, RelayChannel.CONTROL)
        try {
            val openMillis = (System.nanoTime() - started) / 1_000_000
            val commandStarted = System.nanoTime()
            val result = runRemoteInterruptible { session.execute("echo miffan-relay-ok", timeoutMillis = 20_000) }
            val commandMillis = (System.nanoTime() - commandStarted) / 1_000_000
            check(result.exitCode == 0 && result.stdout.contains("miffan-relay-ok")) { "The computer did not answer through the relay" }
            val warmStarted = System.nanoTime()
            runRemoteInterruptible { session.execute("echo miffan-relay-ok", timeoutMillis = 20_000) }
            val warmMillis = (System.nanoTime() - warmStarted) / 1_000_000
            val socket = (session.route as RemoteRoute.Relay).socket
            val ping = withContext(Dispatchers.IO) { List(3) { socket.ping() }.filterNotNull().sorted() }
            val caps = socket.ready.capabilities
            val access = relayAccess
            val canProbeDgram = access != null &&
                ((caps?.dgram == "udp" && socket.ready.policy.media.allowed) || caps?.p2pDgram == true)
            val dgramStatus = if (!canProbeDgram) {
                RelayDgramStatus.UNSUPPORTED
            } else {
                try {
                    val signer = withContext(Dispatchers.IO) { access.deviceKeys.signer() }
                    val networkKey = access.network.current()
                    withContext(Dispatchers.IO) {
                        access.client.openDatagram(
                            relay.endpoint,
                            relay.hostId,
                            signer,
                            networkKey,
                            timeoutMillis = 5_000,
                            probeTimeoutMillis = 2_000,
                            p2pOnlyWaitMillis = 2_000,
                        ).close()
                    }
                    RelayDgramStatus.AVAILABLE
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    val reason = generateSequence<Throwable>(error) { it.cause }.take(16)
                        .filterIsInstance<RelayException>().firstOrNull()?.reason
                    when (reason) {
                        "dgram_unsupported" -> RelayDgramStatus.CONNECTOR_OUTDATED
                        "dgram_disabled" -> if (caps.p2pDgram) {
                            RelayDgramStatus.CONNECTOR_OUTDATED
                        } else {
                            RelayDgramStatus.UNSUPPORTED
                        }
                        "media_disabled" -> RelayDgramStatus.UNSUPPORTED
                        "p2p_unreachable" -> RelayDgramStatus.UDP_BLOCKED
                        else -> RelayDgramStatus.UDP_BLOCKED
                    }
                }
            }
            return RelayProbe(openMillis, commandMillis, socket.ready.policy, socket.ready.usage,
                relayPingMillis = ping.getOrNull(ping.size / 2), relayOpenMillis = socket.openMillis, warmCommandMillis = warmMillis,
                capabilities = caps, dgramStatus = dgramStatus)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { session.close() }
        }
    }

    private suspend fun recordRelaySuccess(host: RemoteHostEntity) {
        while (true) {
            val current = hostDao.getById(host.id) ?: return
            if (current.connectionRevision != host.connectionRevision || current.relay == null) return
            if (hostDao.updateLastAddress(current.id, RELAY_LAST_ADDRESS, current.connectionRevision,
                    current.host, current.port, current.alternateAddresses) > 0) return
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend fun <T> withSavedHostConnection(
        host: RemoteHostEntity,
        config: RemoteHostConfig,
        block: (RemoteWorkspaceSession) -> T,
    ): T {
        val session = connectSavedHost(host.id, config, host.connectionRevision)
        try {
            return runRemoteInterruptible { block(session) }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { session.close() }
        }
    }

    private suspend fun recordSuccessfulAddress(host: RemoteHostEntity, address: RemoteHostAddress) {
        while (true) {
            val current = hostDao.getById(host.id) ?: return
            if (current.connectionRevision != host.connectionRevision || address !in current.addresses) return
            if (hostDao.updateLastAddress(current.id, address.storageValue, current.connectionRevision,
                    current.host, current.port, current.alternateAddresses) > 0) return
            currentCoroutineContext().ensureActive()
        }
    }

    // The last address that worked gets the full wait; others get enough for a VPN or proxy app on the phone to dial out.
    private fun addressTimeoutMillis(host: RemoteHostEntity, address: RemoteHostAddress): Int =
        if (host.addresses.size > 1 && address != host.lastAddress) 8_000 else 10_000

    suspend fun relayPhoneIdentity(): RelayPhoneIdentity? =
        relayAccess?.let { access -> withContext(Dispatchers.IO) { access.phoneIdentity() } }

    /** Discovers a computer's SSH host key over a relay; never trusts the key silently. */
    suspend fun discoverHostKeyThroughRelay(endpoint: RelayEndpoint, relayHostId: String): RemoteHostKey {
        val access = requireNotNull(relayAccess) { "Relay is unavailable" }
        val signer = withContext(Dispatchers.IO) { access.deviceKeys.signer() }
        val networkKey = access.network.current()
        val factory = access.client.jschSocketFactory(
            endpoint, relayHostId, RelayChannel.CONTROL, signer, networkKey,
            timeoutMillis = RELAY_OPEN_TIMEOUT_MILLIS,
        )
        return runRemoteInterruptible {
            remoteTransport.discoverHostKey(
                relayHostId, 22, timeoutMillis = RELAY_SSH_TIMEOUT_MILLIS, jschSocketFactory = factory,
            )
        }
    }

    private suspend fun discoverSavedHostKey(host: RemoteHostEntity): RemoteHostKey {
        val relay = host.relay?.takeIf { it.enabled && relayAccess != null }
        val addresses = host.connectionAddresses
        if (addresses.isEmpty()) {
            val activeRelay = requireNotNull(relay) { workspaceStrings.getString(R.string.workspace_error_host_address_required) }
            return discoverHostKeyThroughRelay(activeRelay.endpoint, activeRelay.hostId)
        }
        return try {
            tryRemoteAddresses(addresses) { address ->
                runRemoteInterruptible {
                    remoteTransport.discoverHostKey(
                        address.host, address.port, timeoutMillis = addressTimeoutMillis(host, address),
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (relay != null && isRemoteNetworkFailure(error)) {
                discoverHostKeyThroughRelay(relay.endpoint, relay.hostId)
            } else {
                throw error
            }
        }
    }

    private suspend fun <T> runRemoteOperation(session: RemoteWorkspaceSession, block: () -> T): T {
        val operation = session.newOperation()
        return runCancellableRemoteOperation(operation) {
            session.withOperation(operation, block)
        }
    }

    /**
     * Holds a connection while a configured workspace is on screen. With [throughRelay] false, a
     * computer last reached through its relay is left alone ([shouldPreconnect]).
     */
    suspend fun retainRemoteWorkspace(id: String, throughRelay: Boolean = true): Closeable? {
        if (!remoteConnections.mayPreconnect(id)) return null
        val workspace = dao.getById(id)?.takeIf { it.isRemote } ?: return null
        val host = hostDao.getById(workspace.remoteHostId ?: return null) ?: return null
        if (!shouldPreconnect(host, throughRelay)) return null
        val config = host.config(requireNotNull(workspace.sshRoot) { "Remote workspace has no root path" })
        return openLeasedConnection(remoteIdentity(workspace, host), config, explicit = false)
    }

    suspend fun connectRemoteWorkspace(id: String) {
        val workspace = dao.getById(id)?.takeIf { it.isRemote }
            ?: error(workspaceStrings.getString(R.string.workspace_not_found))
        val host = hostDao.getById(requireNotNull(workspace.remoteHostId))
            ?: error(workspaceStrings.getString(R.string.workspace_remote_host_not_found))
        openLeasedConnection(remoteIdentity(workspace, host),
            host.config(requireNotNull(workspace.sshRoot) { "Remote workspace has no root path" })).close()
    }

    fun disconnectRemoteWorkspace(id: String) {
        closeRemoteTerminals(id)
        remoteConnections.disconnect(id)
    }

    private fun closeRemoteTerminals(id: String) {
        val terminals = synchronized(terminalLock) { activeTerminals[id]?.toList().orEmpty() }
        terminals.forEach { runCatching { it.close() } }
        val leased = synchronized(terminalLock) { activeLeased[id]?.toList().orEmpty() }
        leased.forEach { runCatching { it.close() } }
    }

    fun listFlow(): Flow<List<WorkspaceEntity>> = dao.listFlow()

    fun listHostsFlow(): Flow<List<RemoteHostEntity>> = hostDao.listFlow()

    /** Captured by the app when a tool call is created; model input never supplies these fields. */
    suspend fun currentWorkspaceToolTarget(
        assistantId: String,
        workspaceId: String,
        scopeId: String?,
    ): WorkspaceToolTargetSnapshot? {
        val assistant = settingsStore.settingsFlow.value.assistants
            .find { it.id.toString() == assistantId } ?: return null
        if (assistant.workspaceId?.toString() != workspaceId ||
            assistant.workspaceScopeId?.toString() != scopeId
        ) return null
        val workspace = dao.getById(workspaceId) ?: return null
        val host = if (workspace.isRemote) {
            hostDao.getById(workspace.remoteHostId ?: return null) ?: return null
        } else null
        return WorkspaceToolTargetSnapshot(
            assistantId = assistantId,
            workspacePermissionRevision = assistant.workspacePermissionRevision,
            workspaceId = workspaceId,
            scopeId = scopeId,
            kind = workspace.kind,
            localRoot = workspace.root.takeUnless { workspace.isRemote },
            remoteHostId = host?.id,
            remoteRoot = workspace.remotePath.takeIf { workspace.isRemote },
            hostConnectionRevision = host?.connectionRevision,
            workspaceName = workspace.name,
            remoteHostName = host?.name,
            remoteHostLabel = host?.let {
                if (it.host.isNotBlank()) "${it.username}@${it.host}:${it.port}"
                else "${it.username}@${it.relay?.hostId ?: it.name}"
            },
        )
    }

    private suspend fun validateWorkspaceToolTarget(
        expected: WorkspaceToolTargetSnapshot?,
        workspaceId: String,
        requireShell: Boolean = false,
    ) {
        if (expected == null) return
        val actual = currentWorkspaceToolTarget(expected.assistantId, workspaceId, expected.scopeId)
        if (!expected.sameTarget(actual)) throw WorkspaceToolTargetChangedException()
        if (requireShell) {
            val assistant = settingsStore.settingsFlow.value.assistants
                .find { it.id.toString() == expected.assistantId }
            if (assistant?.workspaceShellEnabled != true) throw WorkspaceToolTargetChangedException()
        }
    }

    private fun validateLoadedWorkspace(
        expected: WorkspaceToolTargetSnapshot?,
        workspace: WorkspaceEntity,
    ) {
        if (expected == null) return
        if (expected.workspaceId != workspace.id || expected.kind != workspace.kind ||
            expected.localRoot != workspace.root.takeUnless { workspace.isRemote } ||
            expected.remoteHostId != workspace.remoteHostId.takeIf { workspace.isRemote } ||
            expected.remoteRoot != workspace.remotePath.takeIf { workspace.isRemote }
        ) throw WorkspaceToolTargetChangedException()
    }

    suspend fun getHostById(id: String): RemoteHostEntity? = hostDao.getById(id)

    fun listSshKeysFlow(): Flow<List<SshKeyEntity>> = sshKeyDao.listFlow()

    suspend fun getSshKeyById(id: String): SshKeyEntity? = sshKeyDao.getById(id)

    suspend fun hasSshKeyMaterial(id: String): Boolean = try {
        loadVerifiedSshKey(id)
        true
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        false
    }

    suspend fun generateSshKey(name: String): SshKeyEntity =
        addSshKey(name, withContext(Dispatchers.Default) { SshKeyCodec.generate() })

    suspend fun importSshKey(
        name: String,
        privateKeyPem: String,
        passphrase: String? = null,
    ): SshKeyEntity = addSshKey(
        name,
        withContext(Dispatchers.Default) { SshKeyCodec.importPrivateKey(privateKeyPem, passphrase) },
    )

    /** Replaces missing local key material after restoring public metadata from a backup. */
    suspend fun importSshKeyMaterial(
        id: String,
        privateKeyPem: String,
        passphrase: String? = null,
    ): Boolean {
        val key = sshKeyDao.getById(id) ?: return false
        val material = withContext(Dispatchers.Default) {
            SshKeyCodec.importPrivateKey(privateKeyPem, passphrase)
        }
        require(material.algorithm == key.algorithm && material.fingerprint == key.fingerprint &&
            material.publicKey == key.publicKey
        ) { workspaceStrings.getString(R.string.workspace_key_mismatch) }
        withContext(Dispatchers.IO) { sshKeyCredentialStore.save(id, material.privateKeyPem) }
        sshKeyDao.update(key.copy(updatedAt = System.currentTimeMillis()))
        hostDao.listFlow().first().filter { it.sshKeyId == id }.forEach { host ->
            hostDao.updateConnection(host.copy(
                connectionRevision = UUID.randomUUID().toString(),
                updatedAt = System.currentTimeMillis(),
            ))
            invalidateRemoteHostWorkspaces(host.id)
        }
        return true
    }

    suspend fun renameSshKey(id: String, name: String): Boolean {
        val key = sshKeyDao.getById(id) ?: return false
        val finalName = name.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_key_name_required) } }
        sshKeyDao.update(key.copy(name = finalName, updatedAt = System.currentTimeMillis()))
        return true
    }

    suspend fun deleteSshKey(id: String): Boolean {
        if (sshKeyDao.getById(id) == null) return false
        require(hostDao.countBySshKeyId(id) == 0) { workspaceStrings.getString(R.string.workspace_error_key_linked) }
        sshKeyDao.deleteById(id)
        withContext(Dispatchers.IO) { sshKeyCredentialStore.delete(id) }
        return true
    }

    private suspend fun addSshKey(name: String, material: SshKeyMaterial): SshKeyEntity {
        val finalName = name.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_key_name_required) } }
        val now = System.currentTimeMillis()
        val key = SshKeyEntity(
            id = UUID.randomUUID().toString(),
            name = finalName,
            algorithm = material.algorithm,
            publicKey = material.publicKey,
            fingerprint = material.fingerprint,
            createdAt = now,
            updatedAt = now,
        )
        withContext(Dispatchers.IO) { sshKeyCredentialStore.save(key.id, material.privateKeyPem) }
        try {
            sshKeyDao.insert(key)
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { sshKeyCredentialStore.delete(key.id) }
            throw error
        }
        return key
    }

    /**
     * Records the system the user said a computer runs, until a connection detects it: a computer never reached
     * still gets commands in its own shell (the key-removal line when it is deleted). Detection overrides it.
     */
    suspend fun noteUnverifiedHostPlatform(id: String, platform: me.rerere.workspace.RemotePlatform) {
        val host = hostDao.getById(id) ?: return
        if (host.trustedHostKeySha256 == null) hostDao.updateDetectedPlatform(id, host.connectionRevision, platform.storageName)
    }

    suspend fun createHost(
        name: String,
        host: String,
        port: Int,
        username: String,
        authentication: RemoteAuthentication? = null,
        sshKeyId: String? = null,
    ): RemoteHostEntity {
        require((authentication != null) != (sshKeyId != null)) {
            workspaceStrings.getString(R.string.workspace_error_auth_selection)
        }
        if (sshKeyId != null) requireUsableSshKey(sshKeyId)
        val finalName = name.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_host_name_required) } }
        val finalHost = host.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_host_address_required) } }
        val finalUser = username.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_username_required) } }
        require(port in 1..65535) { workspaceStrings.getString(R.string.workspace_error_port_invalid) }
        val now = System.currentTimeMillis()
        val result = RemoteHostEntity(
            id = UUID.randomUUID().toString(),
            name = finalName,
            host = finalHost,
            port = port,
            username = finalUser,
            authType = authentication?.let(::authType) ?: AUTH_MANAGED_KEY,
            sshKeyId = sshKeyId,
            trustedHostKeySha256 = null,
            connectionRevision = UUID.randomUUID().toString(),
            createdAt = now,
            updatedAt = now,
        )
        if (authentication != null) withContext(Dispatchers.IO) {
            credentialStore.save(result.id, authentication)
        }
        try {
            hostDao.insert(result)
        } catch (error: Throwable) {
            if (authentication != null) withContext(NonCancellable + Dispatchers.IO) {
                credentialStore.delete(result.id)
            }
            throw error
        }
        remoteRuntime.configuration(result.id, RemoteConfigurationState.HOST_KEY_UNTRUSTED,
            result.connectionRevision)
        return result
    }

    suspend fun createRelayHost(
        name: String,
        username: String,
        sshKeyId: String,
        relay: RemoteHostRelay,
        trustedHostKeySha256: String? = null,
    ): RemoteHostEntity {
        requireUsableSshKey(sshKeyId)
        val finalName = name.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_host_name_required) } }
        val finalUser = username.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_username_required) } }
        val normalizedHostId = relay.hostId.trim().lowercase()
        require(RelayIds.isHostId(normalizedHostId)) { "Invalid relay host id" }
        val normalizedRelay = RemoteHostRelay(
            url = relay.endpoint.baseUrl,
            hostId = normalizedHostId,
            accessToken = relay.accessToken?.takeIf { it.isNotEmpty() },
            enabled = true,
        )
        val normalizedFingerprint = trustedHostKeySha256?.trim()?.takeIf { it.isNotEmpty() }?.also {
            require(SSH_FINGERPRINT_REGEX.matches(it)) { "Invalid SSH host key fingerprint" }
        }
        val now = System.currentTimeMillis()
        val result = RemoteHostEntity(
            id = UUID.randomUUID().toString(),
            name = finalName,
            host = "",
            port = 22,
            username = finalUser,
            authType = AUTH_MANAGED_KEY,
            sshKeyId = sshKeyId,
            trustedHostKeySha256 = normalizedFingerprint,
            connectionRevision = UUID.randomUUID().toString(),
            createdAt = now,
            updatedAt = now,
            lastAddressValue = RELAY_LAST_ADDRESS,
            relayValue = encodeRemoteHostRelay(normalizedRelay),
        )
        hostDao.insert(result)
        if (normalizedFingerprint == null) {
            remoteRuntime.configuration(result.id, RemoteConfigurationState.HOST_KEY_UNTRUSTED, result.connectionRevision)
        }
        return result
    }

    suspend fun updateRelayHost(
        id: String,
        name: String,
        username: String,
        sshKeyId: String,
        relay: RemoteHostRelay,
        trustedHostKeySha256: String?,
    ): Boolean {
        requireUsableSshKey(sshKeyId)
        val previous = hostDao.getById(id) ?: return false
        val finalName = name.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_host_name_required) } }
        val finalUser = username.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_username_required) } }
        val normalizedHostId = relay.hostId.trim().lowercase()
        require(RelayIds.isHostId(normalizedHostId)) { "Invalid relay host id" }
        val normalizedRelay = RemoteHostRelay(
            url = relay.endpoint.baseUrl,
            hostId = normalizedHostId,
            accessToken = relay.accessToken?.takeIf { it.isNotEmpty() },
            enabled = true,
        )
        val normalizedPin = trustedHostKeySha256?.trim()?.takeIf { it.isNotEmpty() }?.also {
            require(SSH_FINGERPRINT_REGEX.matches(it)) { "Invalid SSH host key fingerprint" }
        }
        val relayChanged = previous.relay != normalizedRelay
        val changedConnection = relayChanged || previous.username != finalUser ||
            previous.sshKeyId != sshKeyId || previous.authType != AUTH_MANAGED_KEY ||
            previous.trustedHostKeySha256 != normalizedPin
        val revision = if (changedConnection) UUID.randomUUID().toString() else previous.connectionRevision
        val now = System.currentTimeMillis()
        hostDao.updateConnection(previous.copy(
            name = finalName,
            username = finalUser,
            authType = AUTH_MANAGED_KEY,
            sshKeyId = sshKeyId,
            trustedHostKeySha256 = normalizedPin,
            connectionRevision = revision,
            updatedAt = now,
        ))
        hostDao.updateRelay(id, encodeRemoteHostRelay(normalizedRelay), revision, now)
        if (previous.sshKeyId == null) withContext(Dispatchers.IO) {
            credentialStore.delete(id)
        }
        if (changedConnection) invalidateRemoteHostWorkspaces(id)
        return true
    }

    suspend fun updateHost(
        id: String,
        name: String,
        host: String,
        port: Int,
        username: String,
        authentication: RemoteAuthentication? = null,
        sshKeyId: String? = null,
    ): Boolean {
        require(authentication == null || sshKeyId == null) {
            workspaceStrings.getString(R.string.workspace_error_auth_selection)
        }
        if (sshKeyId != null) requireUsableSshKey(sshKeyId)
        val previous = hostDao.getById(id) ?: return false
        val finalName = name.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_host_name_required) } }
        val finalHost = host.trim().also {
            require(it.isNotEmpty() || previous.relay != null) { workspaceStrings.getString(R.string.workspace_error_host_address_required) }
        }
        val finalUser = username.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_username_required) } }
        require(port in 1..65535) { workspaceStrings.getString(R.string.workspace_error_port_invalid) }
        val changedEndpoint = previous.host.isNotEmpty() && finalHost.isNotEmpty() && (previous.host != finalHost || previous.port != port)
        val changedConnection = previous.host != finalHost || previous.port != port || previous.username != finalUser ||
            authentication != null || (sshKeyId != null && sshKeyId != previous.sshKeyId)
        val oldAuthentication = if (authentication != null) withContext(Dispatchers.IO) {
            runCatching { credentialStore.load(id) }.getOrNull()
        } else null
        if (authentication != null) withContext(Dispatchers.IO) {
            credentialStore.save(id, authentication)
        }
        try {
            hostDao.updateConnection(previous.copy(
                name = finalName,
                host = finalHost,
                port = port,
                username = finalUser,
                authType = when {
                    authentication != null -> authType(authentication)
                    sshKeyId != null -> AUTH_MANAGED_KEY
                    else -> previous.authType
                },
                sshKeyId = if (authentication != null) null else sshKeyId ?: previous.sshKeyId,
                trustedHostKeySha256 = previous.trustedHostKeySha256.takeUnless { changedEndpoint },
                connectionRevision = if (changedConnection) UUID.randomUUID().toString()
                    else previous.connectionRevision,
                updatedAt = System.currentTimeMillis(),
            ))
        } catch (error: Throwable) {
            if (authentication != null) withContext(NonCancellable + Dispatchers.IO) {
                if (oldAuthentication != null) credentialStore.save(id, oldAuthentication)
                else credentialStore.delete(id)
            }
            throw error
        }
        if (sshKeyId != null && previous.sshKeyId == null) withContext(Dispatchers.IO) {
            credentialStore.delete(id)
        }
        if (changedConnection) invalidateRemoteHostWorkspaces(id)
        return true
    }

    suspend fun addHostAddress(id: String, host: String, port: Int): Boolean =
        editHostAddresses(id, host, port)

    suspend fun removeHostAddress(id: String, host: String, port: Int): Boolean =
        editHostAddresses(id, host, port, remove = true)

    /** Discovery may learn an address, but can never establish or replace trust. */
    suspend fun learnHostAddress(id: String, host: String, port: Int, hostKeySha256: String): Boolean =
        editHostAddresses(id, host, port, requiredPin = hostKeySha256)

    private suspend fun editHostAddresses(
        id: String, host: String, port: Int, remove: Boolean = false, requiredPin: String? = null,
    ): Boolean {
        while (true) {
            val current = hostDao.getById(id) ?: return false
            if (requiredPin != null && (current.trustedHostKeySha256 == null || current.trustedHostKeySha256 != requiredPin)) return false
            val address = RemoteHostAddress(host.trim().also {
                require(it.isNotEmpty() && it.none { char -> char.isWhitespace() || char == '\u0000' }) {
                    workspaceStrings.getString(R.string.workspace_error_host_address_required)
                }
            }, port.also { require(it in 1..65535) { workspaceStrings.getString(R.string.workspace_error_port_invalid) } })
            val addresses = current.addresses
            val updated = if (remove) {
                if (address !in addresses) return true
                if (addresses.size == 1 && current.relay == null) return false
                addresses - address
            } else {
                if (address in addresses) return true
                addresses + address
            }
            val last = current.lastAddress?.takeIf { it in updated }?.storageValue
                ?: current.lastAddressValue.takeIf { it == RELAY_LAST_ADDRESS && current.relay != null }
            val nextHost = updated.firstOrNull()?.host.orEmpty()
            val nextPort = updated.firstOrNull()?.port ?: current.port
            if (hostDao.compareAndSetAddresses(id, nextHost, nextPort,
                    encodeRemoteHostAddresses(updated.drop(1)), last, current.host, current.port,
                    current.alternateAddresses, current.lastAddressValue, current.connectionRevision,
                    current.trustedHostKeySha256) > 0) return true
            currentCoroutineContext().ensureActive()
        }
    }

    /** Discover without authentication; the UI must display and explicitly confirm this key. */
    suspend fun discoverHostKey(id: String): RemoteHostKey {
        val host = hostDao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_host_not_found, id))
        return discoverSavedHostKey(host)
    }

    /** Re-check the presented key at trust time to avoid pinning a stale fingerprint. */
    suspend fun trustHostKey(id: String, fingerprintSha256: String): Boolean {
        val host = hostDao.getById(id) ?: return false
        require(fingerprintSha256.isNotBlank()) { workspaceStrings.getString(R.string.workspace_error_fingerprint_required) }
        val liveKey = discoverSavedHostKey(host)
        require(liveKey.sha256Fingerprint == fingerprintSha256) {
            workspaceStrings.getString(R.string.workspace_error_host_key_changed)
        }
        hostDao.updateConnection(host.copy(
            trustedHostKeySha256 = fingerprintSha256,
            connectionRevision = if (host.trustedHostKeySha256 != fingerprintSha256)
                UUID.randomUUID().toString() else host.connectionRevision,
            updatedAt = System.currentTimeMillis(),
        ))
        if (host.trustedHostKeySha256 != fingerprintSha256) invalidateRemoteHostWorkspaces(id)
        return true
    }

    suspend fun testHost(id: String): Boolean {
        val host = hostDao.getById(id) ?: return false
        val revision = host.connectionRevision
        remoteRuntime.begin(id, revision = revision)
        var stage = RemoteConnectionStage.CONNECTING
        try {
            val config = try {
                host.config()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val state = if (host.trustedHostKeySha256 == null)
                    RemoteConfigurationState.HOST_KEY_UNTRUSTED
                else RemoteConfigurationState.CREDENTIAL_MISSING
                remoteRuntime.configurationFailed(id, state = state,
                    reason = state.shortReason(), revision = revision)
                stage = RemoteConnectionStage.FINISHED
                throw error
            }
            val platform = withSavedHostConnection(host, config) { it.platform }
            hostDao.updateDetectedPlatform(id, revision, platform.storageName)
            remoteRuntime.connected(id, revision = revision)
            stage = RemoteConnectionStage.OPERATING
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (stage == RemoteConnectionStage.CONNECTING) {
                remoteRuntime.connectionFailed(id, reason = shortConnectionReason(error),
                    revision = revision)
                stage = RemoteConnectionStage.FINISHED
            }
            throw error
        } finally {
            when (stage) {
                RemoteConnectionStage.CONNECTING -> remoteRuntime.abandoned(id, revision = revision)
                RemoteConnectionStage.OPERATING -> remoteRuntime.completed(id, revision = revision)
                RemoteConnectionStage.FINISHED -> Unit
            }
        }
        for (workspace in dao.getByRemoteHostId(id)) {
            try {
                withRemoteWorkspace(workspace, recordOperation = false) { }
                // Host changes (e.g. easy-mode password -> managed key switch) invalidate remote
                // workspaces to DISABLED; restore READY once both SSH and the directory check pass.
                if (workspace.shellStatus != WorkspaceShellStatus.READY.name &&
                    hostDao.getById(id)?.connectionRevision == revision &&
                    dao.getById(workspace.id)?.let {
                        it.isRemote && it.remoteHostId == id && it.remotePath == workspace.remotePath
                    } == true
                ) {
                    updateShellState(workspace.id, WorkspaceShellStatus.READY.name)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The workspace's directory check is recorded separately from host connectivity.
            }
        }
        return true
    }

    /**
     * The SSH account's home directory on a verified host, used as the default root when a
     * guided setup creates the host's first workspace.
     */
    suspend fun remoteHome(id: String): String {
        val host = hostDao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_host_not_found, id))
        val config = host.config()
        val (platform, home) = withSavedHostConnection(host, config) { session ->
            session.platform to if (session.platform == me.rerere.workspace.RemotePlatform.WINDOWS) session.homeDirectory
            else session.execute("printf '%s' \"\$HOME\"", timeoutMillis = 15_000).stdout.trim()
        }
        hostDao.updateDetectedPlatform(id, host.connectionRevision, platform.storageName)
        require(home.startsWith('/') && home != "/" && home.none { it == '\n' || it == '\u0000' }) {
            workspaceStrings.getString(R.string.workspace_error_absolute_path)
        }
        return home
    }

    /**
     * Runs the host helper's `space` command ([args] are fixed words and app-made Space names; any
     * user text goes in [stdin]) on a fresh connection to the saved host [hostId].
     */
    suspend fun runSpaceHelper(
        hostId: String,
        args: List<String>,
        stdin: ByteArray? = null,
        timeoutMillis: Long = 60_000,
    ): WorkspaceCommandResult {
        require(args.isNotEmpty() && args.all { SPACE_HELPER_ARG.matches(it) }) { "Invalid Space helper arguments" }
        val spaces = requireNotNull(cuaSpaces) { "cua Spaces are unavailable" }
        val host = hostDao.getById(hostId) ?: error(workspaceStrings.getString(R.string.workspace_remote_host_not_found))
        return withSavedHostConnection(host, host.config()) { session ->
            spaces.ensureHelper(session)
            session.execute(spaceHelperCommand(session.platform, args),
                timeoutMillis = timeoutMillis, stdin = stdin?.inputStream())
        }
    }

    /**
     * Runs one fixed [command] on the saved host [hostId] in its own PTY, so the user can watch it and
     * answer prompts such as sudo's password on the phone. Closing the terminal ends its SSH session.
     */
    suspend fun openHostCommandTerminal(hostId: String, command: String, columns: Int, rows: Int): RemoteTerminalConnection {
        val host = hostDao.getById(hostId) ?: error(workspaceStrings.getString(R.string.workspace_remote_host_not_found))
        val session = connectSavedHost(host.id, host.config(), host.connectionRevision)
        try {
            val pty = runRemoteInterruptible {
                session.openTerminal(columns, rows, me.rerere.workspace.RemoteTerminalCommandSpec(command, ""), false)
            }
            return RemoteTerminalConnection(pty) { session.close() }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { session.close() }
            throw error
        }
    }

    /** Probe only: never records an address, platform, or trusted fingerprint. */
    suspend fun checkKeySignIn(host: String, port: Int, username: String, sshKeyId: String): KeySignInCheck {
        val authentication = loadVerifiedSshKey(sshKeyId)
        return runRemoteInterruptible {
            remoteTransport.checkKeySignIn(host, port, username, authentication, timeoutMillis = 6_000)
        }
    }

    /**
     * Fresh pinned saved-host connection: unpair this phone from Sunshine before removing the helper/key.
     * False means the server refused the key before any dispatch; unpair failures leave local records intact.
     */
    suspend fun revokeComputerAccess(hostId: String, command: String, expectedConnectionRevision: String? = null): Boolean {
        val host = requireNotNull(hostDao.getById(hostId)) { "Computer not found" }
        if (expectedConnectionRevision != null && host.connectionRevision != expectedConnectionRevision) {
            throw WorkspaceToolTargetChangedException()
        }
        require(host.sshKeyId != null) { "Computer does not use a Miffan key" }
        val config = host.config()
        require(config.authentication is RemoteAuthentication.PrivateKey) { "Computer does not sign in with a key" }
        val session = try {
            connectSavedHost(host.id, config, host.connectionRevision)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (isRemoteKeyAuthenticationRefused(error)) return false
            throw error
        }
        try {
            if (hostDao.getById(hostId)?.connectionRevision != host.connectionRevision) {
                throw WorkspaceToolTargetChangedException()
            }
            if (host.streamCertificateSha256 != null) {
                runRemoteOperation(session) {
                    requireNotNull(sunshineUnpair) { "Sunshine unpairing is unavailable; the computer was kept" }.unpair(session)
                }
                if (hostDao.getById(hostId)?.connectionRevision != host.connectionRevision) {
                    throw WorkspaceToolTargetChangedException()
                }
            }
            val result = runRemoteOperation(session) { session.execute(command, timeoutMillis = 30_000) }
            check(!result.timedOut && result.exitCode == 0) {
                "Could not forget Miffan on the computer: ${result.stderr.trim().ifEmpty { result.stdout.trim() }}"
            }
            return true
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { session.close() }
        }
    }

    suspend fun deleteHost(id: String): Boolean {
        if (hostDao.getById(id) == null) return false
        require(dao.countByRemoteHostId(id) == 0) { workspaceStrings.getString(R.string.workspace_delete_linked_workspaces_first) }
        hostDao.deleteById(id)
        withContext(Dispatchers.IO) { credentialStore.delete(id) }
        remoteRuntime.forgetHost(id)
        return true
    }

    suspend fun createRemoteWorkspace(name: String, hostId: String, remoteRoot: String): WorkspaceEntity {
        val host = hostDao.getById(hostId) ?: error(workspaceStrings.getString(R.string.workspace_error_host_not_found, hostId))
        if (host.trustedHostKeySha256 == null) {
            remoteRuntime.configuration(hostId, RemoteConfigurationState.HOST_KEY_UNTRUSTED,
                host.connectionRevision)
            error(workspaceStrings.getString(R.string.workspace_fingerprint_not_confirmed))
        }
        val path = remoteRoot.trim().trimEnd('/').ifEmpty { "/" }
        require(path.startsWith('/') && !path.contains('\u0000') && path.split('/').none { it == ".." || it == "." }) {
            workspaceStrings.getString(R.string.workspace_error_absolute_path)
        }
        require(path != "/") {
            workspaceStrings.getString(R.string.workspace_error_root_path)
        }
        val finalName = name.trim().also { require(it.isNotEmpty()) { workspaceStrings.getString(R.string.workspace_error_name_required) } }
        require(!isNameTaken(finalName, null)) { workspaceStrings.getString(R.string.workspace_error_name_duplicate, finalName) }
        val workspaceId = UUID.randomUUID().toString()
        val revision = host.connectionRevision
        remoteRuntime.begin(hostId, workspaceId, revision)
        var stage = RemoteConnectionStage.CONNECTING
        var lease: RemoteWorkspaceConnectionPool<RemoteWorkspaceSession>.Lease? = null
        val resolvedPath = try {
            val config = try {
                host.config(remoteRoot = path)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                remoteRuntime.configurationFailed(hostId, workspaceId,
                    RemoteConfigurationState.CREDENTIAL_MISSING,
                    RemoteConfigurationState.CREDENTIAL_MISSING.shortReason(), revision)
                stage = RemoteConnectionStage.FINISHED
                throw error
            }
            val opened = openLeasedConnection(
                RemoteConnectionIdentity(workspaceId, hostId, revision, path), config,
                verifyPath = false,
            ).also { lease = it }.session
            stage = RemoteConnectionStage.OPERATING
            remoteRuntime.connected(hostId, workspaceId, revision)
            val result = runRemoteOperation(opened) {
                if (opened.platform == me.rerere.workspace.RemotePlatform.WINDOWS) {
                    // Opening already verified the selected directory using SFTP.
                    WorkspaceCommandResult(exitCode = 0, stdout = opened.resolvedRoot, stderr = "")
                } else opened.execute("pwd", timeoutMillis = 15_000)
            }
            when {
                result.timedOut -> {
                    remoteRuntime.operation(workspaceId, RemoteOperationOutcome.OUTCOME_UNKNOWN,
                        workspaceStrings.getString(R.string.workspace_directory_check_timeout), revision = revision)
                    error(workspaceStrings.getString(R.string.workspace_error_path_timeout))
                }
                result.exitCode != 0 -> {
                    remoteRuntime.operation(workspaceId, RemoteOperationOutcome.COMMAND_FAILED,
                        workspaceStrings.getString(R.string.workspace_directory_check_exit, result.exitCode), result.exitCode, revision)
                    error(workspaceStrings.getString(R.string.workspace_remote_directory_unavailable))
                }
                else -> remoteRuntime.operation(workspaceId, RemoteOperationOutcome.SUCCESS,
                    revision = revision)
            }
            opened.resolvedRoot
        } catch (error: CancellationException) {
            if (stage == RemoteConnectionStage.OPERATING) remoteRuntime.operation(workspaceId,
                RemoteOperationOutcome.OUTCOME_UNKNOWN, workspaceStrings.getString(R.string.workspace_cancelled_outcome_unknown),
                revision = revision)
            remoteRuntime.forgetWorkspace(workspaceId)
            throw error
        } catch (error: RemoteWorkspaceDirectoryException) {
            if (stage == RemoteConnectionStage.CONNECTING) {
                remoteRuntime.directoryFailed(hostId, workspaceId, workspaceStrings.getString(R.string.workspace_remote_directory_unavailable), revision)
                stage = RemoteConnectionStage.FINISHED
            }
            remoteRuntime.forgetWorkspace(workspaceId)
            throw error
        } catch (error: Exception) {
            if (stage == RemoteConnectionStage.CONNECTING) {
                remoteRuntime.connectionFailed(hostId, workspaceId, shortConnectionReason(error),
                    revision)
                stage = RemoteConnectionStage.FINISHED
            }
            remoteRuntime.forgetWorkspace(workspaceId)
            throw error
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { lease?.close() } }
            when (stage) {
                RemoteConnectionStage.CONNECTING -> remoteRuntime.abandoned(hostId, workspaceId, revision)
                RemoteConnectionStage.OPERATING -> remoteRuntime.completed(hostId, workspaceId, revision)
                RemoteConnectionStage.FINISHED -> Unit
            }
        }
        require(resolvedPath != "/") {
            workspaceStrings.getString(R.string.workspace_error_root_path)
        }
        if (hostDao.getById(hostId)?.connectionRevision != revision) {
            remoteRuntime.forgetWorkspace(workspaceId)
            throw WorkspaceToolTargetChangedException()
        }
        val now = System.currentTimeMillis()
        return WorkspaceEntity(
            id = workspaceId,
            name = finalName,
            root = UUID.randomUUID().toString(), // local storage identity, never a remote path
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = now,
            updatedAt = now,
            kind = WorkspaceEntity.KIND_REMOTE,
            remoteHostId = hostId,
            remotePath = resolvedPath,
        ).also {
            dao.upsert(it)
            if (it.remotePath != path) remoteConnections.invalidate(workspaceId)
        }
    }

    /** SPACE workspaces run their files and commands inside the cua Space, never on the host. */
    private fun remoteFiles(workspace: WorkspaceEntity, session: RemoteWorkspaceSession): RemoteWorkspaceFiles =
        if (workspace.isSpace) requireNotNull(cuaSpaces) { "cua Spaces are unavailable" }.files(workspace, session)
        else session

    /** Drops the Space's terminals and cached client, e.g. before the Space is reset. */
    fun forgetSpaceConnection(id: String) {
        closeRemoteTerminals(id)
        cuaSpaces?.forget(id)
    }

    /** Runs [command] in a partner's own computer for the app itself (not a partner's tool call). */
    suspend fun runInSpace(id: String, command: String, timeoutMillis: Long): WorkspaceCommandResult = withContext(Dispatchers.IO) {
        val workspace = requireNotNull(dao.getById(id)?.takeIf { it.isSpace }) { "Not a partner's own computer" }
        withRemoteWorkspace(workspace, recordOperation = false) { it.execute(command, "", timeoutMillis) }
    }

    /** The Space now goes online through [proxy]: a connection made without it is rebuilt on next use. */
    fun useSpaceProxy(id: String, proxy: String?) {
        cuaSpaces?.forgetUnlessProxy(id, proxy)
    }

    /**
     * Records a partner's own computer: the cua Space [spaceName] already created on [hostId] by the
     * helper. Its files live in the Space under [SpaceWorkspaceFiles.DEFAULT_ROOT].
     */
    suspend fun createSpaceWorkspace(
        name: String,
        hostId: String,
        spaceName: String,
        cpus: Int,
        memoryMb: Int,
        handoff: String,
    ): WorkspaceEntity {
        require(CuaSpaceSessions.SPACE_NAME.matches(spaceName)) { "Invalid Space name" }
        requireNotNull(hostDao.getById(hostId)) { workspaceStrings.getString(R.string.workspace_remote_host_not_found) }
        val now = System.currentTimeMillis()
        return WorkspaceEntity(
            id = UUID.randomUUID().toString(),
            name = name,
            root = UUID.randomUUID().toString(), // local storage identity, never a remote path
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = now,
            updatedAt = now,
            kind = WorkspaceEntity.KIND_SPACE,
            remoteHostId = hostId,
            remotePath = SpaceWorkspaceFiles.DEFAULT_ROOT,
            spaceName = spaceName,
            spaceCpus = cpus,
            spaceMemoryMb = memoryMb,
            spaceHandoff = handoff,
        ).also { dao.upsert(it) }
    }

    /** Gives a Space made before handoff folders existed its folder; keeps one it already has. */
    suspend fun setSpaceHandoffIfMissing(id: String, handoff: String): String? {
        val workspace = dao.getById(id)?.takeIf { it.isSpace } ?: return null
        workspace.spaceHandoff?.let { return it }
        dao.upsert(workspace.copy(spaceHandoff = handoff, updatedAt = System.currentTimeMillis()))
        return handoff
    }

    suspend fun updateSpaceSize(id: String, cpus: Int, memoryMb: Int) {
        val workspace = dao.getById(id)?.takeIf { it.isSpace } ?: return
        dao.upsert(workspace.copy(spaceCpus = cpus, spaceMemoryMb = memoryMb, updatedAt = System.currentTimeMillis()))
    }

    private fun authType(authentication: RemoteAuthentication): String = when (authentication) {
        is RemoteAuthentication.Password -> "PASSWORD"
        is RemoteAuthentication.PrivateKey -> "PRIVATE_KEY"
    }

    suspend fun exportSshPrivateKey(id: String, passphrase: String? = null): String {
        val stored = loadVerifiedSshKey(id)
        return withContext(Dispatchers.Default) { SshKeyCodec.exportPrivateKey(stored.pem, passphrase) }
    }

    private suspend fun requireUsableSshKey(id: String) {
        require(hasSshKeyMaterial(id)) {
            workspaceStrings.getString(R.string.workspace_error_key_material_missing)
        }
    }

    private suspend fun loadVerifiedSshKey(id: String): RemoteAuthentication.PrivateKey {
        val key = sshKeyDao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_key_not_found))
        val stored = withContext(Dispatchers.IO) { sshKeyCredentialStore.load(id) }
        val material = withContext(Dispatchers.Default) {
            SshKeyCodec.importPrivateKey(stored.pem)
        }
        require(material.algorithm == key.algorithm && material.fingerprint == key.fingerprint &&
            material.publicKey == key.publicKey
        ) { workspaceStrings.getString(R.string.workspace_error_key_metadata_mismatch) }
        return stored
    }

    private suspend fun invalidateRemoteHostWorkspaces(hostId: String) {
        val workspaceIds = dao.getByRemoteHostId(hostId).mapTo(mutableSetOf()) { it.id }
        workspaceIds.forEach { id ->
            closeRemoteTerminals(id)
            remoteConnections.invalidate(id)
        }
        hostDao.getById(hostId)?.let { host ->
            remoteRuntime.revisionChanged(hostId, host.connectionRevision, workspaceIds)
            remoteRuntime.configuration(hostId,
                if (host.trustedHostKeySha256 == null) RemoteConfigurationState.HOST_KEY_UNTRUSTED
                else RemoteConfigurationState.READY,
                host.connectionRevision)
        }
        dao.updateShellStatusByHostId(
            hostId, WorkspaceShellStatus.DISABLED.name, System.currentTimeMillis(),
        )
        dao.clearToolApprovalsByHostId(hostId)
        settingsStore.update { settings ->
            settings.copy(assistants = settings.assistants.map { assistant ->
                if (assistant.workspaceId?.toString()?.let(workspaceIds::contains) == true) {
                    assistant.withWorkspaceShellApproval(true).copy(
                        workspaceShellApprovalTarget = null,
                        workspacePermissionRevision = UUID.randomUUID().toString(),
                    )
                } else assistant
            })
        }
    }

    private suspend fun RemoteHostEntity.config(remoteRoot: String = "/"): RemoteHostConfig {
        val authentication = if (authType == AUTH_MANAGED_KEY) {
            val keyId = requireNotNull(sshKeyId) { workspaceStrings.getString(R.string.workspace_error_key_not_selected) }
            loadVerifiedSshKey(keyId)
        } else withContext(Dispatchers.IO) { credentialStore.load(id) }
        return RemoteHostConfig(
            host = host.ifBlank { relay?.hostId.orEmpty() },
            port = port,
            username = username,
            authentication = authentication,
            trustedHostKeySha256 = requireNotNull(trustedHostKeySha256) { workspaceStrings.getString(R.string.workspace_fingerprint_not_confirmed) },
            remoteRoot = remoteRoot,
        )
    }

    private suspend fun <T> withRemoteWorkspace(
        workspace: WorkspaceEntity,
        expectedTarget: WorkspaceToolTargetSnapshot? = null,
        recordOperation: Boolean = true,
        block: (RemoteWorkspaceFiles) -> T,
    ): T = withRemoteSession(workspace, expectedTarget, recordOperation) { opened, files ->
        runRemoteOperation(opened) { block(files) }
    }

    private suspend fun <T> withRemoteSession(
        workspace: WorkspaceEntity,
        expectedTarget: WorkspaceToolTargetSnapshot? = null,
        recordOperation: Boolean = true,
        block: suspend (RemoteWorkspaceSession, RemoteWorkspaceFiles) -> T,
    ): T {
        validateLoadedWorkspace(expectedTarget, workspace)
        val hostId = requireNotNull(workspace.remoteHostId) { "Remote workspace has no host" }
        val host = hostDao.getById(hostId)
            ?: error(workspaceStrings.getString(R.string.workspace_error_host_missing, workspace.id))
        val revision = host.connectionRevision
        remoteRuntime.begin(hostId, workspace.id, revision)
        var stage = RemoteConnectionStage.CONNECTING
        var lease: RemoteWorkspaceConnectionPool<RemoteWorkspaceSession>.Lease? = null
        try {
            if (expectedTarget != null && host.connectionRevision != expectedTarget.hostConnectionRevision) {
                throw WorkspaceToolTargetChangedException()
            }
            validateWorkspaceToolTarget(expectedTarget, workspace.id)
            val config = try {
                host.config(requireNotNull(workspace.sshRoot) { "Remote workspace has no root path" })
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val configurationState = when {
                    host.trustedHostKeySha256 == null -> RemoteConfigurationState.HOST_KEY_UNTRUSTED
                    error is IllegalArgumentException && error.message?.startsWith("Invalid SSH") == true ->
                        RemoteConfigurationState.INVALID
                    else -> RemoteConfigurationState.CREDENTIAL_MISSING
                }
                remoteRuntime.configurationFailed(hostId, workspace.id, configurationState,
                    configurationState.shortReason(), revision)
                stage = RemoteConnectionStage.FINISHED
                throw error
            }
            val opened = openLeasedConnection(remoteIdentity(workspace, host), config,
                verifyPath = false)
                .also { lease = it }.session
            if (opened.resolvedRoot != workspace.sshRoot) {
                remoteRuntime.directoryFailed(hostId, workspace.id, workspaceStrings.getString(R.string.workspace_remote_directory_changed), revision)
                stage = RemoteConnectionStage.FINISHED
                throw WorkspaceToolTargetChangedException()
            }
            stage = RemoteConnectionStage.OPERATING
            remoteRuntime.connected(hostId, workspace.id, revision)
            if (hostDao.getById(hostId)?.connectionRevision != revision ||
                dao.getById(workspace.id)?.let {
                    it.isRemote && it.remoteHostId == hostId && it.remotePath == workspace.remotePath
                } != true) throw WorkspaceToolTargetChangedException()
            validateWorkspaceToolTarget(expectedTarget, workspace.id)
            val result = block(opened, remoteFiles(workspace, opened))
            if (!recordOperation) {
                return result
            }
            if (result is WorkspaceCommandResult) {
                val outcome = when {
                    result.timedOut -> RemoteOperationOutcome.OUTCOME_UNKNOWN
                    result.exitCode != 0 -> RemoteOperationOutcome.COMMAND_FAILED
                    else -> RemoteOperationOutcome.SUCCESS
                }
                remoteRuntime.operation(workspace.id, outcome,
                    reason = when (outcome) {
                        RemoteOperationOutcome.OUTCOME_UNKNOWN -> workspaceStrings.getString(R.string.workspace_command_timeout_unknown)
                        RemoteOperationOutcome.COMMAND_FAILED -> workspaceStrings.getString(R.string.workspace_command_exit_code, result.exitCode)
                        else -> null
                    }, exitCode = result.exitCode, revision = revision)
            } else {
                remoteRuntime.operation(workspace.id, RemoteOperationOutcome.SUCCESS,
                    revision = revision)
            }
            return result
        } catch (error: CancellationException) {
            if (stage == RemoteConnectionStage.OPERATING && recordOperation) {
                remoteRuntime.operation(workspace.id, RemoteOperationOutcome.OUTCOME_UNKNOWN,
                    workspaceStrings.getString(R.string.workspace_cancelled_outcome_unknown), revision = revision)
            }
            throw error
        } catch (error: RemoteWorkspaceDirectoryException) {
            if (stage == RemoteConnectionStage.CONNECTING) {
                remoteRuntime.directoryFailed(hostId, workspace.id, workspaceStrings.getString(R.string.workspace_remote_directory_unavailable), revision)
                stage = RemoteConnectionStage.FINISHED
            }
            throw error
        } catch (error: WorkspaceToolTargetChangedException) {
            remoteConnections.invalidate(workspace.id)
            throw error
        } catch (error: Exception) {
            if (stage == RemoteConnectionStage.CONNECTING) {
                remoteRuntime.connectionFailed(hostId, workspace.id,
                    reason = shortConnectionReason(error), revision = revision)
                stage = RemoteConnectionStage.FINISHED
            } else if (stage == RemoteConnectionStage.OPERATING) {
                val transportLost = lease?.session?.isConnected == false
                val outcomeUnknown = transportLost || error is JSchException ||
                    error is SftpException || error is RemoteFileTimeoutException
                if (transportLost) {
                    // The UI reads the relay's reason (idle, quota…) with Throwable.relaySessionClose().
                    lease?.session?.relayClose?.let { if (error.relaySessionClose() == null) error.addSuppressed(it) }
                    lease?.session?.let { remoteConnections.connectionLost(workspace.id, it) }
                    remoteRuntime.connectionLost(hostId,
                        workspaceStrings.getString(R.string.workspace_ssh_interrupted), revision)
                }
                if (recordOperation) remoteRuntime.operation(workspace.id,
                    if (outcomeUnknown) RemoteOperationOutcome.OUTCOME_UNKNOWN
                    else RemoteOperationOutcome.FILE_FAILED,
                    reason = when {
                        transportLost -> workspaceStrings.getString(R.string.workspace_connection_lost_unknown)
                        error is RemoteFileTimeoutException -> workspaceStrings.getString(R.string.workspace_remote_file_timeout)
                        outcomeUnknown -> workspaceStrings.getString(R.string.workspace_connection_lost_unknown)
                        else -> workspaceStrings.getString(R.string.workspace_file_or_command_failed)
                    },
                    revision = revision)
            }
            throw error
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { lease?.close() } }
            when (stage) {
                RemoteConnectionStage.CONNECTING -> remoteRuntime.abandoned(hostId, workspace.id, revision)
                RemoteConnectionStage.OPERATING -> remoteRuntime.completed(hostId, workspace.id, revision)
                RemoteConnectionStage.FINISHED -> Unit
            }
        }
    }

    /** Manual user terminal: uses the SSH account's permissions, independently of AI tool grants. */
    suspend fun openRemoteTerminal(
        id: String,
        columns: Int = 80,
        rows: Int = 24,
        expectedHostId: String? = null,
        expectedHostRevision: String? = null,
        expectedRemoteRoot: String? = null,
        command: me.rerere.workspace.RemoteTerminalCommandSpec? = null,
        expectedTarget: WorkspaceToolTargetSnapshot? = null,
        persistentCommands: Boolean = false,
    ): RemoteTerminalConnection {
        if (command != null || persistentCommands) requireNotNull(expectedTarget) { "Terminal command requires a saved tool target" }
        validateWorkspaceToolTarget(expectedTarget, id, requireShell = command != null || persistentCommands)
        require(columns in 1..1000 && rows in 1..1000) { workspaceStrings.getString(R.string.workspace_error_terminal_size) }
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_not_found))
        require(workspace.isRemote) { workspaceStrings.getString(R.string.workspace_remote_required) }
        val hostId = requireNotNull(workspace.remoteHostId) { "Remote workspace has no host" }
        val host = hostDao.getById(hostId) ?: error(workspaceStrings.getString(R.string.workspace_remote_host_not_found))
        if (!workspace.isSpace && !host.supportsInteractiveTerminal) throw me.rerere.workspace.RemoteTerminalUnsupportedException()
        val revision = host.connectionRevision
        if ((expectedHostId != null && expectedHostId != hostId) ||
            (expectedHostRevision != null && expectedHostRevision != revision) ||
            (expectedRemoteRoot != null && expectedRemoteRoot != workspace.remotePath)
        ) throw WorkspaceToolTargetChangedException()
        remoteRuntime.begin(hostId, id, revision)
        var lease: RemoteWorkspaceConnectionPool<RemoteWorkspaceSession>.Lease? = null
        var terminal: RemoteTerminal? = null
        var handedOff = false
        var classified = false
        try {
            val config = try {
                host.config(requireNotNull(workspace.sshRoot) { "Remote workspace has no root path" })
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val state = if (host.trustedHostKeySha256 == null) RemoteConfigurationState.HOST_KEY_UNTRUSTED
                    else RemoteConfigurationState.CREDENTIAL_MISSING
                remoteRuntime.configurationFailed(hostId, id, state, state.shortReason(), revision)
                classified = true
                throw error
            }
            val opened = openLeasedConnection(remoteIdentity(workspace, host), config,
                verifyPath = false)
                .also { lease = it }.session
            if (opened.resolvedRoot != workspace.sshRoot ||
                hostDao.getById(hostId)?.connectionRevision != revision ||
                dao.getById(id)?.let { it.isRemote && it.remoteHostId == hostId && it.remotePath == workspace.remotePath } != true
            ) throw WorkspaceToolTargetChangedException()
            validateWorkspaceToolTarget(expectedTarget, id, requireShell = command != null || persistentCommands)
            val pty = runRemoteOperation(opened) {
                remoteFiles(workspace, opened).openTerminal(columns, rows, command, persistentCommands).also { terminal = it }
            }
            currentCoroutineContext().ensureActive()
            // Metadata may change during the PTY handshake; never hand off an unexpected target.
            if (hostDao.getById(hostId)?.connectionRevision != revision ||
                dao.getById(id)?.let { it.isRemote && it.remoteHostId == hostId && it.remotePath == workspace.remotePath } != true
            ) throw WorkspaceToolTargetChangedException()
            remoteRuntime.connected(hostId, id, revision)
            lateinit var connection: RemoteTerminalConnection
            connection = RemoteTerminalConnection(pty) {
                synchronized(terminalLock) {
                    activeTerminals[id]?.remove(connection)
                    if (activeTerminals[id].isNullOrEmpty()) activeTerminals.remove(id)
                }
                try { lease?.close() } finally { remoteRuntime.completed(hostId, id, revision) }
            }
            synchronized(terminalLock) { activeTerminals.getOrPut(id, ::mutableSetOf) += connection }
            handedOff = true
            return connection
        } catch (error: CancellationException) {
            throw error
        } catch (error: WorkspaceToolTargetChangedException) {
            remoteConnections.invalidate(id)
            throw error
        } catch (error: RemoteWorkspaceDirectoryException) {
            remoteRuntime.directoryFailed(hostId, id, workspaceStrings.getString(R.string.workspace_remote_directory_unavailable), revision)
            classified = true
            throw error
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!classified) {
                remoteRuntime.connectionFailed(hostId, id, shortConnectionReason(error), revision)
                classified = true
            }
            throw error
        } finally {
            if (!handedOff) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { terminal?.close() }
                    runCatching { lease?.close() }
                }
                if (!classified) remoteRuntime.abandoned(hostId, id, revision)
            }
        }
    }

    /**
     * Opens a long-lived resource (a screen stream, an MCP process) on the workspace's verified
     * SSH connection. The returned handle keeps the connection leased until closed and is closed
     * for the caller on disconnect or when the host's connection identity changes.
     */
    suspend fun <T : Closeable> openLeasedRemote(
        id: String,
        open: (RemoteWorkspaceSession) -> T,
    ): LeasedRemote<T> = openLeased(id, space = false) { _, ssh -> open(ssh) }

    /**
     * Like [openLeasedRemote], for a resource of a partner's own computer: [open] gets the Space's client
     * over the host's SSH session (e.g. the Space's own desktop).
     */
    suspend fun <T : Closeable> openLeasedSpace(
        id: String,
        open: (SpaceClient) -> T,
    ): LeasedRemote<T> = openLeased(id, space = true) { workspace, ssh ->
        open(requireNotNull(cuaSpaces) { "cua Spaces are unavailable" }.client(workspace, ssh))
    }

    private suspend fun <T : Closeable> openLeased(
        id: String,
        space: Boolean,
        open: (WorkspaceEntity, RemoteWorkspaceSession) -> T,
    ): LeasedRemote<T> {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_not_found))
        require(workspace.isRemote) { workspaceStrings.getString(R.string.workspace_remote_required) }
        // Host resources (its desktop streams, cua-driver) are not a Space's, and a Space's are not the host's.
        require(workspace.isSpace == space) { "Host resources are not available to a partner's own computer" }
        val hostId = requireNotNull(workspace.remoteHostId) { "Remote workspace has no host" }
        val host = hostDao.getById(hostId) ?: error(workspaceStrings.getString(R.string.workspace_remote_host_not_found))
        val revision = host.connectionRevision
        remoteRuntime.begin(hostId, id, revision)
        var lease: RemoteWorkspaceConnectionPool<RemoteWorkspaceSession>.Lease? = null
        var resource: T? = null
        var handedOff = false
        var classified = false
        try {
            val config = try {
                host.config(requireNotNull(workspace.sshRoot) { "Remote workspace has no root path" })
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val state = if (host.trustedHostKeySha256 == null) RemoteConfigurationState.HOST_KEY_UNTRUSTED
                    else RemoteConfigurationState.CREDENTIAL_MISSING
                remoteRuntime.configurationFailed(hostId, id, state, state.shortReason(), revision)
                classified = true
                throw error
            }
            val opened = openLeasedConnection(remoteIdentity(workspace, host), config, verifyPath = false)
                .also { lease = it }.session
            if (opened.resolvedRoot != workspace.sshRoot ||
                hostDao.getById(hostId)?.connectionRevision != revision
            ) throw WorkspaceToolTargetChangedException()
            val value = runRemoteOperation(opened) { open(workspace, opened).also { resource = it } }
            currentCoroutineContext().ensureActive()
            if (hostDao.getById(hostId)?.connectionRevision != revision) throw WorkspaceToolTargetChangedException()
            remoteRuntime.connected(hostId, id, revision)
            lateinit var handle: LeasedRemote<T>
            handle = LeasedRemote(value) {
                synchronized(terminalLock) {
                    activeLeased[id]?.remove(handle)
                    if (activeLeased[id].isNullOrEmpty()) activeLeased.remove(id)
                }
                try { lease?.close() } finally { remoteRuntime.completed(hostId, id, revision) }
            }
            synchronized(terminalLock) { activeLeased.getOrPut(id, ::mutableSetOf) += handle }
            handedOff = true
            return handle
        } catch (error: CancellationException) {
            throw error
        } catch (error: WorkspaceToolTargetChangedException) {
            remoteConnections.invalidate(id)
            throw error
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!classified) {
                remoteRuntime.connectionFailed(hostId, id, shortConnectionReason(error), revision)
                classified = true
            }
            throw error
        } finally {
            if (!handedOff) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { resource?.close() }
                    runCatching { lease?.close() }
                }
                if (!classified) remoteRuntime.abandoned(hostId, id, revision)
            }
        }
    }

    private enum class RemoteConnectionStage { CONNECTING, OPERATING, FINISHED }

    private fun RemoteConfigurationState.shortReason(): String = when (this) {
        RemoteConfigurationState.HOST_KEY_UNTRUSTED -> workspaceStrings.getString(R.string.workspace_fingerprint_not_confirmed)
        RemoteConfigurationState.CREDENTIAL_MISSING -> workspaceStrings.getString(R.string.workspace_ssh_credentials_unavailable)
        RemoteConfigurationState.INVALID -> workspaceStrings.getString(R.string.workspace_connection_config_invalid)
        else -> ""
    }

    private fun shortConnectionReason(error: Exception): String = when {
        error is RemoteFileTimeoutException -> workspaceStrings.getString(R.string.workspace_remote_file_unresponsive)
        error is JSchException && error.message?.contains("auth", ignoreCase = true) == true ->
            workspaceStrings.getString(R.string.workspace_ssh_auth_failed)
        error is JSchException && error.message?.contains("timeout", ignoreCase = true) == true ->
            workspaceStrings.getString(R.string.workspace_ssh_timeout)
        else -> workspaceStrings.getString(R.string.workspace_ssh_failed)
    }

    private fun requireRemoteFilesArea(area: WorkspaceStorageArea) {
        require(area == WorkspaceStorageArea.FILES) {
            workspaceStrings.getString(R.string.workspace_error_remote_files_area)
        }
    }

    private fun remotePath(workspace: WorkspaceEntity, path: String): String {
        return mapRemoteRootfsPath(requireNotNull(workspace.remotePath), path)
    }

    suspend fun checkIntegrity() = withContext(Dispatchers.IO) {
        val workspaces = dao.getAll()
        for (workspace in workspaces) {
            if (workspace.isRemote) continue
            val dir = manager.workspaceDir(workspace.root)
            if (!dir.exists()) {
                // 目录缺失时不删除记录(例如恢复备份后工作区文件未随数据库一起恢复),
                // 仅标记为 BROKEN 以保留记录与助手绑定, 避免误删用户工作区
                Log.w(TAG, "Workspace directory missing, marking as broken: id=${workspace.id}, root=${workspace.root}")
                if (workspace.shellStatus != WorkspaceShellStatus.BROKEN.name) {
                    updateShellState(workspace.id, WorkspaceShellStatus.BROKEN.name)
                }
                continue
            }
            val statusName = workspace.shellStatus
            if ((statusName == WorkspaceShellStatus.READY.name || statusName == WorkspaceShellStatus.INSTALLING.name)
                && !manager.hasRootfs(workspace.root)
            ) {
                Log.w(TAG, "Rootfs missing, resetting shell status: id=${workspace.id}")
                updateShellState(workspace.id, WorkspaceShellStatus.DISABLED.name)
            }
        }
    }

    suspend fun getById(id: String): WorkspaceEntity? = dao.getById(id)

    suspend fun create(name: String): WorkspaceEntity = localWorkspaceCreator.create(name)

    suspend fun rename(id: String, name: String): Boolean {
        val workspace = dao.getById(id) ?: return false
        val finalName = name.trim().ifBlank { workspace.name }
        require(!isNameTaken(finalName, excludeId = id)) {
            workspaceStrings.getString(R.string.workspace_error_name_duplicate, finalName)
        }
        dao.upsert(
            workspace.copy(
                name = finalName,
                updatedAt = System.currentTimeMillis(),
            )
        )
        return true
    }

    /** 名字是否已被其他 workspace 占用（trim 后精确匹配，排除 [excludeId] 自身） */
    suspend fun isNameTaken(name: String, excludeId: String?): Boolean {
        val target = name.trim()
        return dao.getAll().any { it.id != excludeId && it.name.trim() == target }
    }

    suspend fun setToolApproval(id: String, toolName: String, needsApproval: Boolean): Boolean {
        val workspace = dao.getById(id) ?: return false
        val overrides = workspace.toolApprovalOverrides() + (toolName to needsApproval)
        dao.upsert(
            workspace.copy(
                toolApprovals = JsonInstant.encodeToString(overrides),
                updatedAt = System.currentTimeMillis(),
            )
        )
        return true
    }

    suspend fun installRootfs(
        id: String,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ): Boolean {
        val workspace = dao.getById(id) ?: return false
        require(!workspace.isRemote) { workspaceStrings.getString(R.string.workspace_error_remote_rootfs) }
        updateShellState(workspace, WorkspaceShellStatus.INSTALLING.name)
        try {
            // runInterruptible 让协程取消转成线程中断, 打断 install 内阻塞的下载/解压循环
            runInterruptible(Dispatchers.IO) {
                val source = RootfsCatalog.forAndroidAbis(Build.SUPPORTED_ABIS.toList())
                rootfsInstaller.install(workspace.root, source, onProgress)
            }
            updateShellState(workspace, WorkspaceShellStatus.READY.name)
            return true
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                restoreShellState(workspace)
            }
            throw e
        } catch (e: InterruptedException) {
            withContext(NonCancellable) {
                restoreShellState(workspace)
            }
            throw CancellationException("Rootfs install cancelled").also { it.initCause(e) }
        } catch (e: Throwable) {
            Log.e(TAG, "installRootfs failed: workspace=${workspace.id}, root=${workspace.root}", e)
            // Installer swaps atomically and restores the previous Rootfs on failure. Preserve the
            // prior state when that rollback left a usable installation in place.
            if (withContext(Dispatchers.IO) { manager.hasRootfs(workspace.root) }) {
                restoreShellState(workspace)
            } else {
                updateShellState(workspace, WorkspaceShellStatus.BROKEN.name)
            }
            throw e
        }
    }

    suspend fun listFiles(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        scopeId: String? = null,
    ): List<WorkspaceFileEntry> = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext emptyList()
        if (workspace.isRemote) {
            requireRemoteFilesArea(area)
            return@withContext withRemoteWorkspace(workspace) { it.list(path) }
        }
        val scope = WorkspaceScope.fromNullableId(scopeId)
        manager.ensureScope(workspace.root, scope)
        manager.listFiles(workspace.root, path, area, scope)
    }

    suspend fun readText(
        id: String,
        path: String,
        scopeId: String? = null,
    ): String = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        if (workspace.isRemote) return@withContext withRemoteWorkspace(workspace) { it.readText(path) }
        val scope = WorkspaceScope.fromNullableId(scopeId)
        manager.ensureScope(workspace.root, scope)
        manager.readText(workspace.root, path, scope = scope)
    }

    suspend fun writeText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean,
        scopeId: String? = null,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        if (workspace.isRemote) return@withContext withRemoteWorkspace(workspace) {
            it.writeText(path, text, overwrite)
        }
        val scope = WorkspaceScope.fromNullableId(scopeId)
        manager.ensureScope(workspace.root, scope)
        manager.writeText(workspace.root, path, text, overwrite, scope = scope)
    }

    /**
     * 读取文本用于应用内预览/编辑, 支持两个存储区.
     * FILES 区走 [WorkspaceManager.readText] (自带大小保护); LINUX 区通过 exportFile 读入内存,
     * 因此这里对 LINUX 区显式做大小限制, 避免大文件撑爆内存.
     */
    suspend fun readTextForPreview(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        scopeId: String? = null,
    ): String = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        if (workspace.isRemote) {
            requireRemoteFilesArea(area)
            return@withContext withRemoteWorkspace(workspace) { it.readText(path, MAX_PREVIEW_BYTES) }
        }
        val scope = WorkspaceScope.fromNullableId(scopeId)
        manager.ensureScope(workspace.root, scope)
        when (area) {
            WorkspaceStorageArea.FILES -> manager.readText(workspace.root, path, scope = scope)
            WorkspaceStorageArea.LINUX,
            WorkspaceStorageArea.HOME,
            WorkspaceStorageArea.TEMP,
            WorkspaceStorageArea.VAR_TEMP,
                -> {
                val size = manager.fileSize(workspace.root, path, area, scope)
                require(size <= MAX_PREVIEW_BYTES) {
                    workspaceStrings.getString(R.string.workspace_file_preview_too_large, size)
                }
                ByteArrayOutputStream().use { out ->
                    manager.exportFile(workspace.root, path, area, out, scope = scope)
                    out.toString(Charsets.UTF_8.name())
                }
            }
        }
    }

    /** Read a UTF-8 file by its absolute Rootfs path for the unified artifact preview screen. */
    suspend fun readRootfsTextForPreview(
        id: String,
        path: String,
        scopeId: String? = null,
    ): String = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        if (workspace.isRemote) return@withContext withRemoteWorkspace(workspace) {
            it.readText(remotePath(workspace, path), MAX_PREVIEW_BYTES)
        }
        val scope = WorkspaceScope.fromNullableId(scopeId)
        manager.ensureScope(workspace.root, scope)
        val size = manager.rootfsFileSize(workspace.root, path, scope)
        require(size <= MAX_PREVIEW_BYTES) {
            workspaceStrings.getString(R.string.workspace_file_in_app_preview_too_large, size)
        }
        ByteArrayOutputStream(size.toInt()).use { out ->
            manager.exportRootfsFile(workspace.root, path, out, scope = scope)
            out.toString(Charsets.UTF_8.name())
        }
    }

    suspend fun importFile(
        id: String,
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
        scopeId: String? = null,
        /** Remote workspaces only; a partner's own computer streams uploads, so it can take far more. */
        maxBytes: Long = REMOTE_IMPORT_MAX_BYTES,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        if (workspace.isRemote) {
            requireRemoteFilesArea(area)
            val target = if (destinationPath.isBlank()) fileName else "${destinationPath.trimEnd('/')}/$fileName"
            return@withContext withRemoteWorkspace(workspace) {
                it.importFile(target, inputStream, overwrite = false, maxBytes = maxBytes)
            }
        }
        val scope = WorkspaceScope.fromNullableId(scopeId)
        manager.ensureScope(workspace.root, scope)
        manager.importFile(workspace.root, destinationPath, area, fileName, inputStream, scope)
    }

    suspend fun fileSize(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        scopeId: String? = null,
    ): Long = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        if (workspace.isRemote) {
            requireRemoteFilesArea(area)
            return@withContext withRemoteWorkspace(workspace) { it.fileSize(path) }
        }
        manager.fileSize(workspace.root, path, area, WorkspaceScope.fromNullableId(scopeId))
    }

    private suspend fun exportRemoteFile(
        workspace: WorkspaceEntity,
        remoteTargetPath: String,
        outputStream: OutputStream,
        maxBytes: Long = Long.MAX_VALUE,
        expectedSizeBytes: Long? = null,
        expectedTarget: WorkspaceToolTargetSnapshot? = null,
        onProgress: ((FileTransferProgress) -> Unit)? = null,
    ) = withRemoteSession(workspace, expectedTarget) { opened, files ->
        if (files is RemoteWorkspaceSession && opened.route is RemoteRoute.P2pQuic) {
            runRemoteOperation(opened) {
                files.exportFile(remoteTargetPath, outputStream, maxBytes) { p ->
                    onProgress?.invoke(p.copy(p2pDirect = true))
                }
            }
            return@withRemoteSession
        }
        if (files is RemoteWorkspaceSession && opened.route is RemoteRoute.Relay) {
            val relayRoute = opened.route as RemoteRoute.Relay
            val hostId = workspace.remoteHostId
            val root = workspace.sshRoot
            if (hostId != null && root != null) {
                val host = hostDao.getById(hostId)
                val relay = host?.relay?.takeIf { it.enabled && it.hostId == relayRoute.hostId }
                val liveP2p = if (host != null && relay != null) {
                    val alreadyLive = relayAccess?.let { access ->
                        p2pPool?.liveEntry(hostId, access.network.current())
                    }
                    when {
                        alreadyLive != null -> alreadyLive
                        expectedSizeBytes != null && expectedSizeBytes < P2P_EXPORT_WAIT_THRESHOLD_BYTES -> null
                        else -> ensureHostP2pTunnel(hostId, relay, relayRoute.socket.ready, waitMillis = 2_500L)
                    }
                } else null
                if (host != null && relay != null && liveP2p != null) {
                    val p2pSession = try {
                        openThroughP2pQuic(relay, host.config(root), liveP2p.tunnel, liveP2p.ready, sameHostAs = opened)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        if (!liveP2p.tunnel.isAlive || error.isP2pTunnelDead()) {
                            p2pPool?.evict(hostId, liveP2p.tunnel)
                        }
                        null
                    }
                    if (p2pSession != null) {
                        val tracker = CountingWriteTracker(outputStream)
                        try {
                            runRemoteOperation(p2pSession) {
                                p2pSession.exportFile(remoteTargetPath, tracker, maxBytes) { p ->
                                    onProgress?.invoke(p.copy(p2pDirect = true))
                                }
                            }
                            return@withRemoteSession
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Throwable) {
                            if (tracker.bytesWritten > 0L) throw error
                            Log.d(TAG, "P2P QUIC file export failed before first byte; falling back: ${error.message}")
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) { runCatching { p2pSession.close() } }
                        }
                    }
                }
            }
            val policy = (opened.route as? RemoteRoute.Relay)?.socket?.ready?.policy
            if (policy != null && relayMediaFasterThanControl(policy)) {
                val knownSize = expectedSizeBytes ?: runCatching {
                    runRemoteOperation(opened) { opened.fileSize(remoteTargetPath) }
                }.getOrNull()
                if (knownSize != null && shouldBorrowRelayMedia(policy, knownSize)) {
                    val mediaSession = tryOpenRelayMediaWorkspaceSession(workspace, opened)
                    if (mediaSession != null) {
                        val tracker = CountingWriteTracker(outputStream)
                        try {
                            runRemoteOperation(mediaSession) {
                                mediaSession.exportFile(remoteTargetPath, tracker, maxBytes) { p ->
                                    onProgress?.invoke(p.copy(relayMedia = true))
                                }
                            }
                            return@withRemoteSession
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Throwable) {
                            if (tracker.bytesWritten > 0L) throw error
                            Log.d(TAG, "Relay media export failed before first byte; falling back to control: ${error.message}")
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) { runCatching { mediaSession.close() } }
                        }
                    }
                }
            }
        }
        runRemoteOperation(opened) {
            files.exportFile(remoteTargetPath, outputStream, maxBytes, onProgress)
        }
    }

    suspend fun exportFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        outputStream: OutputStream,
        scopeId: String? = null,
        expectedSizeBytes: Long? = null,
        onProgress: ((FileTransferProgress) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        if (workspace.isRemote) {
            requireRemoteFilesArea(area)
            return@withContext exportRemoteFile(
                workspace = workspace,
                remoteTargetPath = path,
                outputStream = outputStream,
                expectedSizeBytes = expectedSizeBytes,
                onProgress = onProgress,
            )
        }
        manager.exportFile(
            workspace.root,
            path,
            area,
            outputStream,
            scope = WorkspaceScope.fromNullableId(scopeId),
            onProgress = onProgress?.let { cb ->
                { written, total -> cb(FileTransferProgress(written, total, RemoteTransferChannel.LOCAL)) }
            },
        )
    }

    /** 按 Rootfs 内绝对路径读取文件大小, 支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun rootfsFileSize(
        id: String,
        path: String,
        scopeId: String? = null,
        expectedTarget: WorkspaceToolTargetSnapshot? = null,
    ): Long = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        validateLoadedWorkspace(expectedTarget, workspace)
        validateWorkspaceToolTarget(expectedTarget, id)
        if (workspace.isRemote) return@withContext withRemoteWorkspace(workspace, expectedTarget) {
            it.fileSize(remotePath(workspace, path))
        }
        val scope = WorkspaceScope.fromNullableId(scopeId)
        manager.ensureScope(workspace.root, scope)
        validateWorkspaceToolTarget(expectedTarget, id)
        manager.rootfsFileSize(workspace.root, path, scope)
    }

    /** 按 Rootfs 内绝对路径导出文件内容, 支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun exportRootfsFile(
        id: String,
        path: String,
        outputStream: OutputStream,
        scopeId: String? = null,
        expectedTarget: WorkspaceToolTargetSnapshot? = null,
        expectedSizeBytes: Long? = null,
        onProgress: ((FileTransferProgress) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        validateLoadedWorkspace(expectedTarget, workspace)
        validateWorkspaceToolTarget(expectedTarget, id)
        if (workspace.isRemote) return@withContext exportRemoteFile(
            workspace = workspace,
            remoteTargetPath = remotePath(workspace, path),
            outputStream = outputStream,
            expectedSizeBytes = expectedSizeBytes,
            expectedTarget = expectedTarget,
            onProgress = onProgress,
        )
        val scope = WorkspaceScope.fromNullableId(scopeId)
        manager.ensureScope(workspace.root, scope)
        validateWorkspaceToolTarget(expectedTarget, id)
        manager.exportRootfsFile(
            workspace.root,
            path,
            outputStream,
            scope = scope,
            onProgress = onProgress?.let { cb ->
                { written, total -> cb(FileTransferProgress(written, total, RemoteTransferChannel.LOCAL)) }
            },
        )
    }

    /** Export a user-selected artifact without the smaller AI tool read limit. */
    suspend fun exportRootfsArtifact(
        id: String,
        path: String,
        outputStream: OutputStream,
        scopeId: String? = null,
        expectedSizeBytes: Long? = null,
        onProgress: ((FileTransferProgress) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        if (workspace.isRemote) return@withContext exportRemoteFile(
            workspace = workspace,
            remoteTargetPath = remotePath(workspace, path),
            outputStream = outputStream,
            expectedSizeBytes = expectedSizeBytes,
            onProgress = onProgress,
        )
        val scope = WorkspaceScope.fromNullableId(scopeId)
        manager.ensureScope(workspace.root, scope)
        manager.exportRootfsFile(
            workspace.root,
            path,
            outputStream,
            maxBytes = Long.MAX_VALUE,
            scope = scope,
            onProgress = onProgress?.let { cb ->
                { written, total -> cb(FileTransferProgress(written, total, RemoteTransferChannel.LOCAL)) }
            },
        )
    }

    /** Writes a Rootfs guest path without invoking a shell or following symbolic links. */
    suspend fun writeRootfsText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean,
        scopeId: String? = null,
        expectedTarget: WorkspaceToolTargetSnapshot? = null,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        validateLoadedWorkspace(expectedTarget, workspace)
        validateWorkspaceToolTarget(expectedTarget, id)
        if (workspace.isRemote) return@withContext withRemoteWorkspace(workspace, expectedTarget) {
            it.writeText(remotePath(workspace, path), text, overwrite).copy(path = path)
        }
        val scope = WorkspaceScope.fromNullableId(scopeId)
        manager.ensureScope(workspace.root, scope)
        validateWorkspaceToolTarget(expectedTarget, id)
        manager.writeRootfsText(workspace.root, path, text, overwrite, scope = scope)
    }

    suspend fun deleteFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        recursive: Boolean,
        scopeId: String? = null,
    ): Boolean {
        val deleted = withContext(Dispatchers.IO) {
            val workspace = dao.getById(id) ?: return@withContext false
            if (workspace.isRemote) {
                requireRemoteFilesArea(area)
                return@withContext withRemoteWorkspace(workspace) { it.delete(path, recursive) }
            }
            manager.deleteFile(
                workspace.root,
                path,
                recursive,
                area,
                WorkspaceScope.fromNullableId(scopeId),
            )
        }
        return deleted
    }

    suspend fun moveFile(
        id: String,
        source: String,
        target: String,
        overwrite: Boolean,
        scopeId: String? = null,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        if (workspace.isRemote) return@withContext withRemoteWorkspace(workspace) {
            it.move(source, target, overwrite)
        }
        manager.ensureWorkspace(workspace.root)
        manager.moveFile(
            workspace.root,
            source,
            target,
            overwrite,
            WorkspaceScope.fromNullableId(scopeId),
        )
    }

    suspend fun fetchUrl(
        id: String,
        url: String,
        destinationPath: String,
        scopeId: String? = null,
        expectedTarget: WorkspaceToolTargetSnapshot? = null,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        validateLoadedWorkspace(expectedTarget, workspace)
        validateWorkspaceToolTarget(expectedTarget, id)
        // An AI-approved download may spend time on the network. Revalidate the target after
        // downloading and before any workspace write; the broker caps this body at 8 MiB.
        val approvedDownload = expectedTarget?.let {
            networkBroker.fetch(url) { input -> input.readBytes() }
        }
        if (approvedDownload != null) validateWorkspaceToolTarget(expectedTarget, id)
        if (workspace.isRemote) {
            val relative = remotePath(workspace, destinationPath)
            return@withContext withRemoteWorkspace(workspace, expectedTarget) { session ->
                if (approvedDownload != null) session.importFile(relative,
                    approvedDownload.inputStream(), overwrite = false)
                else networkBroker.fetch(url) { input ->
                    session.importFile(relative, input, overwrite = false)
                }
            }
        }
        val guestPath = me.rerere.workspace.GuestPath.parse(destinationPath, "destination_path")
        require(guestPath.isWithin(WorkspaceManager.ROOTFS_WORKSPACE_PATH) &&
            guestPath != WorkspaceManager.ROOTFS_WORKSPACE_PATH
        ) { workspaceStrings.getString(R.string.workspace_error_download_path) }
        val relative = guestPath.relativeTo(WorkspaceManager.ROOTFS_WORKSPACE_PATH)
        val parent = relative.substringBeforeLast('/', "")
        val fileName = relative.substringAfterLast('/')
        val scope = WorkspaceScope.fromNullableId(scopeId)
        manager.ensureScope(workspace.root, scope)
        validateWorkspaceToolTarget(expectedTarget, id)
        val importDownloaded: (InputStream) -> WorkspaceFileEntry = { input ->
            manager.importFile(
                root = workspace.root,
                destinationPath = parent,
                fileName = fileName,
                inputStream = input,
                scope = scope,
            )
        }
        if (approvedDownload != null) importDownloaded(approvedDownload.inputStream())
        else networkBroker.fetch(url, importDownloaded)
    }

    suspend fun executeCommand(
        id: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
        scopeId: String? = null,
        expectedTarget: WorkspaceToolTargetSnapshot? = null,
    ): WorkspaceCommandResult {
        val workspace = dao.getById(id) ?: error(workspaceStrings.getString(R.string.workspace_error_workspace_not_found, id))
        validateLoadedWorkspace(expectedTarget, workspace)
        validateWorkspaceToolTarget(expectedTarget, id, requireShell = true)
        if (workspace.isRemote) return withRemoteWorkspace(workspace, expectedTarget) { session ->
            session.execute(
                command = command,
                workingDirectory = cwd,
                timeoutMillis = timeoutMillis,
                stdin = stdin?.inputStream(),
            )
        }
        // runInterruptible 让协程取消转化为线程中断，从而打断阻塞的 Process.waitFor 并杀掉进程
        return runInterruptible(Dispatchers.IO) {
            val scope = WorkspaceScope.fromNullableId(scopeId)
            manager.ensureScope(workspace.root, scope)
            // The already loaded root is the exact target represented by expectedTarget.
            manager.executeCommand(workspace.root, command, cwd, timeoutMillis, stdin, scope)
        }
    }

    suspend fun delete(id: String): Boolean {
        val workspace = dao.getById(id) ?: return false
        if (workspace.isRemote) {
            closeRemoteTerminals(id)
            remoteConnections.forget(id)
            if (workspace.isSpace) cuaSpaces?.forget(id)
        }
        dao.deleteById(id)
        if (!workspace.isRemote) withContext(Dispatchers.IO) {
            manager.deleteWorkspace(workspace.root)
        }
        cleanupAssistantReferences(id)
        return true
    }

    private suspend fun cleanupAssistantReferences(workspaceId: String) {
        settingsStore.update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.workspaceId?.toString() == workspaceId) {
                        assistant.withWorkspaceBinding(null)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    private suspend fun restoreShellState(workspace: WorkspaceEntity) {
        updateShellState(workspace.id, workspace.shellStatus)
    }

    private suspend fun updateShellState(
        workspace: WorkspaceEntity,
        shellStatus: String,
    ) = updateShellState(workspace.id, shellStatus)

    private suspend fun updateShellState(
        workspaceId: String,
        shellStatus: String,
    ) {
        dao.updateShellStatus(
            id = workspaceId,
            shellStatus = shellStatus,
            updatedAt = System.currentTimeMillis(),
        )
    }

    companion object {
        private const val TAG = "WorkspaceRepository"
        private const val MAX_PREVIEW_BYTES = 512L * 1024
        private const val AUTH_MANAGED_KEY = "MANAGED_KEY"
        /** Relay attempts wait this long for a direct address first, or this long after the relay worked last time. */
        private const val RELAY_HEAD_START_MILLIS = 2_000L
        private const val RELAY_HEAD_START_AFTER_RELAY_MILLIS = 300L
        /** Relay sessions cross the border twice; R0 measured 1.5–2.6 s to open one at evening peak. */
        private const val RELAY_OPEN_TIMEOUT_MILLIS = 15_000L
        private const val RELAY_SSH_TIMEOUT_MILLIS = 25_000
        private val SPACE_HELPER_ARG = Regex("[a-z0-9][a-z0-9-]{0,31}")
        private val SSH_FINGERPRINT_REGEX = Regex("SHA256:[A-Za-z0-9+/]{43}")
        /** The remote files' own default import limit. */
        const val REMOTE_IMPORT_MAX_BYTES = 32L * 1024 * 1024
        internal const val RELAY_MEDIA_FILE_THRESHOLD_BYTES = 1024L * 1024L
        internal const val P2P_EXPORT_WAIT_THRESHOLD_BYTES = 256L * 1024L
    }
}

internal fun relayMediaFasterThanControl(policy: RelayPolicy): Boolean {
    if (!policy.media.allowed) return false
    val controlKbps = policy.control.kbps
    val mediaKbps = policy.media.kbps
    if (controlKbps <= 0) return false
    return mediaKbps <= 0 || mediaKbps > controlKbps
}

internal fun shouldBorrowRelayMedia(policy: RelayPolicy, fileSizeBytes: Long): Boolean =
    fileSizeBytes >= WorkspaceRepository.RELAY_MEDIA_FILE_THRESHOLD_BYTES && relayMediaFasterThanControl(policy)

private class CountingWriteTracker(private val delegate: OutputStream) : OutputStream() {
    @Volatile var bytesWritten: Long = 0L
        private set

    override fun write(b: Int) {
        delegate.write(b)
        bytesWritten += 1
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        delegate.write(b, off, len)
        bytesWritten += len
    }

    override fun flush() = delegate.flush()

    // Never close the caller's stream; if media fails before writing, control reuses it.
    override fun close() = delegate.flush()
}
