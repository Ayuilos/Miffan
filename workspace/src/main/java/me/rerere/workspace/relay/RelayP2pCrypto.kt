package me.rerere.workspace.relay

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.math.ec.rfc7748.X25519

@Serializable
internal data class RelayP2pCandidate(
    val ip: String,
    val port: Int,
    val kind: String,
)

@Serializable
internal data class RelayP2pSignal(
    val t: String = "p2p",
    val cands: List<RelayP2pCandidate> = emptyList(),
    val sshPort: Int? = null,
    val mac: String = "",
)

internal class RelayP2pKeys(
    val c2hToken: ByteArray,
    val h2cToken: ByteArray,
    val punchMacKey: ByteArray,
    val sessionTag: ByteArray,
)

/**
 * End-to-end authenticated P2P key agreement, candidate MAC signing, and 53-byte UDP punch packet
 * codec (PROTOCOL §5.6). Uses BouncyCastle lightweight primitives directly for full Android API 24+
 * and JVM compatibility.
 */
internal object RelayP2pCrypto {
    private const val P2P_HOST_SIG_PREFIX = "miffan-relay/v1 p2p-host\n"
    private const val P2P_CLIENT_SIG_PREFIX = "miffan-relay/v1 p2p-client\n"
    private const val P2P_HKDF_INFO = "miffan-p2p/v1"
    private const val P2P_CANDS_MAC_PREFIX = "miffan-p2p/v1 cands\n"

    val PUNCH_MAGIC = byteArrayOf(0x10, 'M'.code.toByte(), 'F'.code.toByte(), 'P'.code.toByte())
    const val PUNCH_PACKET_SIZE = 53
    const val PUNCH_PING: Byte = 0x01
    const val PUNCH_PONG: Byte = 0x02
    const val DIR_CLIENT: Byte = 'C'.code.toByte()
    const val DIR_HOST: Byte = 'H'.code.toByte()

    private val secureRandom = SecureRandom()

    fun generateX25519KeyPair(): Pair<ByteArray, ByteArray> {
        val priv = ByteArray(X25519.SCALAR_SIZE)
        val pub = ByteArray(X25519.POINT_SIZE)
        X25519.generatePrivateKey(secureRandom, priv)
        X25519.generatePublicKey(priv, 0, pub, 0)
        return priv to pub
    }

