package me.ayuilos.miffan.data.repository

import android.util.Log
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.ayuilos.miffan.data.db.entity.RemoteHostAddress
import me.ayuilos.miffan.data.db.entity.RemoteHostRelay
import me.rerere.workspace.relay.P2pNegotiationResult
import me.rerere.workspace.relay.RelayClient
import me.rerere.workspace.relay.RelayDeviceSigner
import me.rerere.workspace.relay.RelayException
import me.rerere.workspace.relay.RelayP2pQuicTunnel
import me.rerere.workspace.relay.RelayReady

/**
 * Host-level pool of NAT-punched P2P QUIC tunnels and dynamically discovered direct SSH addresses
 * negotiated via `ch=p2p` (PROTOCOL §5.7). Scoped per `(hostId, networkKey)` and cleared immediately
 * on network transitions.
 */
internal class RemoteHostP2pPool(
    private val client: RelayClient,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    data class LiveP2pTunnel(
        val tunnel: RelayP2pQuicTunnel,
        val ready: RelayReady,
    )

    private class HostEntry(
        var networkKey: String,
        var live: LiveP2pTunnel? = null,
        var discoveredSsh: List<RemoteHostAddress> = emptyList(),
        var discoveredAtMillis: Long = 0L,
        var failedAtMillis: Long = 0L,
        var failureBackoffMillis: Long = FAILURE_BACKOFF_MILLIS,
        var inFlight: Deferred<P2pNegotiationResult?>? = null,
        var inFlightCancel: (() -> Unit)? = null,
    )

    private val lock = Any()
    private val entries = HashMap<String, HostEntry>()

    fun liveEntry(hostId: String, networkKey: String): LiveP2pTunnel? {
        var stale: RelayP2pQuicTunnel? = null
        val live = synchronized(lock) {
            val entry = entries[hostId] ?: return null
            if (entry.networkKey != networkKey) {
                stale = entry.live?.tunnel
                entry.live = null
                return null
            }
            val current = entry.live ?: return null
            if (!current.tunnel.isAlive) {
                stale = current.tunnel
                entry.live = null
                return null
            }
            current
        }
        stale?.let { tunnel -> scope.launch { runCatching { tunnel.retire() } } }
        return live
    }

    fun evict(hostId: String, tunnel: RelayP2pQuicTunnel) {
        synchronized(lock) {
            val entry = entries[hostId] ?: return
            if (entry.live?.tunnel === tunnel) {
                entry.live = null
            }
        }
        scope.launch { runCatching { tunnel.close() } }
    }

    fun discoveredAddresses(hostId: String, networkKey: String): List<RemoteHostAddress> {
        val now = nowMillis()
        synchronized(lock) {
            val entry = entries[hostId] ?: return emptyList()
            if (entry.networkKey != networkKey) return emptyList()
            if (entry.discoveredSsh.isEmpty() || now - entry.discoveredAtMillis > DISCOVERED_SSH_TTL_MILLIS) {
                entry.discoveredSsh = emptyList()
                return emptyList()
            }
            return entry.discoveredSsh
        }
    }

    /**
     * Triggers a deduplicated background `ch=p2p` negotiation for [hostId] on [networkKey].
     * Invokes [onUpgraded] when either a P2P QUIC tunnel or a direct SSH address is discovered.
     */
    fun scheduleUpgrade(
        hostId: String,
        relay: RemoteHostRelay,
        signerProvider: () -> RelayDeviceSigner,
        networkKey: String,
        onUpgraded: () -> Unit,
    ) {
        val now = nowMillis()
        var staleToRetire: RelayP2pQuicTunnel? = null
        var cancelPrev: (() -> Unit)? = null
        var jobToStart: Deferred<P2pNegotiationResult?>? = null
        synchronized(lock) {
            val existing = entries[hostId]
            val entry = if (existing == null || existing.networkKey != networkKey) {
                staleToRetire = existing?.live?.tunnel
                existing?.inFlight?.cancel()
                cancelPrev = existing?.inFlightCancel
                HostEntry(networkKey).also { entries[hostId] = it }
            } else {
                existing
            }
            if (entry.live?.tunnel?.isAlive == true) return
            if (entry.inFlight?.isActive == true) return
            if (entry.failedAtMillis > 0L && now - entry.failedAtMillis < entry.failureBackoffMillis) return

            val selfRef = AtomicReference<Deferred<P2pNegotiationResult?>?>(null)
            val job = scope.async(start = CoroutineStart.LAZY) {
                runNegotiation(hostId, relay, signerProvider, networkKey, selfRef, onUpgraded)
            }
            selfRef.set(job)
            entry.inFlight = job
            entry.inFlightCancel = null
            jobToStart = job
        }
        cancelPrev?.let { cancel -> scope.launch { runCatching { cancel() } } }
        staleToRetire?.let { tunnel -> scope.launch { runCatching { tunnel.retire() } } }
        jobToStart?.start()
    }

    /**
     * Returns an already-live P2P QUIC tunnel for [hostId], or waits up to [waitMillis] for an
     * already-in-flight background negotiation to complete.
     */
    suspend fun awaitOrLive(hostId: String, networkKey: String, waitMillis: Long = 400L): LiveP2pTunnel? {
        liveEntry(hostId, networkKey)?.let { return it }
        val job = synchronized(lock) {
            val entry = entries[hostId] ?: return null
            if (entry.networkKey != networkKey) return null
            entry.inFlight?.takeIf { it.isActive }
        } ?: return null
        withTimeoutOrNull(waitMillis) {
            runCatching { job.await() }
        }
        return liveEntry(hostId, networkKey)
    }

    fun onNetworkChanged() {
        val toRetire = ArrayList<RelayP2pQuicTunnel>()
        val toCancel = ArrayList<Deferred<*>>()
        val cancelActions = ArrayList<() -> Unit>()
        synchronized(lock) {
            for (entry in entries.values) {
                entry.live?.tunnel?.let { toRetire += it }
                entry.inFlight?.let { toCancel += it }
                entry.inFlightCancel?.let { cancelActions += it }
            }
            entries.clear()
        }
        toCancel.forEach { it.cancel() }
        // Never block ConnectivityThread with nativeDestroy/reactorThread.join; soft-retire off-thread.
        if (toRetire.isNotEmpty() || cancelActions.isNotEmpty()) {
            scope.launch {
                cancelActions.forEach { runCatching { it() } }
                toRetire.forEach { runCatching { it.retire() } }
            }
        }
    }

    private fun runNegotiation(
        hostId: String,
        relay: RemoteHostRelay,
        signerProvider: () -> RelayDeviceSigner,
        networkKey: String,
        selfRef: AtomicReference<Deferred<P2pNegotiationResult?>?>,
        onUpgraded: () -> Unit,
    ): P2pNegotiationResult? {
        val selfJob = selfRef.get()
        var result: P2pNegotiationResult? = null
        try {
            val signer = signerProvider()
            result = client.openP2pTunnel(
                endpoint = relay.endpoint,
                hostId = relay.hostId,
                signer = signer,
                networkKey = networkKey,
                timeoutMillis = NEGOTIATION_TIMEOUT_MILLIS,
                onCancelRegister = { cancelFn ->
                    var cancelNow = false
                    synchronized(lock) {
                        val entry = entries[hostId]
                        if (entry != null && entry.inFlight === selfJob) {
                            entry.inFlightCancel = cancelFn
                        } else if (cancelFn != null) {
                            cancelNow = true
                        }
                    }
                    if (cancelNow) {
                        runCatching { cancelFn?.invoke() }
                    }
                },
            )
            val now = nowMillis()
            val sshAddrs = result.discoveredSsh.map { RemoteHostAddress(it.host, it.port) }
            val tunnel = result.tunnel
            var accepted = false
            var replaced: RelayP2pQuicTunnel? = null
            synchronized(lock) {
                val entry = entries[hostId]
                if (entry != null && entry.networkKey == networkKey && entry.inFlight === selfJob) {
                    if (sshAddrs.isNotEmpty()) {
                        entry.discoveredSsh = sshAddrs
                        entry.discoveredAtMillis = now
                    }
                    if (tunnel != null && tunnel.isAlive) {
                        replaced = entry.live?.tunnel
                        entry.live = LiveP2pTunnel(tunnel, result.ready)
                        entry.failedAtMillis = 0L
                        entry.failureBackoffMillis = FAILURE_BACKOFF_MILLIS
                        accepted = true
                    } else {
                        entry.failedAtMillis = now
                        entry.failureBackoffMillis = FAILURE_BACKOFF_MILLIS
                    }
                }
            }
            replaced?.let { runCatching { it.retire() } }
            if (tunnel != null && !accepted) {
                runCatching { tunnel.close() }
            } else if (tunnel != null) {
                tunnel.addCloseListener { evict(hostId, it) }
                Log.i(TAG, "P2P QUIC tunnel ready for host=$hostId peer=${tunnel.peerAddress} rtt=${tunnel.rttMillis}ms")
            }
            if (accepted || sshAddrs.isNotEmpty()) {
                runCatching { onUpgraded() }
            }
            return result
        } catch (cancelled: CancellationException) {
            result?.tunnel?.let { runCatching { it.close() } }
            throw cancelled
        } catch (error: Throwable) {
            result?.tunnel?.let { runCatching { it.close() } }
            val now = nowMillis()
            val isUnsupported = generateSequence(error) { it.cause }.take(8)
                .any { it is RelayException && it.reason == "p2p_unsupported" }
            val backoff = if (isUnsupported) UNSUPPORTED_BACKOFF_MILLIS else FAILURE_BACKOFF_MILLIS
            synchronized(lock) {
                val entry = entries[hostId]
                if (entry != null && entry.networkKey == networkKey && entry.inFlight === selfJob) {
                    entry.failedAtMillis = now
                    entry.failureBackoffMillis = backoff
                }
            }
            Log.d(TAG, "Background ch=p2p upgrade skipped/failed for host=$hostId: ${error.message}")
            return null
        } finally {
            synchronized(lock) {
                val entry = entries[hostId]
                if (entry != null && entry.inFlight === selfJob) {
                    entry.inFlight = null
                    entry.inFlightCancel = null
                }
            }
        }
    }

    companion object {
        private const val TAG = "RemoteHostP2pPool"
        private const val NEGOTIATION_TIMEOUT_MILLIS = 15_000L
        private const val FAILURE_BACKOFF_MILLIS = 30_000L
        private const val UNSUPPORTED_BACKOFF_MILLIS = 30 * 60 * 1000L
        private const val DISCOVERED_SSH_TTL_MILLIS = 15 * 60 * 1000L
    }
}
