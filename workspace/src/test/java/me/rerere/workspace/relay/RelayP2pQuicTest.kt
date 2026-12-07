package me.rerere.workspace.relay

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class RelayP2pQuicTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private val signer = TestQuicSigner()

    @Before fun start() = server.start()

    @After fun stop() {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        server.close()
    }

    @Test fun certPinningTranscriptsAndSshPortMac() {
        val hostPriv = Ed25519PrivateKeyParameters(SecureRandom())
        val hostPub = hostPriv.generatePublicKey().encoded
        val hostId = RelayIds.hostId(hostPub)
        val sid = "0123456789abcdef0123456789abcdef"
        val nonce = "fixed-nonce-for-p2p-quic-test"
        val (_, hostEphPub) = RelayP2pCrypto.generateX25519KeyPair()
        val hostCert = ByteArray(32) { (it + 7).toByte() }
        val hostEphB64 = RelayIds.b64u(hostEphPub)
        val hostCertB64 = RelayIds.b64u(hostCert)
        val sig = signEd25519(
            hostPriv,
            "miffan-relay/v1 p2p-host\n$hostId\n$sid\np2p\n$nonce\n$hostEphB64\n$hostCertB64",
        )

        val verified = RelayP2pCrypto.verifyHostChallengeWithCert(
            expectedHostId = hostId,
            sid = sid,
            channel = "p2p",
            nonce = nonce,
            hostPubB64 = RelayIds.b64u(hostPub),
            hostEphPubB64 = hostEphB64,
            hostCertB64 = hostCertB64,
            hostSigB64 = RelayIds.b64u(sig),
        )
        assertNotNull(verified)
        assertArrayEquals(hostEphPub, verified!!.first)
        assertArrayEquals(hostCert, verified.second)

        // Tampered hostCert must be rejected.
        val badCert = hostCert.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertNull(
            RelayP2pCrypto.verifyHostChallengeWithCert(
                expectedHostId = hostId,
                sid = sid,
                channel = "p2p",
                nonce = nonce,
                hostPubB64 = RelayIds.b64u(hostPub),
                hostEphPubB64 = hostEphB64,
                hostCertB64 = RelayIds.b64u(badCert),
                hostSigB64 = RelayIds.b64u(sig),
            ),
        )

        // Signed sshPort MAC verification and tamper rejection.
        val shared = ByteArray(32) { it.toByte() }
        val keys = RelayP2pCrypto.deriveKeysFromSharedSecret(shared, hostId, sid, "p2p", nonce)!!
        val cands = listOf(
            RelayP2pCandidate("192.168.1.42", 54321, "host"),
            RelayP2pCandidate("203.0.113.5", 41002, "srflx"),
        )
        val mac = RelayP2pCrypto.signCandidates(keys, "h", cands, sshPort = 2222)
        assertTrue(RelayP2pCrypto.verifyCandidates(keys, "h", cands, mac, sshPort = 2222))
        assertFalse(RelayP2pCrypto.verifyCandidates(keys, "h", cands, mac, sshPort = 22))
        assertFalse(RelayP2pCrypto.verifyCandidates(keys, "h", cands, mac, sshPort = null))
    }

    @Test fun openP2pTunnelBunUdpModeMultiplexesStreamsAndClosesSignalingWs() {
        verifyEndToEndP2pNegotiation(withUdpReflex = true, tamperHostCert = false)
    }

    @Test fun openP2pTunnelWorkersSignalModeDiscoversDirectSshAndConnectsQuic() {
        verifyEndToEndP2pNegotiation(withUdpReflex = false, tamperHostCert = false)
    }

    @Test fun openP2pTunnelRejectsTamperedHostCertSignature() {
        try {
            verifyEndToEndP2pNegotiation(withUdpReflex = false, tamperHostCert = true)
            fail("Expected bad_signature on tampered hostCert")
        } catch (e: RelayException) {
            assertEquals("bad_signature", e.reason)
        }
    }

    @Test fun openP2pTunnelPrefersLowerRttCandidateWithinSettleWindow() {
        val hostPriv = Ed25519PrivateKeyParameters(SecureRandom())
        val hostPub = hostPriv.generatePublicKey().encoded
        val hostId = RelayIds.hostId(hostPub)
        val sid = "0123456789abcdef0123456789abcdef"
        val nonce = "quic-settle-nonce-02"
        val (hostEphPriv, hostEphPub) = RelayP2pCrypto.generateX25519KeyPair()
        val hostCertSha256 = ByteArray(32) { (it * 7 + 3).toByte() }
        val clientCertSha256 = ByteArray(32) { (it * 9 + 4).toByte() }
        val hostKeysRef = AtomicReference<RelayP2pKeys?>(null)
        val scheduler = Executors.newSingleThreadScheduledExecutor()

        val slowPort = 54001
        val fastPort = 54002
        val fakeBackend = FakeP2pQuicBackend(
            localPort = 43211,
            clientCertSha256 = clientCertSha256,
            expectedUdpToken = null,
            hostPort = fastPort,
            keysProvider = { hostKeysRef.get() },
            customPunchHandler = { targetPort, pongBytes, enqueue ->
                if (targetPort == slowPort) {
                    // Slow VPN/proxy path answers with 120ms RTT.
                    scheduler.schedule({ enqueue(pongBytes, "127.0.0.1", slowPort) }, 120L, TimeUnit.MILLISECONDS)
                } else if (targetPort == fastPort) {
                    // Fast direct path responds in 15ms once pinged during the settle burst.
                    scheduler.schedule({ enqueue(pongBytes, "127.0.0.1", fastPort) }, 15L, TimeUnit.MILLISECONDS)
                }
            },
            dropFirstPingToPort = fastPort,
        )

        val hostEphB64 = RelayIds.b64u(hostEphPub)
        val hostCertB64 = RelayIds.b64u(hostCertSha256)
        val hostSig = signEd25519(
            hostPriv,
            "miffan-relay/v1 p2p-host\n$hostId\n$sid\np2p\n$nonce\n$hostEphB64\n$hostCertB64",
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""{"v":1,"impl":"test","capabilities":{"dgram":"none","p2p":"signal"},"edges":[]}""")
                .build(),
        )
        val wsClosed = CountDownLatch(1)
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                        webSocket.send(
                            """{"t":"ready","sid":"$sid","ch":"p2p","pace":{"kbps":1000,"burstKb":64},"capabilities":{"dgram":"none","p2p":"signal"},"policy":{"media":{"allowed":false}},"usage":{"budget":"ok"}}""",
                        )
                        webSocket.send(
                            """{"t":"challenge","v":1,"nonce":"$nonce","hostPub":"${RelayIds.b64u(hostPub)}","ephPub":"$hostEphB64","hostCert":"$hostCertB64","hostSig":"${RelayIds.b64u(hostSig)}"}""",
                        )
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text == "ping") {
                            webSocket.send("pong")
                            return
                        }
                        val obj = Json.parseToJsonElement(text).jsonObject
                        if (obj["t"]?.jsonPrimitive?.content == "auth") {
                            val cEph = Base64.getUrlDecoder().decode(obj["ephPub"]?.jsonPrimitive?.content!!)
                            val keys = RelayP2pCrypto.deriveKeys(hostEphPriv, cEph, hostId, sid, "p2p", nonce)!!
                            hostKeysRef.set(keys)
                            webSocket.send("""{"t":"ok"}""")
                            val hostCands = listOf(
                                RelayP2pCandidate("127.0.0.1", slowPort, "srflx"),
                                RelayP2pCandidate("127.0.0.1", fastPort, "host"),
                            )
                            val mac = RelayP2pCrypto.signCandidates(keys, "h", hostCands, sshPort = 22)
                            webSocket.send(
                                relayJson.encodeToString(
                                    RelayP2pSignal(t = "p2p", cands = hostCands, sshPort = 22, mac = mac),
                                ),
                            )
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                        wsClosed.countDown()
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        wsClosed.countDown()
                    }
                })
                .build(),
        )

        try {
            val relayClient = RelayClient(baseClient = client)
            val endpoint = RelayEndpoint(server.url("/").toString().trimEnd('/'))
            val result = relayClient.openP2pTunnelInternal(
                endpoint = endpoint,
                hostId = hostId,
                signer = signer,
                networkKey = "test-net",
                timeoutMillis = 5_000L,
                backendFactory = { fakeBackend },
            )
            assertTrue(wsClosed.await(2, TimeUnit.SECONDS))
            assertNotNull(result.tunnel)
            assertEquals("127.0.0.1:$fastPort", result.tunnel!!.peerAddress)
            result.tunnel!!.close()
        } finally {
            scheduler.shutdownNow()
        }
    }

    private fun verifyEndToEndP2pNegotiation(withUdpReflex: Boolean, tamperHostCert: Boolean) {
        val hostPriv = Ed25519PrivateKeyParameters(SecureRandom())
        val hostPub = hostPriv.generatePublicKey().encoded
        val hostId = RelayIds.hostId(hostPub)
        val sid = "0123456789abcdef0123456789abcdef"
        val nonce = "quic-negotiation-nonce-01"
        val (hostEphPriv, hostEphPub) = RelayP2pCrypto.generateX25519KeyPair()
        val hostCertSha256 = ByteArray(32) { (it * 3 + 1).toByte() }
        val clientCertSha256 = ByteArray(32) { (it * 5 + 2).toByte() }
        val udpToken = ByteArray(16) { (it + 0x10).toByte() }
        val wsClosed = CountDownLatch(1)
        val verifiedClientCert = AtomicReference<String?>(null)
        val hostKeysRef = AtomicReference<RelayP2pKeys?>(null)

        val fakeBackend = FakeP2pQuicBackend(
            localPort = 43210,
            clientCertSha256 = clientCertSha256,
            expectedUdpToken = if (withUdpReflex) udpToken else null,
            hostPort = 54321,
            keysProvider = { hostKeysRef.get() },
        )

        val hostEphB64 = RelayIds.b64u(hostEphPub)
        val hostCertB64 = RelayIds.b64u(hostCertSha256)
        val hostSig = signEd25519(
            hostPriv,
            "miffan-relay/v1 p2p-host\n$hostId\n$sid\np2p\n$nonce\n$hostEphB64\n$hostCertB64",
        )
        val advertisedHostCertB64 = if (tamperHostCert) {
            RelayIds.b64u(hostCertSha256.copyOf().also { it[0] = (it[0].toInt() xor 0xff).toByte() })
        } else {
            hostCertB64
        }

        // Enqueue /v1/info first because RelayClient.open() queries infoForEdges() before upgrading WS.
        val capsJson = if (withUdpReflex) {
            """{"dgram":"udp","udpPort":8444,"p2p":"udp"}"""
        } else {
            """{"dgram":"none","p2p":"signal"}"""
        }
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""{"v":1,"impl":"test","capabilities":$capsJson,"edges":[]}""")
                .build(),
        )
        val udpJson = if (withUdpReflex) {
            ""","udp":{"port":8444,"host":"127.0.0.1","token":"${RelayIds.b64u(udpToken)}"}"""
        } else {
            ""
        }

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                        webSocket.send(
                            """{"t":"ready","sid":"$sid","ch":"p2p","pace":{"kbps":1000,"burstKb":64},"capabilities":$capsJson,"policy":{"media":{"allowed":false}},"usage":{"budget":"ok"}$udpJson}""",
                        )
                        webSocket.send(
                            """{"t":"challenge","v":1,"nonce":"$nonce","hostPub":"${RelayIds.b64u(hostPub)}","ephPub":"$hostEphB64","hostCert":"$advertisedHostCertB64","hostSig":"${RelayIds.b64u(hostSig)}"}""",
                        )
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text == "ping") {
                            webSocket.send("pong")
                            return
                        }
                        val obj = Json.parseToJsonElement(text).jsonObject
                        when (obj["t"]?.jsonPrimitive?.content) {
                            "auth" -> {
                                val cEphB64 = obj["ephPub"]?.jsonPrimitive?.content!!
                                val cCertB64 = obj["clientCert"]?.jsonPrimitive?.content!!
                                verifiedClientCert.set(cCertB64)
                                val cEph = Base64.getUrlDecoder().decode(cEphB64)
                                val keys = RelayP2pCrypto.deriveKeys(hostEphPriv, cEph, hostId, sid, "p2p", nonce)!!
                                hostKeysRef.set(keys)
                                webSocket.send("""{"t":"ok"}""")
                                val hostCands = listOf(RelayP2pCandidate("127.0.0.1", 54321, "host"))
                                val mac = RelayP2pCrypto.signCandidates(keys, "h", hostCands, sshPort = 2222)
                                webSocket.send(
                                    relayJson.encodeToString(
                                        RelayP2pSignal(t = "p2p", cands = hostCands, sshPort = 2222, mac = mac),
                                    ),
                                )
                            }
                            "p2p" -> {
                                val sig = relayJson.decodeFromString<RelayP2pSignal>(text)
                                assertTrue(RelayP2pCrypto.verifyCandidates(hostKeysRef.get()!!, "c", sig.cands, sig.mac))
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                        wsClosed.countDown()
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        wsClosed.countDown()
                    }
                })
                .build(),
        )

        val relayClient = RelayClient(baseClient = client)
        val endpoint = RelayEndpoint(server.url("/").toString().trimEnd('/'))
        val result = relayClient.openP2pTunnelInternal(
            endpoint = endpoint,
            hostId = hostId,
            signer = signer,
            networkKey = "test-net",
            timeoutMillis = 5_000L,
            backendFactory = { fakeBackend },
        )

        assertEquals(RelayIds.b64u(clientCertSha256), verifiedClientCert.get())
        assertTrue("ch=p2p signaling WebSocket must close immediately", wsClosed.await(2, TimeUnit.SECONDS))
        assertEquals(listOf(DiscoveredDirectSsh("127.0.0.1", 2222)), result.discoveredSsh)
        assertNotNull(result.tunnel)
        assertArrayEquals(hostCertSha256, fakeBackend.connectedHostCert)
        if (withUdpReflex) {
            assertTrue("Expected 0xFD reflexive probe in Bun UDP mode", fakeBackend.sawReflexReq.get())
        } else {
            assertFalse("Expected no UDP probe in Workers signal mode", fakeBackend.sawReflexReq.get())
        }

        val tunnel = result.tunnel!!
        try {
            assertTrue(tunnel.isAlive)
            assertEquals("127.0.0.1:54321", tunnel.peerAddress)

            // Multiplex 3 concurrent bidirectional streams over the tunnel.
            val pool = Executors.newFixedThreadPool(3)
            try {
                val futures = (0 until 3).map { idx ->
                    pool.submit {
                        tunnel.openSocket().use { sock ->
                            val payload = ByteArray(16_384) { (it + idx * 17).toByte() }
                            sock.getOutputStream().write(payload)
                            val received = ByteArrayOutputStream()
                            val buf = ByteArray(4096)
                            while (received.size() < payload.size) {
                                val n = sock.getInputStream().read(buf)
                                assertTrue(n > 0)
                                received.write(buf, 0, n)
                            }
                            assertArrayEquals(payload, received.toByteArray())
                        }
                    }
                }
                futures.forEach { it.get(5, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
        } finally {
            tunnel.close()
        }
        assertFalse(tunnel.isAlive)
    }

    @Test
    fun `retired tunnel keeps active streams alive and closes when last stream closes`() {
        val backend = FakeP2pQuicBackend(
            localPort = 40000,
            clientCertSha256 = ByteArray(32) { 1 },
            expectedUdpToken = null,
            hostPort = 54321,
            keysProvider = { null },
        )
        assertTrue(backend.connectQuic("127.0.0.1", 54321, ByteArray(32) { 2 }, 1000))
        val tunnel = RelayP2pQuicTunnel(backend, "127.0.0.1:54321", 10L)
        val closeFired = AtomicBoolean(false)
        tunnel.addCloseListener { closeFired.set(true) }

        val sock = tunnel.openSocket()
        tunnel.retire()

        // Retired tunnel rejects new streams with P2pTunnelDeadException, while existing stream stays live.
        assertFalse(tunnel.isAlive)
        assertTrue(backend.isAlive)
        assertFalse(closeFired.get())
        try {
            tunnel.openSocket()
            fail("Expected P2pTunnelDeadException on retired tunnel")
        } catch (_: P2pTunnelDeadException) {
            // expected
        }

        val data = byteArrayOf(7, 8, 9, 10)
        sock.getOutputStream().write(data)
        val readBuf = ByteArray(4)
        assertEquals(4, sock.getInputStream().read(readBuf))
        assertArrayEquals(data, readBuf)

        // Closing the final stream tears down the retired tunnel and underlying backend.
        sock.close()
        assertFalse(backend.isAlive)
        assertTrue(closeFired.get())
    }

    @Test
    fun isNumericIpLiteralRejectsHostnamesAndAcceptsIpLiterals() {
        assertTrue(RelayP2pPuncher.isNumericIpLiteral("192.168.1.10"))
        assertTrue(RelayP2pPuncher.isNumericIpLiteral("127.0.0.1"))
        assertTrue(RelayP2pPuncher.isNumericIpLiteral("2001:db8::1"))
        assertTrue(RelayP2pPuncher.isNumericIpLiteral("::1"))
        assertFalse(RelayP2pPuncher.isNumericIpLiteral(""))
        assertFalse(RelayP2pPuncher.isNumericIpLiteral("localhost"))
        assertFalse(RelayP2pPuncher.isNumericIpLiteral("attacker.example.com"))
        assertFalse(RelayP2pPuncher.isNumericIpLiteral("999.1.1.1"))
    }

    @Test
    fun openP2pTunnelThrowsSocketTimeoutWhenDeadlineAlreadyExpired() {
        val relayClient = RelayClient(baseClient = OkHttpClient())
        val endpoint = RelayEndpoint("https://127.0.0.1:1", "secret")
        val signer = TestQuicSigner()
        val backend = FakeP2pQuicBackend(
            localPort = 41111,
            clientCertSha256 = ByteArray(32) { 1 },
            expectedUdpToken = null,
            hostPort = 54321,
            keysProvider = { null },
        )
        try {
            relayClient.openP2pTunnelInternal(
                endpoint = endpoint,
                hostId = "host-timeout",
                signer = signer,
                networkKey = "wifi",
                timeoutMillis = 0L,
                backendFactory = { backend },
            )
            fail("Expected SocketTimeoutException when deadline is already expired")
        } catch (_: java.net.SocketTimeoutException) {
            // expected
        }
    }

    private fun signEd25519(priv: Ed25519PrivateKeyParameters, message: String): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, priv)
        val bytes = message.toByteArray(Charsets.UTF_8)
        signer.update(bytes, 0, bytes.size)
        return signer.generateSignature()
    }
}

