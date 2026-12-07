package me.rerere.workspace

import com.jcraft.jsch.JSchException
import com.jcraft.jsch.JSchChangedHostKeyException
import com.jcraft.jsch.JSchUnknownHostKeyException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RemoteAddressFallbackTest {
    // JSch exposes the exception types but keeps their constructors package-private.
    private fun <T : JSchException> hostKeyFailure(type: Class<T>, message: String): T =
        type.getDeclaredConstructor(String::class.java).apply { isAccessible = true }.newInstance(message)

    @Test fun recognizesOnlyNetworkFailuresIncludingJschWrappers() {
        listOf(UnknownHostException("missing"), ConnectException("refused"), NoRouteToHostException(),
            SocketTimeoutException(), SocketException("Network is unreachable"),
            JSchException("timeout: socket is not established"), JSchException("connect", UnknownHostException()),
            JSchException("connection is closed by foreign host"),
            JSchException("Session.connect: java.net.SocketException: Connection reset", SocketException("Connection reset")),
            RemoteConnectException("host", JSchException("java.net.ConnectException: Connection refused"))).forEach {
            assertTrue(it.toString(), isRemoteNetworkFailure(it))
        }
        listOf(JSchException("Auth fail"), JSchException("Auth cancel"), JSchException("channel is closed"),
            JSchException("Session.connect: timeout during authentication", SocketTimeoutException()),
            IllegalArgumentException("configuration"), CancellationException("cancelled"),
            hostKeyFailure(JSchChangedHostKeyException::class.java, "connection timed out"), hostKeyFailure(JSchUnknownHostKeyException::class.java, "connection refused"),
            RemoteConnectException("host", hostKeyFailure(JSchChangedHostKeyException::class.java, "mismatch")),
            RemoteConnectException("host", JSchException("Auth fail"), RemotePasswordSignInFailure.REJECTED, "user")).forEach {
            assertFalse(it.toString(), isRemoteNetworkFailure(it))
        }
    }

    @Test fun anyFailureTriesTheNextAddressExceptRefusedSignInUnconfirmedIdentityAndCancellation() {
        listOf(ConnectException("refused"), JSchException("connection is closed by foreign host"), JSchException("channel is closed"),
            JSchException("Session.connect: timeout during authentication", SocketTimeoutException()),
            JSchException("invalid server's version string"), IllegalArgumentException("bad address"),
            RemoteConnectException("host", hostKeyFailure(JSchChangedHostKeyException::class.java, "mismatch"))).forEach {
            assertTrue(it.toString(), shouldTryNextRemoteAddress(it))
        }
        listOf(JSchException("Auth fail"), JSchException("Auth cancel"), CancellationException("cancelled"), InterruptedException(),
            hostKeyFailure(JSchUnknownHostKeyException::class.java, "untrusted"),
            RemoteConnectException("host", JSchException("Auth fail"), RemotePasswordSignInFailure.REJECTED, "user")).forEach {
            assertFalse(it.toString(), shouldTryNextRemoteAddress(it))
        }
    }

    @Test fun fallbackUsesProvidedOrderStopsAtSuccessAndReturnsFirstFailureIfAllFail() = runBlocking {
        val attempted = mutableListOf<String>()
        val first = ConnectException("first")
        val result = tryRemoteAddresses(listOf("last", "main", "alternate")) {
            attempted += it
            if (it == "last") throw first
            "session"
        }
        assertEquals("session", result)
        assertEquals(listOf("last", "main"), attempted)
        val failure = runCatching {
            tryRemoteAddresses(listOf("last", "main")) { if (it == "last") throw first else throw UnknownHostException("second") }
        }.exceptionOrNull()
        assertSame(first, failure)
    }

    @Test fun anotherMachinesKeyAtOneAddressIsReportedOnlyWhenNoAddressFailedOtherwise() = runBlocking {
        val changed = RemoteConnectException("lan", hostKeyFailure(JSchChangedHostKeyException::class.java, "mismatch"))
        val timeout = SocketTimeoutException("tailscale")
        assertSame(timeout, runCatching {
            tryRemoteAddresses(listOf("lan", "tailscale")) { if (it == "lan") throw changed else throw timeout }
        }.exceptionOrNull())
        assertEquals("session", tryRemoteAddresses(listOf("lan", "tailscale")) { if (it == "lan") throw changed else "session" })
        assertSame(changed, runCatching { tryRemoteAddresses(listOf("lan")) { throw changed } }.exceptionOrNull())
    }

    @Test fun refusedSignInUnconfirmedIdentityAndCancellationStopImmediatelyEvenAfterNetworkFailure() = runBlocking {
        listOf(hostKeyFailure(JSchUnknownHostKeyException::class.java, "untrusted"),
            RemoteConnectException("main", JSchException("Auth fail"), RemotePasswordSignInFailure.NOT_OFFERED, "user"),
            CancellationException("cancelled")).forEach { failure ->
            val attempted = mutableListOf<String>()
            val actual = runCatching {
                tryRemoteAddresses(listOf("last", "main", "alternate")) {
                    attempted += it
                    if (it == "last") throw ConnectException("refused") else throw failure
                }
            }.exceptionOrNull()
            assertSame(failure, actual)
            assertEquals(listOf("last", "main"), attempted)
        }
    }

    /** A proxy or VPN app on the phone answers for an address it cannot reach, then hangs up. */
    @Test fun anAddressThatAcceptsAndHangsUpMovesOnToTheNext() = runBlocking {
        ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                while (true) runCatching { server.accept().close() }.getOrElse { break }
            }
            val attempted = mutableListOf<Int>()
            val result = tryRemoteAddresses(listOf(server.localPort, 0)) { port ->
                attempted += port
                if (port == 0) "tailscale" else NativeSshWorkspaceTransport.discoverHostKey("127.0.0.1", port, 2_000).sha256Fingerprint
            }
            assertEquals("tailscale", result)
            assertEquals(listOf(server.localPort, 0), attempted)
            val failure = runCatching { NativeSshWorkspaceTransport.discoverHostKey("127.0.0.1", server.localPort, 2_000) }.exceptionOrNull()
            assertTrue(failure.toString(), failure != null && isRemoteNetworkFailure(failure))
        }
    }

    private suspend fun slow(millis: Long, result: String): String { kotlinx.coroutines.delay(millis); return result }

    @Test fun raceStartsTheNextAddressAfterTheStaggerAndClosesALateLoser() = runBlocking {
        val started = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val closed = java.util.concurrent.CopyOnWriteArrayList<String>()
        val t0 = System.nanoTime()
        val result = raceRemoteAddresses(listOf("slow", "fast"), staggerMillis = 100L, close = { closed += it }) { address ->
            started[address] = (System.nanoTime() - t0) / 1_000_000
            if (address == "slow") slow(400, "slow") else slow(10, "fast")
        }
        assertEquals("fast", result)
        assertTrue("second address started after the stagger: ${started["fast"]}", started["fast"]!! in 90..300)
        // The slow one was cancelled before it could finish: nothing to close, and nothing was left running.
        kotlinx.coroutines.delay(500)
        assertEquals(emptyList<String>(), closed.toList())
    }

    @Test fun raceReleasesAResultThatArrivesAfterTheWinner() = runBlocking {
        val closed = java.util.concurrent.CopyOnWriteArrayList<String>()
        // Both finish together; whichever loses must still be closed rather than leaked.
        val result = raceRemoteAddresses(listOf("a", "b"), staggerMillis = 0L, close = { closed += it }) { address ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { kotlinx.coroutines.delay(50) }
            address
        }
        assertTrue(result == "a" || result == "b")
        assertEquals(listOf(if (result == "a") "b" else "a"), closed.toList())
    }

    @Test fun raceStaggersEachAddressFromThePreviousOne() = runBlocking {
        val started = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val t0 = System.nanoTime()
        val result = raceRemoteAddresses(listOf("a", "b", "c"), staggerMillis = 150L, close = { }) { address ->
            started[address] = (System.nanoTime() - t0) / 1_000_000
            if (address == "c") "c" else slow(2_000, address)
        }
        assertEquals("c", result)
        assertTrue("b after one stagger: ${started["b"]}", started["b"]!! in 130..400)
        assertTrue("c after two staggers, not one: ${started["c"]}", started["c"]!! >= 270)
    }

    @Test fun raceMovesOnAtOnceWhenTheFirstAddressFails() = runBlocking {
        val t0 = System.nanoTime()
        val result = raceRemoteAddresses(listOf("down", "up"), staggerMillis = 2_000L, close = { }) { address ->
            if (address == "down") throw ConnectException("refused") else "up"
        }
        assertEquals("up", result)
        assertTrue("did not wait for the stagger", (System.nanoTime() - t0) / 1_000_000 < 1_000)
    }

    @Test fun raceStopsAtOnceOnAFailureThatMustNotBeRetried() = runBlocking {
        val failure = hostKeyFailure(JSchUnknownHostKeyException::class.java, "untrusted")
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val actual = runCatching {
            raceRemoteAddresses(listOf("slow", "refused"), staggerMillis = 0L, close = { }) { address ->
                if (address == "refused") throw failure
                try { slow(5_000, "slow") } catch (e: CancellationException) { cancelled.set(true); throw e }
            }
        }.exceptionOrNull()
        assertSame(failure, actual)
        assertTrue(cancelled.get())
    }

    @Test fun raceReportsTheSameErrorAsSequentialFallbackWhenEveryAddressFails() = runBlocking {
        val changed = RemoteConnectException("lan", hostKeyFailure(JSchChangedHostKeyException::class.java, "mismatch"))
        val timeout = SocketTimeoutException("tailscale")
        val actual = runCatching {
            raceRemoteAddresses(listOf("lan", "tailscale"), staggerMillis = 10L, close = { }) { address ->
                if (address == "lan") throw changed else throw timeout
            }
        }.exceptionOrNull()
        assertSame(timeout, actual)
        val onlyChanged = runCatching {
            raceRemoteAddresses(listOf("lan", "lan2"), staggerMillis = 10L, close = { }) { throw changed }
        }.exceptionOrNull()
        assertSame(changed, onlyChanged)
    }

    @Test fun raceThrowsIoExceptionInsteadOfNoSuchElementWhenAttemptsCancelInternally() = runBlocking {
        val actual = runCatching {
            raceRemoteAddresses(listOf("a", "b"), staggerMillis = 0L, close = { }) {
                throw CancellationException("internal attempt cancel")
            }
        }.exceptionOrNull()
        assertTrue("expected IOException, got $actual", actual is java.io.IOException)
    }
}
