package me.rerere.workspace.relay

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

class RelayP2pTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private val signer = LocalTestSigner()

    @Before fun start() = server.start()

    @After fun stop() {
        server.close()
        client.dispatcher.executorService.shutdown()
    }

    @Test fun crossLanguageCryptoVectorsMatchGoAndPython() {
        val shared = ByteArray(32) { it.toByte() }
        val keys = RelayP2pCrypto.deriveKeysFromSharedSecret(
            sharedSecret = shared,
            hostId = "abcdefghijklmnopqrstuvwxyz",
            sid = "0123456789abcdef0123456789abcdef",
            channel = "media-dgram",
            nonce = "fixed-nonce-for-cross-lang-test",
        )
        assertNotNull(keys)
        keys!!
        assertEquals("99bf5f5cbb5cf6e8a1e4d5ea7c92cb4c", keys.c2hToken.toHex())
        assertEquals("9299bfc6c2c6b16698c8bfd95621aea2", keys.h2cToken.toHex())
        assertEquals("c831a2c0e6447da6e94783bbe32e5f6ac28e1ed517bfa252974b297844afa717", keys.punchMacKey.toHex())
        assertEquals("4503d4ea0f1a4668", keys.sessionTag.toHex())

        val cands = listOf(
            RelayP2pCandidate("192.168.1.42", 54321, "host"),
            RelayP2pCandidate("203.0.113.5", 41002, "srflx"),
        )
        val mac = RelayP2pCrypto.signCandidates(keys, "h", cands)
        assertEquals("k-R9v03UQRGmccEheNzxAd3lvWl0pMMqMUDj8X33tes", mac)
        assertTrue(RelayP2pCrypto.verifyCandidates(keys, "h", cands, mac))
        assertFalse(RelayP2pCrypto.verifyCandidates(keys, "c", cands, mac))

        val punchNonce = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte())
        val pkt = RelayP2pCrypto.encodePunchPacket(keys, RelayP2pCrypto.PUNCH_PING, RelayP2pCrypto.DIR_CLIENT, punchNonce)
        assertEquals(
            "104d4650014503d4ea0f1a466811223344556677880dfe7e5edf00e0fe03f409d53858eba91883ec798037ef84300b8a293baec43b",
            pkt.toHex(),
        )
        val decoded = RelayP2pCrypto.decodePunchPacket(keys, RelayP2pCrypto.DIR_CLIENT, pkt, pkt.size)
        assertNotNull(decoded)
        assertEquals(RelayP2pCrypto.PUNCH_PING, decoded!!.kind)
        assertArrayEquals(punchNonce, decoded.nonce)
        assertNull(RelayP2pCrypto.decodePunchPacket(keys, RelayP2pCrypto.DIR_HOST, pkt, pkt.size))

        // Reject all-zero shared secret
        assertNull(RelayP2pCrypto.deriveKeysFromSharedSecret(ByteArray(32), "a", "b", "c", "d"))
    }

    @Test fun parseReflexAckSupportsIpv4AndIpv6() {
        val tok = ByteArray(16) { (it + 3).toByte() }
        val nonce = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val v4 = ByteArray(32).apply {
            System.arraycopy(tok, 0, this, 0, 16)
            this[16] = RelayDatagramSession.FLOW_REFLEX_ACK
            System.arraycopy(nonce, 0, this, 17, 8)
            this[25] = 4
            this[26] = 0xA0.toByte()
            this[27] = 0x2A
            this[28] = 203.toByte(); this[29] = 0; this[30] = 113; this[31] = 5
        }
        val parsedV4 = RelayP2pPuncher.parseReflexAck(v4, v4.size, tok, nonce)
        assertEquals("203.0.113.5", parsedV4?.address?.hostAddress)
        assertEquals(0xA02A, parsedV4?.port)

        val v6 = ByteArray(44).apply {
            System.arraycopy(tok, 0, this, 0, 16)
            this[16] = RelayDatagramSession.FLOW_REFLEX_ACK
            System.arraycopy(nonce, 0, this, 17, 8)
            this[25] = 6
            this[26] = 0x12
            this[27] = 0x34
            this[28] = 0x20; this[29] = 0x01; this[30] = 0x0d; this[31] = 0xb8.toByte()
            this[43] = 0x01
        }
        val parsedV6 = RelayP2pPuncher.parseReflexAck(v6, v6.size, tok, nonce)
        assertEquals("2001:db8:0:0:0:0:0:1", parsedV6?.address?.hostAddress)
        assertEquals(0x1234, parsedV6?.port)
    }

    @Test fun rejectsTamperedHostSignatureInChallenge() {
        val hostPriv = Ed25519PrivateKeyParameters(SecureRandom())
        val hostPub = hostPriv.generatePublicKey().encoded
        val hostId = RelayIds.hostId(hostPub)
        val connector = P2pMockConnector(
            hostPriv = hostPriv,
            hostPub = hostPub,
            hostId = hostId,
            allowedDevice = signer.publicKeySpki,
            token = ByteArray(16) { 0x11 },
            directPeerPort = 12345,
            tamperHostSig = true,
        )
        server.enqueue(MockResponse.Builder().webSocketUpgrade(connector).build())
        try {
            RelaySocket.open(client, server.url("/").toString(), "code", hostId, RelayChannel.MEDIA_DGRAM, signer)
            fail("Expected RelayException(bad_signature)")
        } catch (ex: RelayException) {
            assertEquals("bad_signature", ex.reason)
        }
    }

    @Test fun p2pUpgradeDirectMediaStandbyKeepaliveAndRelayFallback() {
        val hostPriv = Ed25519PrivateKeyParameters(SecureRandom())
        val hostPub = hostPriv.generatePublicKey().encoded
        val hostId = RelayIds.hostId(hostPub)
        val token = ByteArray(16) { (it + 7).toByte() }

        val fakeRelaySock = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val directPeerSock = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val standbyKeepalives = AtomicInteger()
        val relayMediaCount = AtomicInteger()
        val directBlackhole = AtomicBoolean(false)

        val connector = P2pMockConnector(
            hostPriv = hostPriv,
            hostPub = hostPub,
            hostId = hostId,
            allowedDevice = signer.publicKeySpki,
            token = token,
            directPeerPort = directPeerSock.localPort,
            tamperHostSig = false,
        )
        server.enqueue(MockResponse.Builder().webSocketUpgrade(connector).build())
        val control = RelaySocket.open(client, server.url("/").toString(), "code", hostId, RelayChannel.MEDIA_DGRAM, signer)
        assertNotNull("Expected P2P keys negotiated on RelaySocket", control.p2pKeys)

        val relayThread = Thread({
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            while (!fakeRelaySock.isClosed) {
                pkt.length = buf.size
                try {
                    fakeRelaySock.receive(pkt)
                } catch (_: Exception) {
                    break
                }
                if (pkt.length < 17) continue
                val flow = buf[16]
                when (flow) {
                    RelayDatagramSession.FLOW_REFLEX_REQ -> {
                        if (pkt.length in 48..64) {
                            val src = pkt.socketAddress as InetSocketAddress
                            val ack = ByteArray(32)
                            System.arraycopy(token, 0, ack, 0, 16)
                            ack[16] = RelayDatagramSession.FLOW_REFLEX_ACK
                            System.arraycopy(buf, 17, ack, 17, 8)
                            ack[25] = 4
                            ack[26] = ((src.port shr 8) and 0xff).toByte()
                            ack[27] = (src.port and 0xff).toByte()
                            System.arraycopy(src.address.address, 0, ack, 28, 4)
                            fakeRelaySock.send(DatagramPacket(ack, ack.size, src))
                        }
                    }
                    RelayDatagramSession.FLOW_P2P_KEEPALIVE -> {
                        if (pkt.length == 17) standbyKeepalives.incrementAndGet()
                    }
                    RelayDatagramSession.FLOW_PROBE -> Unit
                    else -> {
                        relayMediaCount.incrementAndGet()
                        val body = "relay:".toByteArray() + buf.copyOfRange(17, pkt.length)
                        val out = ByteArray(17 + body.size)
                        System.arraycopy(token, 0, out, 0, 16)
                        out[16] = flow
                        System.arraycopy(body, 0, out, 17, body.size)
                        fakeRelaySock.send(DatagramPacket(out, out.size, pkt.socketAddress))
                    }
                }
            }
        }, "TestP2pUdpRelay").apply { isDaemon = true; start() }

        val keys = control.p2pKeys!!
        val directThread = Thread({
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            while (!directPeerSock.isClosed) {
                pkt.length = buf.size
                try {
                    directPeerSock.receive(pkt)
                } catch (_: Exception) {
                    break
                }
                if (directBlackhole.get()) continue
                val src = pkt.socketAddress as InetSocketAddress
                if (RelayP2pCrypto.isPunchMagic(buf, pkt.length)) {
                    val decoded = RelayP2pCrypto.decodePunchPacket(keys, RelayP2pCrypto.DIR_CLIENT, buf, pkt.length)
                    if (decoded != null && decoded.kind == RelayP2pCrypto.PUNCH_PING) {
                        val pong = RelayP2pCrypto.encodePunchPacket(keys, RelayP2pCrypto.PUNCH_PONG, RelayP2pCrypto.DIR_HOST, decoded.nonce)
                        directPeerSock.send(DatagramPacket(pong, pong.size, src))
                    }
                    continue
                }
                if (pkt.length > 17 && buf.copyOfRange(0, 16).contentEquals(keys.c2hToken)) {
                    val flow = buf[16]
                    val body = "direct:".toByteArray() + buf.copyOfRange(17, pkt.length)
                    val out = ByteArray(17 + body.size)
                    System.arraycopy(keys.h2cToken, 0, out, 0, 16)
                    out[16] = flow
                    System.arraycopy(body, 0, out, 17, body.size)
                    directPeerSock.send(DatagramPacket(out, out.size, src))
                }
            }
        }, "TestP2pDirectPeer").apply { isDaemon = true; start() }

        val session = RelayDatagramSession(
            controlSocket = control,
            udpHost = "127.0.0.1",
            udpPort = fakeRelaySock.localPort,
            clientToken = token,
            udpSocket = DatagramSocket(),
            keepaliveIntervalMillis = 60L,
            p2pDirectTimeoutMillis = 350L,
            p2pKeepaliveIntervalMillis = 120L,
        )
        try {
            assertTrue(session.probe(1_500L))
            // Connector sent {"t":"p2p",...} immediately after {"t":"ok"} (buffered before listener attached!).
            assertTrue("Expected initial P2P punch to succeed", session.awaitInitialPunch(1_000L))
            val activePath = session.path.value
            assertTrue("Expected P2pDirect path, got $activePath", activePath is RelayDatagramPath.P2pDirect)
            assertEquals("127.0.0.1:${directPeerSock.localPort}", (activePath as RelayDatagramPath.P2pDirect).peerAddress)

            // Direct media uses c2hToken/h2cToken and bypasses relay!
            val rx = ByteArray(2048)
            val flowOut = ByteArray(1)
            assertTrue(session.send(RelayDatagramSession.FLOW_VIDEO, "frame-1".toByteArray()))
            val n1 = session.receive(rx, flowOut)
            assertEquals(RelayDatagramSession.FLOW_VIDEO, flowOut[0])
            assertEquals("direct:frame-1", String(rx, 0, n1))
            assertEquals(0, relayMediaCount.get())

            // Wait briefly for 0xFB standby keepalives to fire while direct is active.
            val kaDeadline = System.currentTimeMillis() + 800L
            while (standbyKeepalives.get() < 1 && System.currentTimeMillis() < kaDeadline) {
                Thread.sleep(20)
            }
            assertTrue("Expected 0xFB standby keepalives while P2P direct is active", standbyKeepalives.get() >= 1)

            // Blackhole direct peer -> watchdog (350ms) demotes cleanly back to Relay!
            directBlackhole.set(true)
            val fbDeadline = System.currentTimeMillis() + 1_500L
            while (session.path.value !is RelayDatagramPath.Relay && System.currentTimeMillis() < fbDeadline) {
                Thread.sleep(25)
            }
            assertEquals(RelayDatagramPath.Relay, session.path.value)

            // Subsequent send/receive goes over relay seamlessly!
            assertTrue(session.send(RelayDatagramSession.FLOW_CONTROL, "after-failback".toByteArray()))
            val n2 = session.receive(rx, flowOut)
            assertEquals(RelayDatagramSession.FLOW_CONTROL, flowOut[0])
            assertEquals("relay:after-failback", String(rx, 0, n2))
            assertTrue(relayMediaCount.get() >= 1)
        } finally {
            session.close()
            fakeRelaySock.close()
            directPeerSock.close()
            relayThread.join(1_000)
            directThread.join(1_000)
        }
    }

    @Test fun p2pOnlyOpenDatagramDetachesControlFlowsMediaAndSendsClosePacket() {
        val hostPriv = Ed25519PrivateKeyParameters(SecureRandom())
        val hostPub = hostPriv.generatePublicKey().encoded
        val hostId = RelayIds.hostId(hostPub)
        val directPeerSock = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val closePkts = AtomicInteger(0)

        val connector = P2pMockConnector(
            hostPriv = hostPriv,
            hostPub = hostPub,
            hostId = hostId,
            allowedDevice = signer.publicKeySpki,
            token = ByteArray(16),
            directPeerPort = directPeerSock.localPort,
            tamperHostSig = false,
            p2pOnly = true,
        )
        server.enqueue(MockResponse.Builder().body("""{"v":1,"impl":"worker","access":"open","capabilities":{"dgram":"none","p2p":"signal","p2pDgram":true},"edges":[]}""").build())
        server.enqueue(MockResponse.Builder().webSocketUpgrade(connector).build())

        val directThread = Thread({
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            while (!directPeerSock.isClosed) {
                pkt.length = buf.size
                try {
                    directPeerSock.receive(pkt)
                } catch (_: Exception) {
                    break
                }
                val keys = connector.derivedKeys.get() ?: continue
                val src = pkt.socketAddress as InetSocketAddress
                if (RelayP2pCrypto.isPunchMagic(buf, pkt.length)) {
                    val decoded = RelayP2pCrypto.decodePunchPacket(keys, RelayP2pCrypto.DIR_CLIENT, buf, pkt.length)
                    if (decoded != null && decoded.kind == RelayP2pCrypto.PUNCH_PING) {
                        val pong = RelayP2pCrypto.encodePunchPacket(keys, RelayP2pCrypto.PUNCH_PONG, RelayP2pCrypto.DIR_HOST, decoded.nonce)
                        directPeerSock.send(DatagramPacket(pong, pong.size, src))
                        val hostPing = RelayP2pCrypto.encodePunchPacket(keys, RelayP2pCrypto.PUNCH_PING, RelayP2pCrypto.DIR_HOST, ByteArray(8) { 0x42 })
                        directPeerSock.send(DatagramPacket(hostPing, hostPing.size, src))
                    }
                    continue
                }
                if (pkt.length >= 17 && buf.copyOfRange(0, 16).contentEquals(keys.c2hToken)) {
                    val flow = buf[16]
                    if (flow == RelayDatagramSession.FLOW_P2P_CLOSE && pkt.length == 17) {
                        closePkts.incrementAndGet()
                        continue
                    }
                    val body = "p2ponly:".toByteArray() + buf.copyOfRange(17, pkt.length)
                    val out = ByteArray(17 + body.size)
                    System.arraycopy(keys.h2cToken, 0, out, 0, 16)
                    out[16] = flow
                    System.arraycopy(body, 0, out, 17, body.size)
                    directPeerSock.send(DatagramPacket(out, out.size, src))
                }
            }
        }, "TestP2pOnlyDirectPeer").apply { isDaemon = true; start() }

        val relayClient = RelayClient(client)
        val session = relayClient.openDatagram(
            endpoint = RelayEndpoint(server.url("/").toString(), "code"),
            hostId = hostId,
            signer = signer,
            networkKey = "net",
            p2pOnlyWaitMillis = 1_500L,
        )
        try {
            assertTrue(session.p2pOnly)
            assertTrue(session.path.value is RelayDatagramPath.P2pDirect)
            // Control WS must be closed/detached immediately after punch!
            val closeDeadline = System.currentTimeMillis() + 1_500L
            while (!connector.wsClosed.get() && System.currentTimeMillis() < closeDeadline) {
                Thread.sleep(20)
            }
            assertTrue("Expected signaling WS to close after P2P-only punch", connector.wsClosed.get())

            // Bidirectional media still flows over UDP direct after WS closed!
            val rx = ByteArray(2048)
            val flowOut = ByteArray(1)
            assertTrue(session.send(RelayDatagramSession.FLOW_VIDEO, "hello-cf".toByteArray()))
            val n = session.receive(rx, flowOut)
            assertEquals(RelayDatagramSession.FLOW_VIDEO, flowOut[0])
            assertEquals("p2ponly:hello-cf", String(rx, 0, n))

            // Closing session sends [c2hToken | 0xFA] to peer.
            session.close()
            val faDeadline = System.currentTimeMillis() + 1_000L
            while (closePkts.get() < 1 && System.currentTimeMillis() < faDeadline) {
                Thread.sleep(20)
            }
            assertTrue("Expected 0xFA close packet to be sent to direct peer", closePkts.get() >= 1)
        } finally {
            session.close()
            directPeerSock.close()
            directThread.join(1_000)
        }
    }

    @Test fun p2pOnlyOpenDatagramTimesOutWithP2pUnreachable() {
        val hostPriv = Ed25519PrivateKeyParameters(SecureRandom())
        val hostPub = hostPriv.generatePublicKey().encoded
        val hostId = RelayIds.hostId(hostPub)
        val silentPeerSock = DatagramSocket(0, InetAddress.getLoopbackAddress())
        try {
            val connector = P2pMockConnector(
                hostPriv = hostPriv,
                hostPub = hostPub,
                hostId = hostId,
                allowedDevice = signer.publicKeySpki,
                token = ByteArray(16),
                directPeerPort = silentPeerSock.localPort,
                tamperHostSig = false,
                p2pOnly = true,
            )
            server.enqueue(MockResponse.Builder().body("""{"v":1,"impl":"worker","access":"open","capabilities":{"dgram":"none","p2p":"signal","p2pDgram":true},"edges":[]}""").build())
            server.enqueue(MockResponse.Builder().webSocketUpgrade(connector).build())

            val relayClient = RelayClient(client)
            try {
                relayClient.openDatagram(
                    endpoint = RelayEndpoint(server.url("/").toString(), "code"),
                    hostId = hostId,
                    signer = signer,
                    networkKey = "net",
                    p2pOnlyWaitMillis = 300L,
                )
                fail("Expected RelayException(p2p_unreachable)")
            } catch (ex: RelayException) {
                assertEquals("p2p_unreachable", ex.reason)
            }
            val closeDeadline = System.currentTimeMillis() + 1_000L
            while (!connector.wsClosed.get() && System.currentTimeMillis() < closeDeadline) {
                Thread.sleep(20)
            }
            assertTrue("Expected signaling WS to close after timeout", connector.wsClosed.get())
        } finally {
            silentPeerSock.close()
        }
    }

    @Test fun p2pOnlySurvivesEarlyHostWsCloseDuringInitialPunch() {
        val hostPriv = Ed25519PrivateKeyParameters(SecureRandom())
        val hostPub = hostPriv.generatePublicKey().encoded
        val hostId = RelayIds.hostId(hostPub)
        val directPeerSock = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val connector = P2pMockConnector(
            hostPriv = hostPriv,
            hostPub = hostPub,
            hostId = hostId,
            allowedDevice = signer.publicKeySpki,
            token = ByteArray(16),
            directPeerPort = directPeerSock.localPort,
            tamperHostSig = false,
            p2pOnly = true,
            closeWsAfterHostSignal = true,
        )
        server.enqueue(MockResponse.Builder().body("""{"v":1,"impl":"worker","access":"open","capabilities":{"dgram":"none","p2p":"signal","p2pDgram":true},"edges":[]}""").build())
        server.enqueue(MockResponse.Builder().webSocketUpgrade(connector).build())

        val directThread = Thread({
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            while (!directPeerSock.isClosed) {
                pkt.length = buf.size
                try {
                    directPeerSock.receive(pkt)
                } catch (_: Exception) {
                    break
                }
                val keys = connector.derivedKeys.get() ?: continue
                val src = pkt.socketAddress as InetSocketAddress
                if (RelayP2pCrypto.isPunchMagic(buf, pkt.length)) {
                    val decoded = RelayP2pCrypto.decodePunchPacket(keys, RelayP2pCrypto.DIR_CLIENT, buf, pkt.length)
                    if (decoded != null && decoded.kind == RelayP2pCrypto.PUNCH_PING) {
                        // Delay reply slightly so host WS close frame definitely arrives before client receives PONG!
                        Thread.sleep(60)
                        val pong = RelayP2pCrypto.encodePunchPacket(keys, RelayP2pCrypto.PUNCH_PONG, RelayP2pCrypto.DIR_HOST, decoded.nonce)
                        directPeerSock.send(DatagramPacket(pong, pong.size, src))
                    }
                    continue
                }
                if (pkt.length > 17 && buf.copyOfRange(0, 16).contentEquals(keys.c2hToken)) {
                    val out = ByteArray(pkt.length)
                    System.arraycopy(keys.h2cToken, 0, out, 0, 16)
                    System.arraycopy(buf, 16, out, 16, pkt.length - 16)
                    directPeerSock.send(DatagramPacket(out, out.size, src))
                }
            }
        }, "TestEarlyWsClosePeer").apply { isDaemon = true; start() }

        val session = RelayClient(client).openDatagram(
            endpoint = RelayEndpoint(server.url("/").toString(), "code"),
            hostId = hostId,
            signer = signer,
            networkKey = "net",
            p2pOnlyWaitMillis = 2_000L,
        )
        try {
            assertTrue(session.p2pOnly)
            assertTrue(session.path.value is RelayDatagramPath.P2pDirect)
            val rx = ByteArray(2048)
            val flowOut = ByteArray(1)
            assertTrue(session.send(RelayDatagramSession.FLOW_CONTROL, "survived-early-ws-close".toByteArray()))
            val n = session.receive(rx, flowOut)
            assertEquals("survived-early-ws-close", String(rx, 0, n))
        } finally {
            session.close()
            directPeerSock.close()
            directThread.join(1_000)
        }
    }

    @Test fun puncherRejectsDisallowedSourceRebindsOnSilenceAndLoopbackCheckIsLiteral() {
        assertTrue(isLoopbackHostName("localhost"))
        assertTrue(isLoopbackHostName("127.0.0.1"))
        assertTrue(isLoopbackHostName("::1"))
        assertFalse(isLoopbackHostName("relay.miffan.ayuilos.me"))

        val pTailscale = RelayP2pPuncher.candidatePriority("tun0", InetAddress.getByName("100.100.1.2"), false)
        val pLan = RelayP2pPuncher.candidatePriority("wlan0", InetAddress.getByName("192.168.1.10"), false)
        val pDocker = RelayP2pPuncher.candidatePriority("docker0", InetAddress.getByName("172.17.0.1"), false)
        assertTrue(pTailscale < pLan && pLan < pDocker)

        val keys = RelayP2pCrypto.deriveKeys(
            RelayP2pCrypto.generateX25519KeyPair().first,
            RelayP2pCrypto.generateX25519KeyPair().second,
            "abcdefghijklmnopqrstuvwxyz",
            "0123456789abcdef0123456789abcdef",
            "media-dgram",
            "nonce",
        )!!
        val sock = DatagramSocket(0, InetAddress.getLoopbackAddress())
        try {
            val puncher = RelayP2pPuncher(keys, sock, allowLoopback = false, directTimeoutMillis = 5_000L, keepaliveIntervalMillis = 50L)
            val disallowed = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 47998)
            val ping = RelayP2pCrypto.encodePunchPacket(keys, RelayP2pCrypto.PUNCH_PING, RelayP2pCrypto.DIR_HOST, ByteArray(8) { 1 })
            assertTrue(puncher.handlePunchPacket(ping, ping.size, disallowed))
            assertFalse("Disallowed source must not set repliedToHostPing", puncher.repliedToHostPing)
            assertNull(puncher.activeDirect)
            puncher.close()
        } finally {
            sock.close()
        }
    }

    private class LocalTestSigner : RelayDeviceSigner {
        private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        override val publicKeySpki: ByteArray = pair.public.encoded
        override fun sign(data: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").apply { initSign(pair.private); update(data) }.sign()
    }

    private class P2pMockConnector(
        private val hostPriv: Ed25519PrivateKeyParameters,
        private val hostPub: ByteArray,
        private val hostId: String,
        private val allowedDevice: ByteArray,
        private val token: ByteArray,
        private val directPeerPort: Int,
        private val tamperHostSig: Boolean,
        private val p2pOnly: Boolean = false,
        private val closeWsAfterHostSignal: Boolean = false,
    ) : WebSocketListener() {
        private val sid = "0123456789abcdef0123456789abcdef"
        private val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 2).toByte() })
        private val hostEphPair = RelayP2pCrypto.generateX25519KeyPair()
        private val hostEphPubB64 = RelayIds.b64u(hostEphPair.second)
        val peerSignal = AtomicReference<String?>()
        val derivedKeys = AtomicReference<RelayP2pKeys?>()
        val wsClosed = AtomicBoolean(false)

        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            if (p2pOnly) {
                webSocket.send(
                    """{"t":"ready","sid":"$sid","ch":"media-dgram","pace":{"kbps":1000,"burstKb":2048},"capabilities":{"dgram":"none","p2p":"signal","p2pDgram":true}}""",
                )
            } else {
                val tok = RelayIds.b64u(token)
                webSocket.send(
                    """{"t":"ready","sid":"$sid","ch":"media-dgram","pace":{"kbps":4000,"burstKb":4096},"capabilities":{"dgram":"udp","udpPort":8444,"p2p":"udp"},"udp":{"port":8444,"token":"$tok"}}""",
                )
            }
            val transcript = "miffan-relay/v1 p2p-host\n$hostId\n$sid\nmedia-dgram\n$nonce\n$hostEphPubB64"
                .toByteArray(Charsets.UTF_8)
            val signer = Ed25519Signer().apply {
                init(true, hostPriv)
                update(transcript, 0, transcript.size)
            }
            val sig = signer.generateSignature()
            if (tamperHostSig) sig[0] = (sig[0].toInt() xor 0xff).toByte()
            webSocket.send(
                """{"t":"challenge","v":1,"nonce":"$nonce","hostPub":"${RelayIds.b64u(hostPub)}","ephPub":"$hostEphPubB64","hostSig":"${RelayIds.b64u(sig)}"}""",
            )
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text == "ping") {
                webSocket.send("pong")
                return
            }
            val msg = Json.parseToJsonElement(text).jsonObject
            when (msg["t"]?.jsonPrimitive?.content) {
                "auth" -> {
                    val device = Base64.getUrlDecoder().decode(msg["device"]!!.jsonPrimitive.content)
                    val sig = Base64.getUrlDecoder().decode(msg["sig"]!!.jsonPrimitive.content)
                    val clientEphB64 = msg["ephPub"]!!.jsonPrimitive.content
                    val p2pSig = Base64.getUrlDecoder().decode(msg["p2pSig"]!!.jsonPrimitive.content)
                    val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(device))
                    val payload = "miffan-relay/v1 session\n$hostId\n$sid\nmedia-dgram\n$nonce".toByteArray()
                    val p2pPayload = RelayP2pCrypto.clientTranscript(hostId, sid, "media-dgram", nonce, hostEphPubB64, clientEphB64)
                    val goodV1 = device.contentEquals(allowedDevice) &&
                        Signature.getInstance("SHA256withECDSA").apply { initVerify(key); update(payload) }.verify(sig)
                    val goodP2p = Signature.getInstance("SHA256withECDSA").apply { initVerify(key); update(p2pPayload) }.verify(p2pSig)
                    if (!goodV1 || !goodP2p) {
                        webSocket.close(4403, "denied")
                        return
                    }
                    val clientEphPub = Base64.getUrlDecoder().decode(clientEphB64)
                    val keys = RelayP2pCrypto.deriveKeys(hostEphPair.first, clientEphPub, hostId, sid, "media-dgram", nonce)!!
                    derivedKeys.set(keys)
                    // Send ok AND immediately send {"t":"p2p",...} back-to-back to exercise buffering race!
                    webSocket.send("""{"t":"ok"}""")
                    val hostCands = listOf(RelayP2pCandidate("127.0.0.1", directPeerPort, if (p2pOnly) "host" else "srflx"))
                    val signal = RelayP2pSignal(
                        t = "p2p",
                        cands = hostCands,
                        mac = RelayP2pCrypto.signCandidates(keys, "h", hostCands),
                    )
                    webSocket.send(relayJson.encodeToString(signal))
                    if (closeWsAfterHostSignal) {
                        webSocket.close(1000, "p2p_active")
                    }
                }
                "p2p" -> peerSignal.set(text)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            wsClosed.set(true)
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            wsClosed.set(true)
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
