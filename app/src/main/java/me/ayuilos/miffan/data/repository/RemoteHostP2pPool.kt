package me.ayuilos.miffan.data.repository

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import me.ayuilos.miffan.data.db.entity.RemoteHostAddress
import me.ayuilos.miffan.data.db.entity.RemoteHostRelay
import me.rerere.workspace.relay.P2pNegotiationResult
import me.rerere.workspace.relay.RelayClient
import me.rerere.workspace.relay.RelayDeviceSigner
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
        var inFlight: Deferred<P2pNegotiationResult?>? = null,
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
        stale?.let { runCatching { it.close() } }
        return live
    }

    fun evict(hostId: String, tunnel: RelayP2pQuicTunnel) {
        synchronized(lock) {
            val entry = entries[hostId] ?: return
            if (entry.live?.tunnel === tunnel) {
                entry.live = null
            }
        }
        runCatching { tunnel.close() }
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
        var staleToClose: RelayP2pQuicTunnel? = null
        synchronized(lock) {
            val existing = entries[hostId]
            val entry = if (existing == null || existing.networkKey != networkKey) {
                staleToClose = existing?.live?.tunnel
                existing?.inFlight?.cancel()
                HostEntry(networkKey).also { entries[hostId] = it }
            } else {
                existing
            }
            if (entry.live?.tunnel?.isAlive == true) return
            if (entry.inFlight?.isActive == true) return
            if (entry.failedAtMillis > 0L && now - entry.failedAtMillis < FAILURE_BACKOFF_MILLIS) return

            val job = scope.async {
                runNegotiation(hostId, relay, signerProvider, networkKey, onUpgraded)
            }
            entry.inFlight = job
        }
        staleToClose?.let { runCatching { it.close() } }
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
        val toClose = ArrayList<RelayP2pQuicTunnel>()
        val toCancel = ArrayList<Deferred<*>>()
        synchronized(lock) {
            for (entry in entries.values) {
                entry.live?.tunnel?.let { toClose += it }
                entry.inFlight?.let { toCancel += it }
            }
            entries.clear()
        }
        toCancel.forEach { it.cancel() }
        toClose.forEach { runCatching { it.close() } }
    }

    private fun runNegotiation(
        hostId: String,
        relay: RemoteHostRelay,
        signerProvider: () -> RelayDeviceSigner,
        networkKey: String,
        onUpgraded: () -> Unit,
    ): P2pNegotiationResult? {
        var result: P2pNegotiationResult? = null
        try {
            val signer = signerProvider()
            result = client.openP2pTunnel(
                endpoint = relay.endpoint,
                hostId = relay.hostId,
                signer = signer,
                networkKey = networkKey,
                timeoutMillis = NEGOTIATION_TIMEOUT_MILLIS,
            )
            val now = nowMillis()
            val sshAddrs = result.discoveredSsh.map { RemoteHostAddress(it.host, it.port) }
            val tunnel = result.tunnel
            var accepted = false
            var replaced: RelayP2pQuicTunnel? = null
            synchronized(lock) {
                val entry = entries[hostId]
                if (entry != null && entry.networkKey == networkKey) {
                    if (sshAddrs.isNotEmpty()) {
                        entry.discoveredSsh = sshAddrs
                        entry.discoveredAtMillis = now
                    }
                    if (tunnel != null && tunnel.isAlive) {
                        replaced = entry.live?.tunnel
                        entry.live = LiveP2pTunnel(tunnel, result.ready)
                        entry.failedAtMillis = 0L
                        accepted = true
                    } else {
                        entry.failedAtMillis = now
                    }
                }
            }
            replaced?.let { runCatching { it.close() } }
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
            synchronized(lock) {
                val entry = entries[hostId]
                if (entry != null && entry.networkKey == networkKey) {
                    entry.failedAtMillis = now
                }
            }
            Log.d(TAG, "Background ch=p2p upgrade skipped/failed for host=$hostId: ${error.message}")
            return null
        } finally {
            synchronized(lock) {
                val entry = entries[hostId]
                if (entry != null && entry.networkKey == networkKey) {
                    entry.inFlight = null
                }
            }
        }
    }

    companion object {
        private const val TAG = "RemoteHostP2pPool"
        private const val NEGOTIATION_TIMEOUT_MILLIS = 15_000L
        private const val FAILURE_BACKOFF_MILLIS = 30_000L
        private const val DISCOVERED_SSH_TTL_MILLIS = 15 * 60 * 1000L
    }
}
