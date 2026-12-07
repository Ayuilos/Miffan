package me.rerere.workspace

import com.jcraft.jsch.JSchException
import com.jcraft.jsch.JSchHostKeyException
import com.jcraft.jsch.JSchUnknownHostKeyException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Whether [error] means the server was never reached. A proxy or VPN app on the phone may accept
 * the connection itself and close it once its own dial fails, so an early close counts too.
 */
fun isRemoteNetworkFailure(error: Throwable): Boolean {
    val causes = generateSequence(error) { it.cause }.take(32).toList()
    if (causes.any { it is CancellationException || it is InterruptedException || it is JSchHostKeyException ||
            (it is RemoteConnectException && it.passwordSignIn != null) ||
            (it is JSchException && it.message.orEmpty().contains("auth", ignoreCase = true)) }) return false
    return causes.any {
        it is UnknownHostException || it is ConnectException || it is NoRouteToHostException ||
            it is SocketTimeoutException || ((it is JSchException || it is SocketException) &&
            it.message.orEmpty().lowercase(Locale.ROOT).let { message ->
                listOf("connection refused", "connect timed out", "connection timed out", "timeout: socket is not established",
                    "no route to host", "network is unreachable", "network unreachable", "unknownhostexception",
                    "connection is closed by foreign host", "connection reset", "end of io stream read")
                    .any(message::contains)
            })
    }
}

/**
 * Any failure at one address of a pinned computer may try the next one, since the user's network
 * decides which address works. Only a refused sign-in (the pinned computer itself answered) and a
 * computer with no confirmed identity, which every address shares, stop the attempt.
 */
fun shouldTryNextRemoteAddress(error: Throwable): Boolean {
    val causes = generateSequence(error) { it.cause }.take(32).toList()
    return causes.none { it is CancellationException || it is InterruptedException || it is JSchUnknownHostKeyException ||
        (it is RemoteConnectException && it.passwordSignIn != null) || isRemoteKeyAuthenticationRefused(it) }
}

private fun Throwable.isHostKeyFailure(): Boolean =
    generateSequence(this) { it.cause }.take(32).any { it is JSchHostKeyException }

/**
 * Keeps the original exception object, including identity and password-sign-in details. When every
 * address fails, a different key at one of them (another machine on today's network reusing a LAN
 * address) is reported only if no address failed some other way.
 */
suspend fun <A, T> tryRemoteAddresses(addresses: List<A>, connect: suspend (A) -> T): T {
    require(addresses.isNotEmpty())
    val failures = mutableListOf<Exception>()
    for (address in addresses) {
        try {
            return connect(address)
        } catch (error: Exception) {
            if (!shouldTryNextRemoteAddress(error)) throw error
            failures += error
        }
    }
    throw failures.firstOrNull { !it.isHostKeyFailure() } ?: failures.first()
}

/**
 * [tryRemoteAddresses] with the next address started [staggerMillis] after the previous one, or as
 * soon as the previous one fails, instead of only after it fails (a dead address otherwise costs its
 * whole connect timeout before a working one is tried). The first attempt to succeed wins; the others
 * are cancelled, and a result that arrives meanwhile is released with [close]. A failure that must not
 * be retried elsewhere (see [shouldTryNextRemoteAddress]) ends the race at once, and when every address
 * fails the same error is reported as [tryRemoteAddresses] would.
 */
@OptIn(ExperimentalCoroutinesApi::class)
suspend fun <A, T> raceRemoteAddresses(
    addresses: List<A>,
    staggerMillis: Long = 250L,
    close: suspend (T) -> Unit,
    connect: suspend (A) -> T,
): T {
    require(addresses.isNotEmpty())
    if (addresses.size == 1) return connect(addresses[0])
    return coroutineScope {
        val failures = arrayOfNulls<Exception>(addresses.size)
        val settled = List(addresses.size) { CompletableDeferred<Unit>() }
        // started[i]: address i's attempt has begun; the next one's stagger counts from there.
        val started = List(addresses.size) { CompletableDeferred<Unit>() }
        val winner = CompletableDeferred<T>()
        val fatal = CompletableDeferred<Exception>()
        val attempts = addresses.mapIndexed { index, address ->
            async {
                try {
                    if (index > 0) {
                        started[index - 1].await()
                        // Real time, whatever dispatcher (or test scheduler) runs the caller: the stagger is network patience.
                        withContext(Dispatchers.Default) { withTimeoutOrNull(staggerMillis) { settled[index - 1].await() } }
                    }
                    // The race may be over by the time this address's turn comes (an earlier one won, or failed
                    // in a way that stops the search): then it is not tried at all.
                    if (winner.isCompleted || fatal.isCompleted) return@async
                    started[index].complete(Unit)
                    val result = connect(address)
                    if (!winner.complete(result)) withContext(NonCancellable) { close(result) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (shouldTryNextRemoteAddress(error)) failures[index] = error else fatal.complete(error)
                } finally {
                    started[index].complete(Unit)
                    settled[index].complete(Unit)
                }
            }
        }
        val everyone = async { attempts.joinAll() }
        var taken = false
        try {
            val won = select<Boolean> {
                winner.onAwait { true }
                fatal.onAwait { false }
                everyone.onAwait { false }
            }
            if (won) {
                taken = true
                return@coroutineScope winner.getCompleted()
            }
        } finally {
            attempts.forEach { it.cancel() }
            everyone.cancel()
            withContext(NonCancellable) {
                attempts.joinAll()
                // A result that arrived after the race ended in failure or cancellation is released.
                if (!taken && winner.isCompleted) close(winner.getCompleted())
            }
        }
        if (fatal.isCompleted) throw fatal.getCompleted()
        val collected = failures.filterNotNull()
        throw collected.firstOrNull { !it.isHostKeyFailure() }
            ?: collected.firstOrNull()
            ?: IOException("All remote address attempts timed out or failed")
    }
}
