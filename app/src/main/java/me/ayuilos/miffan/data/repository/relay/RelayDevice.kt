package me.ayuilos.miffan.data.repository.relay

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import me.rerere.workspace.relay.RelayDeviceSigner
import kotlinx.coroutines.flow.update
import me.rerere.workspace.relay.RelayIds

/**
 * This phone's relay device key (relay/PROTOCOL.md §2): a P-256 key generated inside Android
 * Keystore, never exportable. Connectors allow a phone by the key's [RelayIds.deviceId].
 */
class RelayDeviceKeyStore {
    @Volatile private var cachedSigner: KeystoreRelaySigner? = null

    /** The key never changes once made, so Android Keystore is opened once, not on every connection. */
    fun signer(): RelayDeviceSigner = cachedSigner ?: synchronized(this) {
        cachedSigner ?: loadSigner().also { cachedSigner = it }
    }

    private fun loadSigner(): KeystoreRelaySigner {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(ALIAS)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).apply {
                initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build())
            }.generateKeyPair()
        }
        val publicKey = keyStore.getCertificate(ALIAS).publicKey.encoded
        val privateKey = keyStore.getKey(ALIAS, null) as PrivateKey
        return KeystoreRelaySigner(publicKey, privateKey)
    }

    private inner class KeystoreRelaySigner(
        override val publicKeySpki: ByteArray,
        private val privateKey: PrivateKey,
    ) : RelayDeviceSigner {
        fun signDirect(data: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").apply { initSign(privateKey); update(data) }.sign()

        override fun sign(data: ByteArray): ByteArray = try {
            signDirect(data)
        } catch (_: Exception) {
            val fresh = synchronized(this@RelayDeviceKeyStore) {
                cachedSigner = null
                loadSigner().also { cachedSigner = it }
            }
            fresh.signDirect(data)
        }
    }

    fun deviceId(): String = RelayIds.deviceId(signer().publicKeySpki)

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "miffan.relay-device.v1"
    }
}

/** Names the current network, so relay entry choices are measured again after a network change. */
class RelayNetworkKey(private val context: Context) {
    fun current(): String {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val network = manager.activeNetwork ?: return "none"
        val caps = manager.getNetworkCapabilities(network)
        val kind = when {
            caps == null -> "unknown"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
            else -> "other"
        }
        return "$kind:${network.networkHandle}"
    }

    /** Calls [onChange] whenever the phone's default network changes (Wi-Fi ↔ mobile data, another Wi-Fi). */
    fun watch(onChange: () -> Unit) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        var last: String? = null
        runCatching {
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) = check()
                override fun onLost(network: android.net.Network) = check()
                override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) = check()
                private fun check() {
                    val now = current()
                    val previous = last
                    last = now
                    if (previous != null && previous != now) onChange()
                }
            })
        }
    }
}

/** Public identity of this phone for relay pairing (`relay/PROTOCOL.md` §2). */
data class RelayPhoneIdentity(
    val devicePublicKeyB64u: String,
    val deviceId: String,
    val deviceName: String,
)

internal fun currentDeviceName(): String =
    listOf(Build.MANUFACTURER, Build.MODEL).filter { !it.isNullOrBlank() }.joinToString(" ")
        .filter { !it.isISOControl() }.take(64).ifBlank { "Phone" }

/** What the app needs to reach computers through relays. */
class RelayAccess(
    val client: me.rerere.workspace.relay.RelayClient,
    val deviceKeys: RelayDeviceKeyStore,
    val network: RelayNetworkKey,
) {
    fun phoneIdentity(): RelayPhoneIdentity {
        val spki = deviceKeys.signer().publicKeySpki
        return RelayPhoneIdentity(
            devicePublicKeyB64u = Base64.getUrlEncoder().withoutPadding().encodeToString(spki),
            deviceId = RelayIds.deviceId(spki),
            deviceName = currentDeviceName(),
        )
    }
    private val _lastReady = kotlinx.coroutines.flow.MutableStateFlow<Map<String, me.rerere.workspace.relay.RelayReady>>(emptyMap())

    /** The relay's last `ready` per computer (by host id): its policy and the computer's usage then. */
    val lastReady: kotlinx.coroutines.flow.StateFlow<Map<String, me.rerere.workspace.relay.RelayReady>> = _lastReady

    fun record(hostId: String, ready: me.rerere.workspace.relay.RelayReady) {
        _lastReady.value = _lastReady.value + (hostId to ready)
        // A new session on the same channel supersedes how the last one ended.
        _lastClose.update { closes -> if (closes[hostId]?.channel?.wire == ready.ch) closes - hostId else closes }
    }

    private val _lastClose = kotlinx.coroutines.flow.MutableStateFlow<Map<String, RelaySessionClose>>(emptyMap())

    /**
     * Per computer (by host id), how its last relay session ended when the relay closed it after it
     * had opened: `idle`, `quota_exhausted`, `rate_limited`, `relay_busy`, `peer_closed`, or
     * `unreachable` when the relay stopped answering. Cleared when a new session on that channel opens.
     */
    val lastClose: kotlinx.coroutines.flow.StateFlow<Map<String, RelaySessionClose>> = _lastClose

    fun recordClose(hostId: String, closed: me.rerere.workspace.relay.RelaySessionClosedException) {
        _lastClose.update { it + (hostId to RelaySessionClose(closed.reason, closed.channel, System.currentTimeMillis())) }
    }
}

/** How a relay session ended; see [RelayAccess.lastClose]. [reason] is a PROTOCOL §9 code. */
data class RelaySessionClose(
    val reason: String,
    val channel: me.rerere.workspace.relay.RelayChannel,
    val atMillis: Long,
)

/**
 * The relay's reason when this error came from a relay session the relay closed: from the cause
 * chain or a suppressed [me.rerere.workspace.relay.RelaySessionClosedException]. Null otherwise.
 */
fun Throwable.relaySessionClose(): me.rerere.workspace.relay.RelaySessionClosedException? =
    generateSequence(this) { it.cause }.take(16).flatMap { sequenceOf(it) + it.suppressed.asSequence() }
        .filterIsInstance<me.rerere.workspace.relay.RelaySessionClosedException>().firstOrNull()

/** Live UDP datagram streaming support over a relay (`ch=media-dgram`). */
enum class RelayDgramStatus { AVAILABLE, CONNECTOR_OUTDATED, UDP_BLOCKED, UNSUPPORTED }

/** One forced trip through a relay: how long the session took to open and one command took to answer. */
data class RelayProbe(
    val openMillis: Long,
    val commandMillis: Long,
    val policy: me.rerere.workspace.relay.RelayPolicy,
    val usage: me.rerere.workspace.relay.RelayUsage,
    /** Phone ↔ relay round trip (median of three pings), when measured. */
    val relayPingMillis: Long? = null,
    /** Of [openMillis], the relay session alone (WebSocket, `ready`, the connector's check of this phone). */
    val relayOpenMillis: Long? = null,
    /** A second command on the same session, with its file channel already open. */
    val warmCommandMillis: Long? = null,
    val capabilities: me.rerere.workspace.relay.RelayCapabilities? = null,
    val dgramStatus: RelayDgramStatus = RelayDgramStatus.UNSUPPORTED,
)