private class TestQuicSigner : RelayDeviceSigner {
    private val kp = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    override val publicKeySpki: ByteArray = kp.public.encoded

    override fun sign(data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").apply {
            initSign(kp.private)
            update(data)
        }.sign()
}

private class FakeP2pQuicBackend(
    override val localPort: Int,
    override val clientCertSha256: ByteArray,
    private val expectedUdpToken: ByteArray?,
    private val hostPort: Int,
    private val keysProvider: () -> RelayP2pKeys?,
    private val customPunchHandler: ((targetPort: Int, pong: ByteArray, enqueue: (ByteArray, String, Int) -> Unit) -> Unit)? = null,
    private val dropFirstPingToPort: Int? = null,
) : P2pQuicBackend {
    private data class IncomingDgram(val bytes: ByteArray, val senderIp: String, val senderPort: Int)

    private val inbox = LinkedBlockingQueue<IncomingDgram>()
    private val closed = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val nextStreamId = AtomicLong(1L)
    private val streams = ConcurrentHashMap<Long, LinkedBlockingQueue<ByteArray>>()
    private val droppedOnce = AtomicBoolean(false)

    val sawReflexReq = AtomicBoolean(false)
    @Volatile var connectedHostCert: ByteArray? = null

    override val isAlive: Boolean
        get() = connected.get() && !closed.get()

    override fun sendDatagram(data: ByteArray, length: Int, ip: String, port: Int): Boolean {
        if (closed.get()) return false
        val copy = data.copyOf(length)
        // Emulate Bun 0xFD -> 0xFC reflexive observation.
        if (expectedUdpToken != null && length == RelayDatagramSession.REFLEX_REQ_SIZE &&
            copy[RelayDatagramSession.TOKEN_SIZE] == RelayDatagramSession.FLOW_REFLEX_REQ
        ) {
            sawReflexReq.set(true)
            val ack = ByteArray(32)
            System.arraycopy(expectedUdpToken, 0, ack, 0, 16)
            ack[16] = RelayDatagramSession.FLOW_REFLEX_ACK
            System.arraycopy(copy, 17, ack, 17, 8)
            ack[25] = 4
            ack[26] = ((localPort shr 8) and 0xff).toByte()
            ack[27] = (localPort and 0xff).toByte()
            val ipBytes = InetAddress.getByName("127.0.0.1").address
            System.arraycopy(ipBytes, 0, ack, 28, 4)
            inbox.offer(IncomingDgram(ack, ip, port))
            return true
        }
        // Emulate host answering PUNCH_PING with PUNCH_PONG.
        val keys = keysProvider()
        if (keys != null) {
            val decoded = RelayP2pCrypto.decodePunchPacket(keys, RelayP2pCrypto.DIR_CLIENT, copy, length)
            if (decoded != null && decoded.kind == RelayP2pCrypto.PUNCH_PING) {
                if (dropFirstPingToPort != null && port == dropFirstPingToPort && droppedOnce.compareAndSet(false, true)) {
                    return true
                }
                val pong = RelayP2pCrypto.encodePunchPacket(
                    keys,
                    RelayP2pCrypto.PUNCH_PONG,
                    RelayP2pCrypto.DIR_HOST,
                    decoded.nonce,
                )
                val custom = customPunchHandler
                if (custom != null) {
                    custom(port, pong) { bytes, senderIp, senderPort ->
                        inbox.offer(IncomingDgram(bytes, senderIp, senderPort))
                    }
                } else {
                    inbox.offer(IncomingDgram(pong, "127.0.0.1", hostPort))
                }
                return true
            }
        }
        return true
    }

    override fun recvDatagram(outBuf: ByteArray, timeoutMs: Int, outSender: Array<String?>, outPort: IntArray): Int {
        if (closed.get()) return -1
        val item = inbox.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS) ?: return 0
        val n = minOf(item.bytes.size, outBuf.size)
        System.arraycopy(item.bytes, 0, outBuf, 0, n)
        outSender[0] = item.senderIp
        outPort[0] = item.senderPort
        return n
    }

    override fun connectQuic(peerIp: String, peerPort: Int, expectedHostCertSha256: ByteArray, timeoutMs: Int): Boolean {
        if (closed.get()) return false
        connectedHostCert = expectedHostCertSha256.copyOf()
        connected.set(true)
        return true
    }

    override fun openStream(timeoutMs: Int): Long {
        if (!isAlive) return -1L
        val id = nextStreamId.getAndIncrement()
        streams[id] = LinkedBlockingQueue()
        return id
    }

    override fun streamRead(streamId: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Int): Int {
        val q = streams[streamId] ?: return -1
        val chunk = if (timeoutMs > 0) {
            q.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS) ?: return -2
        } else {
            q.take()
        }
        if (chunk.isEmpty()) return -1
        val n = minOf(len, chunk.size)
        System.arraycopy(chunk, 0, buf, off, n)
        if (n < chunk.size) {
            // Re-queue remainder? For this unit test buffer is >= chunk or we slice cleanly.
            val rem = chunk.copyOfRange(n, chunk.size)
            val rest = ArrayList<ByteArray>()
            q.drainTo(rest)
            q.offer(rem)
            rest.forEach { q.offer(it) }
        }
        return n
    }

    override fun streamWrite(streamId: Long, buf: ByteArray, off: Int, len: Int): Boolean {
        val q = streams[streamId] ?: return false
        if (!isAlive) return false
        q.offer(buf.copyOfRange(off, off + len))
        return true
    }

    override fun streamClose(streamId: Long) {
        streams.remove(streamId)?.offer(ByteArray(0))
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            connected.set(false)
            streams.values.forEach { it.offer(ByteArray(0)) }
            streams.clear()
        }
    }
}