    /**
     * Verifies `hostId(hostPub) == expectedHostId` and the Ed25519 `hostSig` binding `hostEphPub`.
     * Returns the 32-byte `hostEphPub` on success, or null on any validation failure.
     */
    fun verifyHostChallenge(
        expectedHostId: String,
        sid: String,
        channel: String,
        nonce: String,
        hostPubB64: String,
        hostEphPubB64: String,
        hostSigB64: String,
    ): ByteArray? {
        val hostPub = decodeB64u(hostPubB64) ?: return null
        val hostEphPub = decodeB64u(hostEphPubB64) ?: return null
        val hostSig = decodeB64u(hostSigB64) ?: return null
        if (hostPub.size != 32 || hostEphPub.size != 32 || hostSig.size != 64) return null
        if (RelayIds.hostId(hostPub) != expectedHostId) return null

        val transcript = "$P2P_HOST_SIG_PREFIX$expectedHostId\n$sid\n$channel\n$nonce\n$hostEphPubB64"
            .toByteArray(Charsets.UTF_8)
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(hostPub, 0))
        verifier.update(transcript, 0, transcript.size)
        return if (verifier.verifySignature(hostSig)) hostEphPub else null
    }

    /**
     * Verifies `ch=p2p` host challenge binding both `hostEphPub` and `hostCert` (SHA-256) (PROTOCOL §5.7).
     * Returns `(hostEphPub, hostCertSha256)` on success, or null on any validation failure.
     */
    fun verifyHostChallengeWithCert(
        expectedHostId: String,
        sid: String,
        channel: String,
        nonce: String,
        hostPubB64: String,
        hostEphPubB64: String,
        hostCertB64: String,
        hostSigB64: String,
    ): Pair<ByteArray, ByteArray>? {
        val hostPub = decodeB64u(hostPubB64) ?: return null
        val hostEphPub = decodeB64u(hostEphPubB64) ?: return null
        val hostCert = decodeB64u(hostCertB64) ?: return null
        val hostSig = decodeB64u(hostSigB64) ?: return null
        if (hostPub.size != 32 || hostEphPub.size != 32 || hostCert.size != 32 || hostSig.size != 64) return null
        if (RelayIds.hostId(hostPub) != expectedHostId) return null

        val transcript = "$P2P_HOST_SIG_PREFIX$expectedHostId\n$sid\n$channel\n$nonce\n$hostEphPubB64\n$hostCertB64"
            .toByteArray(Charsets.UTF_8)
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(hostPub, 0))
        verifier.update(transcript, 0, transcript.size)
        return if (verifier.verifySignature(hostSig)) hostEphPub to hostCert else null
    }

    fun clientTranscript(
        hostId: String,
        sid: String,
        channel: String,
        nonce: String,
        hostEphPubB64: String,
        clientEphPubB64: String,
    ): ByteArray = "$P2P_CLIENT_SIG_PREFIX$hostId\n$sid\n$channel\n$nonce\n$hostEphPubB64\n$clientEphPubB64"
        .toByteArray(Charsets.UTF_8)

    fun clientTranscriptWithCerts(
        hostId: String,
        sid: String,
        channel: String,
        nonce: String,
        hostEphPubB64: String,
        clientEphPubB64: String,
        hostCertB64: String,
        clientCertB64: String,
    ): ByteArray = "$P2P_CLIENT_SIG_PREFIX$hostId\n$sid\n$channel\n$nonce\n$hostEphPubB64\n$clientEphPubB64\n$hostCertB64\n$clientCertB64"
        .toByteArray(Charsets.UTF_8)

    fun deriveKeys(
        clientEphPriv: ByteArray,
        hostEphPub: ByteArray,
        hostId: String,
        sid: String,
        channel: String,
        nonce: String,
    ): RelayP2pKeys? {
        if (clientEphPriv.size != X25519.SCALAR_SIZE || hostEphPub.size != X25519.POINT_SIZE) return null
        val shared = ByteArray(X25519.POINT_SIZE)
        X25519.calculateAgreement(clientEphPriv, 0, hostEphPub, 0, shared, 0)
        return deriveKeysFromSharedSecret(shared, hostId, sid, channel, nonce)
    }

    internal fun deriveKeysFromSharedSecret(
        sharedSecret: ByteArray,
        hostId: String,
        sid: String,
        channel: String,
        nonce: String,
    ): RelayP2pKeys? {
        if (sharedSecret.size != 32) return null
        var acc = 0
        for (b in sharedSecret) acc = acc or (b.toInt() and 0xff)
        if (acc == 0) return null

        val salt = MessageDigest.getInstance("SHA-256")
            .digest("$hostId\n$sid\n$channel\n$nonce".toByteArray(Charsets.UTF_8))
        val prk = hmacSha256(salt, sharedSecret)
        val info = P2P_HKDF_INFO.toByteArray(Charsets.UTF_8)
        val t1 = hmacSha256(prk, info + byteArrayOf(0x01))
        val t2 = hmacSha256(prk, t1 + info + byteArrayOf(0x02))

        val c2hToken = t1.copyOfRange(0, 16)
        val h2cToken = t1.copyOfRange(16, 32)
        val punchMacKey = t2.copyOfRange(0, 32)
        val tagDigest = MessageDigest.getInstance("SHA-256").apply {
            update(punchMacKey)
            update("tag".toByteArray(Charsets.UTF_8))
        }.digest()
        val sessionTag = tagDigest.copyOfRange(0, 8)
        return RelayP2pKeys(c2hToken, h2cToken, punchMacKey, sessionTag)
    }

    fun signCandidates(keys: RelayP2pKeys, role: String, cands: List<RelayP2pCandidate>, sshPort: Int? = null): String {
        val canonical = cands.joinToString("\n") { "${it.kind}|${it.ip}|${it.port}" }
        val suffix = if (sshPort != null && sshPort in 1..65535) "\nssh:$sshPort" else ""
        val payload = "$P2P_CANDS_MAC_PREFIX$role\n$canonical$suffix".toByteArray(Charsets.UTF_8)
        return RelayIds.b64u(hmacSha256(keys.punchMacKey, payload))
    }

    fun verifyCandidates(
        keys: RelayP2pKeys,
        role: String,
        cands: List<RelayP2pCandidate>,
        macB64: String,
        sshPort: Int? = null,
    ): Boolean {
        if (sshPort != null && (sshPort < 0 || sshPort > 65535)) return false
        val got = decodeB64u(macB64) ?: return false
        if (got.size != 32) return false
        val canonical = cands.joinToString("\n") { "${it.kind}|${it.ip}|${it.port}" }
        val suffix = if (sshPort != null && sshPort > 0) "\nssh:$sshPort" else ""
        val payload = "$P2P_CANDS_MAC_PREFIX$role\n$canonical$suffix".toByteArray(Charsets.UTF_8)
        val expected = hmacSha256(keys.punchMacKey, payload)
        return MessageDigest.isEqual(got, expected)
    }

    fun isPunchMagic(packet: ByteArray, length: Int): Boolean =
        length == PUNCH_PACKET_SIZE &&
            packet[0] == PUNCH_MAGIC[0] &&
            packet[1] == PUNCH_MAGIC[1] &&
            packet[2] == PUNCH_MAGIC[2] &&
            packet[3] == PUNCH_MAGIC[3]

    fun encodePunchPacket(keys: RelayP2pKeys, kind: Byte, dirByte: Byte, nonce: ByteArray): ByteArray {
        require(nonce.size == 8) { "Punch nonce must be 8 bytes" }
        val pkt = ByteArray(PUNCH_PACKET_SIZE)
        System.arraycopy(PUNCH_MAGIC, 0, pkt, 0, 4)
        pkt[4] = kind
        System.arraycopy(keys.sessionTag, 0, pkt, 5, 8)
        System.arraycopy(nonce, 0, pkt, 13, 8)
        val mac = hmacSha256(keys.punchMacKey, pkt, 0, 21, dirByte)
        System.arraycopy(mac, 0, pkt, 21, 32)
        return pkt
    }

    data class DecodedPunch(val kind: Byte, val nonce: ByteArray)

    fun decodePunchPacket(
        keys: RelayP2pKeys,
        expectedDirByte: Byte,
        packet: ByteArray,
        length: Int,
    ): DecodedPunch? {
        if (!isPunchMagic(packet, length)) return null
        val kind = packet[4]
        if (kind != PUNCH_PING && kind != PUNCH_PONG) return null
        for (i in 0 until 8) {
            if (packet[5 + i] != keys.sessionTag[i]) return null
        }
        val expected = hmacSha256(keys.punchMacKey, packet, 0, 21, expectedDirByte)
        val got = packet.copyOfRange(21, 53)
        if (!MessageDigest.isEqual(got, expected)) return null
        return DecodedPunch(kind, packet.copyOfRange(13, 21))
    }

    private fun decodeB64u(raw: String): ByteArray? =
        if (raw.isEmpty()) null else runCatching { Base64.getUrlDecoder().decode(raw) }.getOrNull()

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray, off: Int, len: Int, trailingByte: Byte): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(data, off, len)
        mac.update(trailingByte)
        return mac.doFinal()
    }
}
