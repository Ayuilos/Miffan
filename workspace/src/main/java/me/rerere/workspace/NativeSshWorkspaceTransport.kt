package me.rerere.workspace

import com.jcraft.jsch.ChannelDirectStreamLocal
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.ChannelWindow
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.PushbackInputStream
import java.nio.charset.StandardCharsets
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Credentials are supplied by the caller when a session opens; do not persist them in this module. */
sealed interface RemoteAuthentication {
    data class Password(val value: String) : RemoteAuthentication {
        override fun toString(): String = "Password([redacted])"
    }
    /** [filePath] is for local integration harnesses; Android persists only in-memory keys. */
    data class PrivateKey(val pem: String, val passphrase: String? = null, val filePath: String? = null) : RemoteAuthentication {
        override fun toString(): String = "PrivateKey([redacted])"
    }
}

data class RemoteHostConfig(
    val host: String,
    val port: Int = 22,
    val username: String,
    val authentication: RemoteAuthentication,
    val trustedHostKeySha256: String,
    val remoteRoot: String,
) {
    init {
        require(host.isNotBlank() && host.none { it.isWhitespace() || it == '\u0000' }) {
            "Invalid SSH host"
        }
        require(port in 1..65535) { "Invalid SSH port" }
        require(username.isNotBlank() && username.none { it == '\u0000' || it == '\n' }) {
            "Invalid SSH username"
        }
        require(trustedHostKeySha256.matches(Regex("SHA256:[A-Za-z0-9+/]{43}"))) {
            "A confirmed SHA-256 host key fingerprint is required"
        }
        RemoteWorkspacePath(remoteRoot)
    }
}

data class RemoteHostKey(val algorithm: String, val sha256Fingerprint: String)

/**
 * The SSH connection to [host] could not be set up. Still a [JSchException] with the same message,
 * so existing checks keep working; the address lets the UI explain e.g. a Tailscale timeout.
 */
class RemoteConnectException(
    val host: String,
    cause: JSchException,
    /** Set when a password sign-in failed authentication; null for every other failure. */
    val passwordSignIn: RemotePasswordSignInFailure? = null,
    /** The account that tried to sign in, when the failure was authentication. */
    val username: String? = null,
) : JSchException(cause.message, cause)

enum class RemotePasswordSignInFailure {
    /** The server never asked for a password: it only allows other methods, usually keys. */
    NOT_OFFERED,
    /** The server asked and refused the password (or the username). */
    REJECTED,
}

/**
 * Answers the server's password requests, by the "password" method or a keyboard-interactive
 * password prompt, at most once per connection so a wrong password costs one attempt. Other
 * keyboard-interactive prompts (one-time codes and the like) are never sent the password.
 *
 * Declining a keyboard-interactive round still makes JSch send empty answers, which a server counts
 * as another failed attempt, so such rounds abort the connection with [PasswordSignInStopped]
 * instead. Declining the "password" method sends nothing.
 */
private class PasswordSignInStopped(val failure: RemotePasswordSignInFailure) : RuntimeException("Auth fail")

private class PasswordAnswer(private val password: String) : UserInfo, UIKeyboardInteractive {
    @Volatile var asked = false
        private set

    private fun take(): Boolean = if (asked) false else true.also { asked = true }

    override fun getPassphrase(): String? = null
    override fun getPassword(): String = password
    override fun promptPassword(message: String?): Boolean = take()
    override fun promptPassphrase(message: String?): Boolean = false
    override fun promptYesNo(message: String?): Boolean = false
    override fun showMessage(message: String?) = Unit

    override fun promptKeyboardInteractive(
        destination: String?, name: String?, instruction: String?, prompt: Array<String>, echo: BooleanArray,
    ): Array<String> = when {
        // An empty round carries only instructions; answering it is not an attempt.
        prompt.isEmpty() -> emptyArray()
        prompt.size == 1 && !echo[0] && isPasswordPrompt(prompt[0]) && take() -> arrayOf(password)
        else -> throw PasswordSignInStopped(if (asked) RemotePasswordSignInFailure.REJECTED else RemotePasswordSignInFailure.NOT_OFFERED)
    }

    private fun isPasswordPrompt(text: String): Boolean =
        listOf("password", "passwort", "mot de passe", "contraseña", "пароль", "密码", "密碼", "パスワード", "암호", "비밀번호")
            .any { text.contains(it, ignoreCase = true) }
}

/** SSH authentication succeeded, but the selected project directory cannot be used. */
class RemoteWorkspaceDirectoryException(cause: Throwable) :
    IllegalStateException("Remote workspace directory is inaccessible", cause)

/** The computer stopped answering on a connection that still looked open; it has been closed. */
class RemoteConnectionStalledException : java.net.SocketTimeoutException("The computer stopped answering on this connection")

/**
 * Direct Java SSH/SFTP transport. [discoverHostKey] is for a UI confirmation flow: its result is
 * untrusted until the user compares it with a separately obtained server fingerprint.
 */
object NativeSshWorkspaceTransport {
    /** One key-only handshake, with ephemeral host-key acceptance and no SFTP or trust writes. */
    fun checkKeySignIn(
        host: String, port: Int, username: String, authentication: RemoteAuthentication.PrivateKey,
        timeoutMillis: Int = 6_000,
    ): KeySignInCheck {
        require(host.isNotBlank() && port in 1..65535 && username.isNotBlank() && timeoutMillis > 0)
        val jsch = JSch().apply {
            hostKeyRepository = FingerprintHostKeyRepository(null, acceptUntrusted = true)
            if (authentication.filePath != null) addIdentity(authentication.filePath)
            else addIdentity("miffan-key-probe", authentication.pem.toByteArray(StandardCharsets.UTF_8),
                null, authentication.passphrase?.toByteArray(StandardCharsets.UTF_8))
        }
        val session = jsch.getSession(username, host, port)
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("PreferredAuthentications", "publickey")
        session.timeout = timeoutMillis
        val expired = AtomicBoolean(false)
        val deadline = Timer("miffan-key-probe", true)
        deadline.schedule(object : TimerTask() {
            override fun run() { expired.set(true); session.disconnect() }
        }, timeoutMillis.toLong())
        return try {
            session.connect(timeoutMillis)
            if (expired.get()) KeySignInCheck.UNREACHABLE else KeySignInCheck.ACCEPTED
        } catch (error: JSchException) {
            when {
                expired.get() -> KeySignInCheck.UNREACHABLE
                isRemoteKeyAuthenticationRefused(error) -> KeySignInCheck.REFUSED
                isRemoteNetworkFailure(error) -> KeySignInCheck.UNREACHABLE
                else -> throw error
            }
        } finally {
            deadline.cancel()
            session.disconnect()
        }
    }

    fun discoverHostKey(
        host: String, port: Int = 22, timeoutMillis: Int = 10_000,
        socketFactory: SocketFactory? = null,
        jschSocketFactory: com.jcraft.jsch.SocketFactory? = null,
    ): RemoteHostKey {
        require(host.isNotBlank() && port in 1..65535 && timeoutMillis > 0)
        val repository = FingerprintHostKeyRepository(null)
        val jsch = JSch().apply { hostKeyRepository = repository }
        val session = jsch.getSession("miffan-host-key-discovery", host, port)
        (jschSocketFactory ?: socketFactory?.let { factory ->
            object : com.jcraft.jsch.SocketFactory {
                override fun createSocket(host: String, port: Int): Socket {
                    val socket = factory.createSocket()
                    try {
                        socket.connect(InetSocketAddress(host, port), timeoutMillis)
                        return socket
                    } catch (error: Throwable) {
                        runCatching { socket.close() }
                        throw error
                    }
                }
                override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
                override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
            }
        })?.let(session::setSocketFactory)
        session.timeout = timeoutMillis
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("PreferredAuthentications", "none")
        var failure: JSchException? = null
        try {
            session.connect(timeoutMillis)
        } catch (error: JSchException) {
            // Strict checking intentionally rejects the untrusted key before authentication.
            failure = error
        } finally {
            session.disconnect()
        }
        // No key seen means the server was never reached; report why rather than a missing key.
        return repository.seenKey ?: throw failure?.let { RemoteConnectException(host, it) }
            ?: IllegalStateException("Server did not present an SSH host key")
    }

    /**
     * [socketFactory] replaces the TCP connection, for example with a relay session. With
     * [keepAlive] false, SSH sends no keepalives and has no read timeout once connected: the relay
     * socket checks liveness itself, and any SSH packet would wake the relay's state.
     *
     * [fewerRoundTrips] is for slow paths such as a relay: key sign-in skips JSch's `none` request
     * and its unsigned public-key query (two round trips). [sameHostAs], an open session to the same
     * computer, supplies its platform and home directory, so a session rooted at "/" (for example a
     * relay's screen channel) skips the SFTP check of its root (about six round trips).
     */
    fun open(
        config: RemoteHostConfig,
        timeoutMillis: Int = 10_000,
        sftpIdleTimeoutMillis: Long = 60_000,
        socketFactory: com.jcraft.jsch.SocketFactory? = null,
        keepAlive: Boolean = true,
        route: () -> RemoteRoute = { RemoteRoute.Direct },
        fewerRoundTrips: Boolean = false,
        sameHostAs: RemoteWorkspaceSession? = null,
    ): RemoteWorkspaceSession {
        require(sftpIdleTimeoutMillis > 0)
        require(timeoutMillis > 0)
        val jsch = JSch().apply {
            hostKeyRepository = FingerprintHostKeyRepository(config.trustedHostKeySha256)
        }
        when (val auth = config.authentication) {
            is RemoteAuthentication.PrivateKey -> {
                if (auth.filePath != null) jsch.addIdentity(auth.filePath) else {
                    require(auth.pem.isNotBlank()) { "Private key is empty" }
                    jsch.addIdentity(
                        "miffan-remote-key",
                        auth.pem.toByteArray(StandardCharsets.UTF_8),
                        null,
                        auth.passphrase?.toByteArray(StandardCharsets.UTF_8),
                    )
                }
            }
            is RemoteAuthentication.Password -> require(auth.value.isNotEmpty()) { "Password is empty" }
        }
        val session = jsch.getSession(config.username, config.host, config.port)
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig(
            "PreferredAuthentications",
            when (config.authentication) {
                is RemoteAuthentication.Password -> "password,keyboard-interactive"
                is RemoteAuthentication.PrivateKey -> "publickey"
            },
        )
        if (fewerRoundTrips && config.authentication is RemoteAuthentication.PrivateKey) {
            session.setConfig("enable_auth_none", "no")
            session.setConfig("enable_pubkey_auth_query", "no")
        }
        // Not setPassword: the answer object tells whether the server asked for a password at all.
        val passwordAnswer = (config.authentication as? RemoteAuthentication.Password)?.let { PasswordAnswer(it.value) }
        passwordAnswer?.let(session::setUserInfo)
        socketFactory?.let(session::setSocketFactory)
        // Never set JSch's max_input_buffer_size above its 32 KiB default: JSch 2.28.7's resizable
        // Channel$MyPipedInputStream.checkSpace(int) silently drops wrapped bytes [0..out-1] when
        // the circular buffer fills at in == out > 0 and grows. High-throughput channels attach a
        // fixed-capacity ChannelBytePipe via channel.setOutputStream instead.
        session.timeout = 60_000
        if (keepAlive) session.setServerAliveInterval(10_000)
        try {
            session.connect(timeoutMillis)
            if (!keepAlive) session.timeout = 0
        } catch (error: Throwable) {
            session.disconnect()
            if (error is PasswordSignInStopped) throw RemoteConnectException(config.host, JSchException("Auth fail", error),
                error.failure, config.username)
            if (error !is JSchException) throw error
            // JSch reports both as "Auth fail" or, after a declined second prompt, "Auth cancel".
            val authFailed = error.message?.startsWith("Auth ") == true
            throw RemoteConnectException(config.host, error, passwordSignIn = passwordAnswer?.takeIf { authFailed }?.let {
                if (it.asked) RemotePasswordSignInFailure.REJECTED else RemotePasswordSignInFailure.NOT_OFFERED
            }, username = config.username.takeIf { authFailed })
        }
        return try {
            RemoteWorkspaceSession(session, RemoteWorkspacePath(config.remoteRoot), timeoutMillis, sftpIdleTimeoutMillis, route())
                .also { workspace ->
                    if (sameHostAs != null && sameHostAs.isConnected &&
                        (config.remoteRoot == "/" || sameHostAs.matchesRoot(config.remoteRoot))
                    ) {
                        workspace.adoptHost(sameHostAs, adoptPaths = config.remoteRoot != "/")
                        return@also
                    }
                    try {
                        workspace.verifyRoot()
                    } catch (error: SftpException) {
                        if (error.id == ChannelSftp.SSH_FX_NO_SUCH_FILE ||
                            error.id == ChannelSftp.SSH_FX_PERMISSION_DENIED
                        ) throw RemoteWorkspaceDirectoryException(error)
                        throw error
                    } catch (error: IllegalArgumentException) {
                        throw RemoteWorkspaceDirectoryException(error)
                    }
                }
        } catch (error: Throwable) {
            session.disconnect()
            throw error
        }
    }
}

/** How an SSH session reaches the computer. */
sealed interface RemoteRoute {
    data object Direct : RemoteRoute

    /** Through a relay; [socket] holds the session's policy and usage from the relay's `ready`. */
    data class Relay(
        val endpoint: me.rerere.workspace.relay.RelayEndpoint,
        val hostId: String,
        val socket: me.rerere.workspace.relay.RelaySocket,
    ) : RemoteRoute

    /** Over a NAT-punched, mTLS-pinned host-level P2P QUIC tunnel negotiated via `ch=p2p`. */
    data class P2pQuic(
        val endpoint: me.rerere.workspace.relay.RelayEndpoint,
        val hostId: String,
        val ready: me.rerere.workspace.relay.RelayReady,
        val tunnel: me.rerere.workspace.relay.RelayP2pQuicTunnel,
    ) : RemoteRoute
}

class RemoteWorkspaceSession internal constructor(
    private val session: Session,
    private var paths: RemoteWorkspacePath,
    private val channelTimeoutMillis: Int,
    private val sftpIdleTimeoutMillis: Long,
    /** Direct, or the relay this session runs through. */
    val route: RemoteRoute = RemoteRoute.Direct,
) : Closeable, RemoteWorkspaceFiles {
    private val closed = AtomicBoolean(false)
    private val activeChannels = ConcurrentHashMap<Thread, Channel>()
    /** Open terminals and process/forwarded streams, which may need the session kept alive. */
    private val longLived: MutableSet<LongLivedChannel> = ConcurrentHashMap.newKeySet()
    private val idleKeepAlive = (route as? RemoteRoute.Relay)?.let { relay -> scheduleRelayKeepAlive(relay) }

    /** A channel that outlives one call: whether it needs the session kept open right now. */
    internal interface LongLivedChannel {
        fun wantsKeepAlive(nowNanos: Long): Boolean
    }

    internal fun track(channel: LongLivedChannel) { longLived += channel }
    internal fun untrack(channel: LongLivedChannel) { longLived -= channel }

    /**
     * Whether something is in progress that a relay's idle close would cut off: a running command
     * or file operation, an open process or forwarded stream (a screen's cua-driver, Windows' `clip
     * serve`, an MCP process), or a terminal typed in recently. An idle connection is not busy.
     */
    internal fun busy(nowNanos: Long = System.nanoTime()): Boolean =
        activeChannels.isNotEmpty() || longLived.any { it.wantsKeepAlive(nowNanos) }

    /**
     * A relay closes a session after `idleTimeoutS` without SSH bytes (PROTOCOL §5.3), and relay
     * sessions run without SSH keepalives (§5.4). While [busy], one SSH keepalive goes out shortly
     * before that deadline; an idle connection is left to close.
     */
    private fun scheduleRelayKeepAlive(relay: RemoteRoute.Relay): java.util.concurrent.ScheduledFuture<*>? {
        val limitMillis = relay.socket.ready.policy.limits.idleTimeoutS * 1000L
        if (limitMillis <= 0) return null
        val sendAfter = if (limitMillis > 60_000) limitMillis - 30_000 else limitMillis / 2
        val period = minOf(RELAY_KEEPALIVE_CHECK_MILLIS, maxOf(1_000L, sendAfter / 3))
        return relayKeepAliveScheduler.scheduleWithFixedDelay({
            if (closed.get() || !session.isConnected) return@scheduleWithFixedDelay
            if (relay.socket.binaryQuietMillis() >= sendAfter && busy()) runCatching { session.sendKeepAliveMsg() }
        }, period, period, java.util.concurrent.TimeUnit.MILLISECONDS)
    }
    /** Working directories that passed [requireDirectoryPath], with when (System.nanoTime). */
    private val verifiedDirectories = ConcurrentHashMap<String, Long>()
    private val operation = ThreadLocal<OperationHandle?>()

    /**
     * The SFTP channel kept open between file operations (opening one costs several round trips, which a
     * relay makes slow). One operation uses it at a time; a second one meanwhile gets a channel of its
     * own, so a stalled call never holds the others up. A channel that an operation left in doubt
     * (timeout, cancel, any error) is closed, never reused.
     */
    @Volatile private var cachedSftp: ChannelSftp? = null
    private val sftpBusy = AtomicBoolean(false)
    private val execExportUnsupported = AtomicBoolean(false)
    private val gzipExportUnsupported = AtomicBoolean(false)

    class OperationHandle internal constructor() {
        private val lock = Any()
        private var channel: Channel? = null
        private var cancelled = false

        internal fun install(next: Channel) = synchronized(lock) {
            if (cancelled) {
                next.disconnect()
                throw java.io.InterruptedIOException("Remote operation cancelled")
            }
            channel = next
        }

        internal fun release(current: Channel) = synchronized(lock) {
            if (channel === current) channel = null
        }

        internal fun isCancelled(): Boolean = synchronized(lock) { cancelled }

        fun cancel() = synchronized(lock) {
            cancelled = true
            channel?.disconnect()
        }
    }

    fun newOperation(): OperationHandle = OperationHandle()

    fun <T> withOperation(handle: OperationHandle, block: () -> T): T {
        operation.set(handle)
        try { return block() } finally { operation.remove() }
    }

    val isConnected: Boolean get() = !closed.get() && session.isConnected

    /** Why the relay ended this session (`idle`, `quota_exhausted`…), once it has; null for a direct one. */
    val relayClose: me.rerere.workspace.relay.RelaySessionClosedException?
        get() = (route as? RemoteRoute.Relay)?.socket?.closedByRelay
    override val resolvedRoot: String get() = paths.root
    var platform: RemotePlatform = RemotePlatform.POSIX
        private set
    var homeDirectory: String = "/"
        private set
    val supportsInteractiveTerminal: Boolean get() = platform.supportsInteractiveTerminal

    internal fun matchesRoot(requestedRoot: String): Boolean = paths.matches(requestedRoot)

    /** Takes [other]'s platform and home: the same computer, already checked on that session. */
    internal fun adoptHost(other: RemoteWorkspaceSession, adoptPaths: Boolean = false) {
        platform = other.platform
        homeDirectory = other.homeDirectory
        if (adoptPaths) paths = other.paths
    }

    internal fun verifyRoot() = withSftp { sftp, _ ->
        homeDirectory = sftp.realpath(".")
        platform = RemotePlatform.detect(homeDirectory)
        // A selected root may itself be reached through a host symlink (for example macOS /var).
        // Resolve it once; all subsequent file paths still reject links below the selected root.
        paths = RemoteWorkspacePath(resolveSelectedRoot(sftp, paths.root), aliasRoot = paths.root)
        requireDirectoryPath(sftp, paths.root)
        // The first command usually runs in the root: it needs no second check right after this one.
        verifiedDirectories[paths.root] = System.nanoTime()
    }

    private fun resolveSelectedRoot(sftp: ChannelSftp, root: String): String {
        val remaining = java.util.ArrayDeque(root.split('/').filter { it.isNotEmpty() })
        val resolved = ArrayList<String>()
        var links = 0
        while (remaining.isNotEmpty()) {
            when (val segment = remaining.removeFirst()) {
                ".", "" -> continue
                ".." -> {
                    require(resolved.isNotEmpty()) { "Remote root symlink escapes filesystem root" }
                    resolved.removeAt(resolved.lastIndex)
                }
                else -> {
                    val candidate = "/" + (resolved + segment).joinToString("/")
                    val attrs = sftp.lstat(candidate)
                    if (attrs.isLink) {
                        require(++links <= 20) { "Too many symbolic links in remote workspace root" }
                        val target = sftp.readlink(candidate)
                        if (target.startsWith('/')) resolved.clear()
                        target.split('/').asReversed().forEach(remaining::addFirst)
                    } else {
                        require(attrs.isDir || remaining.isEmpty()) {
                            "Remote workspace root parent is not a directory: $candidate"
                        }
                        resolved += segment
                    }
                }
            }
        }
        return if (resolved.isEmpty()) "/" else "/" + resolved.joinToString("/")
    }

    /**
     * Executes in the selected remote directory. A timeout closes the SSH channel; SSH does not
     * guarantee that the remote process is terminated when its channel is closed.
     */
    override fun execute(
        command: String,
        workingDirectory: String,
        timeoutMillis: Long,
        maxOutputBytes: Int,
        stdin: InputStream?,
    ): WorkspaceCommandResult {
        require(timeoutMillis > 0 && maxOutputBytes > 0)
        val directory = if (platform == RemotePlatform.WINDOWS) WindowsRemotePath.workingDirectory(paths.root,
                // A session without a workspace is rooted at "/", which is no Windows directory: start at home.
                workingDirectory.ifEmpty { if (paths.root == "/") homeDirectory else workingDirectory })
            else paths.absolute(workingDirectory, allowRoot = true)
        // Each check opens a file channel (several round trips; a relay makes each one slow), so a
        // directory that passed recently is not checked again on this session.
        val now = System.nanoTime()
        if (verifiedDirectories[directory]?.let { now - it < DIRECTORY_CHECK_TTL_NANOS } != true) {
            withSftp { sftp, _ -> requireDirectoryPath(sftp, directory) }
            verifiedDirectories[directory] = now
        }
        checkOpen()
        val budget = AtomicInteger(maxOutputBytes)
        // JSch closes the output stream when the command's output ends.
        val outputEnded = java.util.concurrent.CountDownLatch(1)
        val stdout = LimitedOutputStream(budget) { outputEnded.countDown() }
        val stderr = LimitedOutputStream(budget)
        val channel = session.openChannel("exec") as ChannelExec
        register(channel)
        var timedOut = false
        val result: WorkspaceCommandResult
        try {
            val request = RemoteShell.request(platform, directory, command, stdin)
            channel.setCommand(request.command)
            channel.setOutputStream(stdout)
            channel.setErrStream(stderr)
            channel.setInputStream(request.stdin)
            channel.connect(channelTimeoutMillis)
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
            var settleSpins = 0
            while (!channel.isClosed) {
                val remainMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainMs <= 0L) {
                    timedOut = true
                    break
                }
                if (outputEnded.count > 0L) {
                    // Woken by the output ending, not by a 20 ms poll.
                    outputEnded.await(minOf(remainMs, 20L), java.util.concurrent.TimeUnit.MILLISECONDS)
                } else {
                    // The output ended; the channel's close and exit status normally follow at once.
                    Thread.sleep(if (++settleSpins <= 20) 1L else 20L)
                }
            }
            result = WorkspaceCommandResult(
                exitCode = if (timedOut) -1 else channel.exitStatus,
                stdout = if (platform == RemotePlatform.WINDOWS) PowerShellOutput.readable(stdout.text()) else stdout.text(),
                stderr = if (platform == RemotePlatform.WINDOWS) PowerShellOutput.readable(stderr.text()) else stderr.text(),
                timedOut = timedOut,
                truncated = stdout.truncated || stderr.truncated,
            )
        } finally {
            channel.disconnect()
            unregister(channel)
        }
        // A command that outlived its time on a connection the computer no longer answers on was
        // never going to finish: drop the connection so the next attempt opens a fresh one.
        if (timedOut && !answers()) {
            close()
            throw RemoteConnectionStalledException()
        }
        return result
    }

    /**
     * Whether the computer still answers on this connection. A network path can stall one way and
     * deliver nothing more, while the connection still looks open. Any reply counts, even a refusal.
     */
    private fun answers(timeoutMillis: Int = STALL_CHECK_MILLIS): Boolean {
        if (!isConnected) return false
        val probe = try { session.openChannel("exec") as ChannelExec } catch (_: JSchException) { return false }
        val started = System.nanoTime()
        return try {
            probe.setCommand("exit")
            probe.connect(timeoutMillis)
            true
        } catch (_: JSchException) {
            isConnected && (System.nanoTime() - started) / 1_000_000 < timeoutMillis - 500
        } finally {
            probe.disconnect()
        }
    }

    /**
     * Opens a persistent interactive SSH PTY in the selected remote directory. The returned
     * terminal owns only its PTY channel; the caller owns the parent SSH session.
     */
    override fun openTerminal(columns: Int, rows: Int, command: RemoteTerminalCommandSpec?,
        persistentCommands: Boolean): RemoteTerminalSession {
        if (!supportsInteractiveTerminal) throw RemoteTerminalUnsupportedException()
        require(columns in 1..4096 && rows in 1..4096) { "Invalid terminal size" }
        var channel: ChannelExec? = null
        var pipe: ChannelBytePipe? = null
        try {
            val directory = paths.absolute(command?.cwd.orEmpty(), allowRoot = true)
            withSftp { sftp, _ -> requireDirectoryPath(sftp, directory) }
            checkOpen()
            channel = session.openChannel("exec") as ChannelExec
            pipe = ChannelBytePipe(PROCESS_PIPE_BUFFER_BYTES)
            channel.setOutputStream(pipe.output, false)
            register(channel)
            channel.setPty(true)
            channel.setPtyType("xterm-256color", columns, rows, 0, 0)
            channel.setEnv("TERM", "xterm-256color")
            channel.setCommand(
                command?.shellScript(paths.root, platform)
                    ?: RemoteShell.posixTerminal(paths.root, persistentCommands),
            )
            val input = pipe.input
            val output = channel.outputStream
            channel.connect(channelTimeoutMillis)
            unregister(channel)
            return RemoteTerminalSession(this, channel, input, output).also(::track)
        } catch (error: Throwable) {
            pipe?.closeInput()
            runCatching { channel?.disconnect() }
            channel?.let(::unregister)
            throw error
        }
    }

    /**
     * Opens a direct-tcpip stream to [port] on the remote host's loopback interface. Nothing
     * listens on the device, so other local apps cannot reach the forwarded service.
     */
    fun openLoopbackStream(port: Int, timeoutMillis: Int = channelTimeoutMillis): RemoteChannelStream {
        require(port in 1..65535) { "Invalid port" }
        require(timeoutMillis > 0)
        checkOpen()
        val channel = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
        val pipe = ChannelBytePipe(STREAM_PIPE_BUFFER_BYTES)
        val owner = operation.get()
        try {
            channel.setOutputStream(pipe.output, false)
            owner?.install(channel)
            channel.setHost("127.0.0.1")
            channel.setPort(port)
            channel.setOrgIPAddress("127.0.0.1")
            channel.setOrgPort(0)
            ChannelWindow.widen(channel, STREAM_WINDOW_BYTES, STREAM_PACKET_BYTES)
            val input = pipe.input
            val output = channel.outputStream
            channel.connect(timeoutMillis)
            return RemoteChannelStream(this, channel, input, output, null)
        } catch (error: Throwable) {
            pipe.closeInput()
            runCatching { channel.disconnect() }
            throw error
        } finally { owner?.release(channel) }
    }

    /**
     * Opens an OpenSSH direct-streamlocal stream to the Unix socket at [path]. Socket file
     * permissions on the remote host decide who may connect, so a per-user runtime directory
     * keeps other accounts on that machine out.
     */
    fun openUnixSocketStream(path: String): RemoteChannelStream {
        require(path.startsWith("/") && path.none { it == '\u0000' || it == '\n' }) { "Invalid socket path" }
        checkOpen()
        val channel = session.openChannel("direct-streamlocal@openssh.com") as ChannelDirectStreamLocal
        val pipe = ChannelBytePipe(STREAM_PIPE_BUFFER_BYTES)
        try {
            channel.setOutputStream(pipe.output, false)
            channel.setSocketPath(path)
            ChannelWindow.widen(channel, STREAM_WINDOW_BYTES, STREAM_PACKET_BYTES)
            val input = pipe.input
            val output = channel.outputStream
            channel.connect(channelTimeoutMillis)
            return RemoteChannelStream(this, channel, input, output, null)
        } catch (error: Throwable) {
            pipe.closeInput()
            runCatching { channel.disconnect() }
            throw error
        }
    }

    /** Starts [command] without a PTY and exposes its stdio as a byte stream (e.g. MCP stdio). */
    fun openProcess(command: String): RemoteChannelStream {
        checkOpen()
        val channel = session.openChannel("exec") as ChannelExec
        val pipe = ChannelBytePipe(PROCESS_PIPE_BUFFER_BYTES)
        try {
            channel.setOutputStream(pipe.output, false)
            channel.setCommand(if (platform == RemotePlatform.WINDOWS) RemoteShell.windowsProcessCommand else command)
            val input = pipe.input
            val output = channel.outputStream
            val stderr = channel.errStream
            channel.connect(channelTimeoutMillis)
            if (platform == RemotePlatform.WINDOWS) {
                output.write(RemoteShell.windowsFrame(paths.root, command))
                output.flush()
            }
            return RemoteChannelStream(this, channel, input, output, stderr)
        } catch (error: Throwable) {
            pipe.closeInput()
            runCatching { channel.disconnect() }
            throw error
        }
    }

    override fun list(path: String): List<WorkspaceFileEntry> = withSftp { sftp, _ ->
        val directory = paths.absolute(path, allowRoot = true)
        requireDirectoryPath(sftp, directory)
        val entries = ArrayList<ChannelSftp.LsEntry>(MAX_LIST_ENTRIES)
        sftp.ls(directory, ChannelSftp.LsEntrySelector { item ->
            if (item.filename != "." && item.filename != "..") entries += item
            if (entries.size >= MAX_LIST_ENTRIES) ChannelSftp.LsEntrySelector.BREAK
            else ChannelSftp.LsEntrySelector.CONTINUE
        })
        entries.asSequence()
            .filterNot { it.attrs.isLink }
            .mapNotNull { item ->
                if (!item.attrs.isDir && !item.attrs.isReg) return@mapNotNull null
                val relative = paths.relative(path, allowRoot = true)
                entry(if (relative.isEmpty()) item.filename else "$relative/${item.filename}", item.attrs)
            }
            .sortedWith(compareBy<WorkspaceFileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })
            .toList()
    }

    override fun fileSize(path: String): Long = withSftp { sftp, _ ->
        val attrs = requireSafePath(sftp, paths.absolute(path), expectFile = true)
        attrs.size
    }

    override fun readText(path: String, maxBytes: Long): String =
        String(readBytes(path, maxBytes), StandardCharsets.UTF_8)

    override fun readBytes(path: String, maxBytes: Long): ByteArray {
        val output = ByteArrayOutputStream()
        exportFile(path, output, maxBytes)
        return output.toByteArray()
    }

    override fun exportFile(path: String, out: OutputStream, maxBytes: Long) =
        exportFile(path, out, maxBytes, onProgress = null)

    override fun exportFile(
        path: String,
        out: OutputStream,
        maxBytes: Long,
        onProgress: ((FileTransferProgress) -> Unit)?,
    ) {
        require(maxBytes >= 0)
        var fastTarget: Pair<String, Long>? = null
        withSftp { sftp, progress ->
            val absolute = paths.absolute(path)
            val attrs = requireSafePath(sftp, absolute, expectFile = true)
            require(attrs.size <= maxBytes) { "Remote file exceeds read limit" }
            if (platform == RemotePlatform.POSIX &&
                attrs.size >= FAST_STREAM_THRESHOLD_BYTES &&
                !execExportUnsupported.get()
            ) {
                fastTarget = absolute to attrs.size
            } else {
                exportViaSftpChannel(sftp, progress, absolute, attrs.size, out, maxBytes, onProgress)
            }
        }
        val (absolute, totalBytes) = fastTarget ?: return
        if (tryStreamExportPosix(absolute, totalBytes, out, maxBytes, onProgress)) return
        withSftp { sftp, progress ->
            exportViaSftpChannel(sftp, progress, absolute, totalBytes, out, maxBytes, onProgress)
        }
    }

    private fun exportViaSftpChannel(
        sftp: ChannelSftp,
        progress: SftpIdleGuard,
        absolute: String,
        totalBytes: Long,
        out: OutputStream,
        maxBytes: Long,
        onProgress: ((FileTransferProgress) -> Unit)?,
    ) {
        val buffered = BufferedOutputStream(out, EXPORT_BUFFER_BYTES)
        val sink = BoundedProgressOutputStream(
            delegate = buffered,
            maxBytes = maxBytes,
            totalBytes = totalBytes,
            channel = RemoteTransferChannel.SFTP,
            onActivity = progress::touch,
            onProgress = onProgress,
        )
        sink.emitStart()
        try {
            // Passing no SftpProgressMonitor avoids JSch's extra _stat RPC; BoundedProgressOutputStream
            // touches SftpIdleGuard and reports progress directly on every write.
            sftp.get(absolute, sink)
        } catch (error: SftpException) {
            sink.error.get()?.let { throw it }
            throw error
        }
        buffered.flush()
        sink.emitFinished()
    }

    private enum class PosixStreamOutcome { DONE, FALLBACK }

    private fun tryStreamExportPosix(
        absolute: String,
        totalBytes: Long,
        out: OutputStream,
        maxBytes: Long,
        onProgress: ((FileTransferProgress) -> Unit)?,
    ): Boolean {
        if (!isAlreadyCompressedFileName(absolute) && !gzipExportUnsupported.get()) {
            if (streamExportPosixGzip(absolute, totalBytes, out, maxBytes, onProgress) == PosixStreamOutcome.DONE) {
                return true
            }
        }
        return streamExportPosixRaw(absolute, totalBytes, out, maxBytes, onProgress) == PosixStreamOutcome.DONE
    }

    private fun streamExportPosixGzip(
        absolute: String,
        totalBytes: Long,
        out: OutputStream,
        maxBytes: Long,
        onProgress: ((FileTransferProgress) -> Unit)?,
    ): PosixStreamOutcome {
        checkOpen()
        val quoted = RemoteShell.quote(absolute)
        val command = "test ! -L $quoted && test -f $quoted || exit $SYMLINK_EXIT_CODE; exec gzip -1 -c < $quoted"
        val channel = session.openChannel("exec") as ChannelExec
        ChannelWindow.widen(channel, EXPORT_STREAM_WINDOW_BYTES, STREAM_PACKET_BYTES)
        val pipe = ChannelBytePipe(STREAM_PIPE_BUFFER_BYTES)
        val stderr = LimitedOutputStream(AtomicInteger(4096))
        channel.setCommand(command)
        channel.setErrStream(stderr)
        channel.setInputStream(null)
        channel.setOutputStream(pipe.output, false)
        register(channel)
        return SftpIdleGuard(sftpIdleTimeoutMillis) {
            pipe.closeOutput()
            channel.disconnect()
        }.run { progress ->
            try {
                channel.connect(channelTimeoutMillis)
                progress.touch()

                val pushback = PushbackInputStream(BufferedInputStream(pipe.input, 64 * 1024), 2)
                val magic = ByteArray(2)
                var headerRead = 0
                while (headerRead < 2) {
                    if (Thread.currentThread().isInterrupted || operation.get()?.isCancelled() == true) {
                        throw InterruptedIOException("Remote file export cancelled")
                    }
                    val count = pushback.read(magic, headerRead, 2 - headerRead)
                    if (count < 0) break
                    headerRead += count
                }
                if (headerRead < 2 || magic[0] != 0x1f.toByte() || magic[1] != 0x8b.toByte()) {
                    if (progress.isTimedOut) {
                        throw RemoteFileTimeoutException()
                    }
                    awaitChannelClosed(channel, maxWaitMillis = 2_000L)
                    if (progress.isTimedOut) {
                        throw RemoteFileTimeoutException()
                    }
                    val code = channel.exitStatus
                    if (code == SYMLINK_EXIT_CODE) {
                        throw IllegalArgumentException("Refusing symbolic link in remote workspace path: $absolute")
                    }
                    if (operation.get()?.isCancelled() == true || Thread.currentThread().isInterrupted) {
                        throw InterruptedIOException("Remote file export cancelled")
                    }
                    if (code == 126 || code == 127) gzipExportUnsupported.set(true)
                    return@run PosixStreamOutcome.FALLBACK
                }

                pushback.unread(magic, 0, 2)
                val buffered = BufferedOutputStream(out, EXPORT_BUFFER_BYTES)
                val sink = BoundedProgressOutputStream(
                    delegate = buffered,
                    maxBytes = maxBytes,
                    totalBytes = totalBytes,
                    channel = RemoteTransferChannel.SSH_GZIP_STREAM,
                    onActivity = progress::touch,
                    onProgress = onProgress,
                )
                sink.emitStart()
                GZIPInputStream(pushback, 64 * 1024).use { gzipIn ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (Thread.currentThread().isInterrupted || operation.get()?.isCancelled() == true) {
                            throw InterruptedIOException("Remote file export cancelled")
                        }
                        val count = gzipIn.read(buffer)
                        if (count < 0) break
                        if (count > 0) sink.write(buffer, 0, count)
                    }
                }
                buffered.flush()
                awaitChannelClosed(channel, maxWaitMillis = 2_000L)
                if (progress.isTimedOut) {
                    throw RemoteFileTimeoutException()
                }
                val code = channel.exitStatus
                when {
                    code == 0 -> {
                        sink.emitFinished()
                        PosixStreamOutcome.DONE
                    }
                    code == SYMLINK_EXIT_CODE ->
                        throw IllegalArgumentException("Refusing symbolic link in remote workspace path: $absolute")
                    sink.written == 0L && operation.get()?.isCancelled() != true && !Thread.currentThread().isInterrupted -> {
                        if (code == 126 || code == 127) gzipExportUnsupported.set(true)
                        PosixStreamOutcome.FALLBACK
                    }
                    else -> throw IOException("Remote gzip stream failed (exit $code): ${stderr.text().trim()}")
                }
            } finally {
                pipe.closeInput()
                channel.disconnect()
                unregister(channel)
            }
        }
    }

    private fun streamExportPosixRaw(
        absolute: String,
        totalBytes: Long,
        out: OutputStream,
        maxBytes: Long,
        onProgress: ((FileTransferProgress) -> Unit)?,
    ): PosixStreamOutcome {
        checkOpen()
        val quoted = RemoteShell.quote(absolute)
        val nonce = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        val markerText = "MIFFAN_RAW_$nonce"
        val marker = "$markerText\n".toByteArray(Charsets.US_ASCII)
        val command = "test ! -L $quoted && test -f $quoted || exit $SYMLINK_EXIT_CODE; printf '%s\\n' '$markerText' && exec cat < $quoted"
        val channel = session.openChannel("exec") as ChannelExec
        ChannelWindow.widen(channel, EXPORT_STREAM_WINDOW_BYTES, STREAM_PACKET_BYTES)
        val pipe = ChannelBytePipe(STREAM_PIPE_BUFFER_BYTES)
        val stderr = LimitedOutputStream(AtomicInteger(4096))
        channel.setCommand(command)
        channel.setErrStream(stderr)
        channel.setInputStream(null)
        channel.setOutputStream(pipe.output, false)
        register(channel)
        return SftpIdleGuard(sftpIdleTimeoutMillis) {
            pipe.closeOutput()
            channel.disconnect()
        }.run { progress ->
            try {
                val rawIn = BufferedInputStream(pipe.input, 64 * 1024)
                channel.connect(channelTimeoutMillis)
                progress.touch()

                val header = ByteArray(marker.size)
                var headerRead = 0
                while (headerRead < marker.size) {
                    if (Thread.currentThread().isInterrupted || operation.get()?.isCancelled() == true) {
                        throw InterruptedIOException("Remote file export cancelled")
                    }
                    val count = rawIn.read(header, headerRead, marker.size - headerRead)
                    if (count < 0) break
                    headerRead += count
                }
                if (headerRead != marker.size || !header.contentEquals(marker)) {
                    if (progress.isTimedOut) {
                        throw RemoteFileTimeoutException()
                    }
                    awaitChannelClosed(channel, maxWaitMillis = 2_000L)
                    if (progress.isTimedOut) {
                        throw RemoteFileTimeoutException()
                    }
                    val code = channel.exitStatus
                    if (code == SYMLINK_EXIT_CODE) {
                        throw IllegalArgumentException("Refusing symbolic link in remote workspace path: $absolute")
                    }
                    if (operation.get()?.isCancelled() == true || Thread.currentThread().isInterrupted) {
                        throw InterruptedIOException("Remote file export cancelled")
                    }
                    execExportUnsupported.set(true)
                    return@run PosixStreamOutcome.FALLBACK
                }

                val buffered = BufferedOutputStream(out, EXPORT_BUFFER_BYTES)
                val sink = BoundedProgressOutputStream(
                    delegate = buffered,
                    maxBytes = maxBytes,
                    totalBytes = totalBytes,
                    channel = RemoteTransferChannel.SSH_STREAM,
                    onActivity = progress::touch,
                    onProgress = onProgress,
                )
                sink.emitStart()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (Thread.currentThread().isInterrupted || operation.get()?.isCancelled() == true) {
                        throw InterruptedIOException("Remote file export cancelled")
                    }
                    val count = rawIn.read(buffer)
                    if (count < 0) break
                    if (count > 0) sink.write(buffer, 0, count)
                }
                buffered.flush()
                awaitChannelClosed(channel, maxWaitMillis = 2_000L)
                if (progress.isTimedOut) {
                    throw RemoteFileTimeoutException()
                }
                val code = channel.exitStatus
                when {
                    code == 0 -> {
                        sink.emitFinished()
                        PosixStreamOutcome.DONE
                    }
                    code == SYMLINK_EXIT_CODE ->
                        throw IllegalArgumentException("Refusing symbolic link in remote workspace path: $absolute")
                    operation.get()?.isCancelled() == true || Thread.currentThread().isInterrupted ->
                        throw InterruptedIOException("Remote file export cancelled")
                    sink.written == 0L -> {
                        if (code == 126 || code == 127) execExportUnsupported.set(true)
                        PosixStreamOutcome.FALLBACK
                    }
                    else -> throw IOException("Remote file stream failed (exit $code): ${stderr.text().trim()}")
                }
            } finally {
                pipe.closeInput()
                channel.disconnect()
                unregister(channel)
            }
        }
    }

    private fun awaitChannelClosed(channel: Channel, maxWaitMillis: Long) {
        val deadline = System.nanoTime() + maxWaitMillis * 1_000_000L
        var spins = 0
        while (!channel.isClosed && System.nanoTime() < deadline) {
            if (Thread.currentThread().isInterrupted) break
            Thread.sleep(if (++spins <= 20) 1L else 20L)
        }
    }

    override fun writeText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry =
        writeBytes(path, text.toByteArray(StandardCharsets.UTF_8), overwrite)

    override fun writeBytes(path: String, bytes: ByteArray, overwrite: Boolean): WorkspaceFileEntry =
        importFile(path, ByteArrayInputStream(bytes), overwrite, bytes.size.toLong())

    override fun importFile(
        path: String,
        input: InputStream,
        overwrite: Boolean,
        maxBytes: Long,
    ): WorkspaceFileEntry {
        require(maxBytes >= 0)
        val relative = paths.relative(path)
        val absolute = paths.absolute(path)
        val staging = "$absolute.miffan-upload-${UUID.randomUUID()}"
        val backup = "$absolute.miffan-backup-${UUID.randomUUID()}"
        var stagingPending = false
        try {
            return withSftp { sftp, progress ->
                ensureParents(sftp, absolute)
                val existing = optionalAttrs(sftp, absolute)
                require(existing == null || (overwrite && existing.isReg && !existing.isLink)) {
                    "Remote file exists or is not a regular file: $path"
                }
                var previousMoved = false
                stagingPending = true
                sftp.put(BoundedInputStream(input, maxBytes), staging, progress, ChannelSftp.OVERWRITE)
                requireSafeLeaf(sftp, staging, expectFile = true)
                if (existing != null) {
                    if (platform == RemotePlatform.POSIX) sftp.chmod(existing.permissions and 0x1FF, staging)
                    sftp.rename(absolute, backup)
                    previousMoved = true
                }
                try {
                    sftp.rename(staging, absolute)
                    stagingPending = false
                } catch (error: Throwable) {
                    if (previousMoved) sftp.rename(backup, absolute)
                    throw error
                }
                if (previousMoved) sftp.rm(backup)
                entry(relative, requireSafeLeaf(sftp, absolute, expectFile = true))
            }
        } finally {
            // A failed streaming put can leave unread SFTP replies and an open file handle.
            // Close that channel first, then clean its staging file through a fresh channel.
            if (stagingPending) runCatching {
                withSftp { sftp, _ ->
                    if (optionalAttrs(sftp, staging) != null) {
                        requireSafeLeaf(sftp, staging, expectFile = true)
                        sftp.rm(staging)
                    }
                }
            }
        }
    }

    override fun mkdir(path: String) = withSftp { sftp, _ ->
        val absolute = paths.absolute(path)
        ensureDirectory(sftp, absolute)
    }

    override fun delete(path: String, recursive: Boolean): Boolean = withSftp { sftp, _ ->
        val absolute = paths.absolute(path)
        val attrs = optionalAttrs(sftp, absolute) ?: return@withSftp false
        requireSafePath(sftp, absolute)
        if (attrs.isDir) removeDirectory(sftp, absolute, recursive) else sftp.rm(absolute)
        true
    }

    override fun move(from: String, to: String, overwrite: Boolean): WorkspaceFileEntry = withSftp { sftp, _ ->
        val source = paths.absolute(from)
        val destination = paths.absolute(to)
        require(source != destination) { "Source and destination are the same" }
        val sourceAttrs = requireSafePath(sftp, source)
        ensureParents(sftp, destination)
        val existing = optionalAttrs(sftp, destination)
        require(existing == null || overwrite) { "Remote destination exists: $to" }
        if (existing != null) require(!existing.isLink) { "Refusing symbolic link in remote workspace path: $destination" }
        val backup = "$destination.miffan-backup-${UUID.randomUUID()}"
        if (existing != null) sftp.rename(destination, backup)
        try {
            sftp.rename(source, destination)
        } catch (error: Throwable) {
            if (existing != null) sftp.rename(backup, destination)
            throw error
        }
        if (existing != null) {
            if (existing.isDir) removeDirectory(sftp, backup, recursive = true)
            else sftp.rm(backup)
        }
        entry(paths.relative(to), sourceAttrs)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            idleKeepAlive?.cancel(false)
            activeChannels.values.forEach { runCatching { it.disconnect() } }
            cachedSftp?.let { cached -> cachedSftp = null; runCatching { cached.disconnect() } }
            session.disconnect()
        }
    }

    private fun register(channel: Channel) {
        checkOpen()
        operation.get()?.install(channel)
        activeChannels[Thread.currentThread()] = channel
        if (!isConnected) {
            unregister(channel)
            channel.disconnect()
            checkOpen()
        }
    }

    private fun unregister(channel: Channel) {
        operation.get()?.release(channel)
        activeChannels.remove(Thread.currentThread(), channel)
    }

    private fun checkOpen() = check(isConnected) { "Remote workspace is disconnected" }

    private fun openConfiguredSftp(): ChannelSftp {
        val channel = session.openChannel("sftp") as ChannelSftp
        // The same wide window as forwarded streams, and more requests in flight per read or write.
        ChannelWindow.widen(channel, STREAM_WINDOW_BYTES, STREAM_PACKET_BYTES)
        channel.setBulkRequests(SFTP_BULK_REQUESTS)
        return channel
    }

    private fun <T> withSftp(block: (ChannelSftp, SftpIdleGuard) -> T): T {
        checkOpen()
        if (!sftpBusy.compareAndSet(false, true)) return withTemporarySftp(block)
        try {
            var channel = cachedSftp
            if (channel != null && (!channel.isConnected || channel.isClosed)) {
                runCatching { channel.disconnect() }
                cachedSftp = null
                channel = null
            }
            val fresh = channel == null
            val sftp = channel ?: openConfiguredSftp()
            register(sftp)
            var healthy = false
            try {
                val result = SftpIdleGuard(sftpIdleTimeoutMillis, sftp::disconnect).run { progress ->
                    if (fresh) {
                        sftp.connect(channelTimeoutMillis)
                        cachedSftp = sftp
                    }
                    progress.touch()
                    block(sftp, progress)
                }
                healthy = true
                return result
            } finally {
                if (!healthy || !sftp.isConnected || sftp.isClosed || closed.get()) {
                    runCatching { sftp.disconnect() }
                    if (cachedSftp === sftp) cachedSftp = null
                }
                unregister(sftp)
            }
        } finally {
            sftpBusy.set(false)
        }
    }

    /** A channel for one operation, while the kept one is in use by another. */
    private fun <T> withTemporarySftp(block: (ChannelSftp, SftpIdleGuard) -> T): T {
        val channel = openConfiguredSftp()
        register(channel)
        return SftpIdleGuard(sftpIdleTimeoutMillis, channel::disconnect).run { progress ->
            try {
                channel.connect(channelTimeoutMillis)
                progress.touch()
                block(channel, progress)
            } finally {
                channel.disconnect()
                unregister(channel)
            }
        }
    }

    private fun requireDirectoryPath(sftp: ChannelSftp, absolute: String) {
        require(requireSafePath(sftp, absolute).isDir) { "Remote path is not a directory: $absolute" }
    }

    private fun requireSafePath(
        sftp: ChannelSftp,
        absolute: String,
        expectFile: Boolean = false,
    ): SftpATTRS {
        // The selected root is user-controlled and may be reached through a host alias/symlink.
        // Refuse links only in paths selected by the assistant below that root.
        val relative = absolute.removePrefix(paths.root).trimStart('/')
        val rootAttrs = sftp.stat(paths.root)
        require(rootAttrs.isDir) { "Remote workspace root is not a directory" }
        var current = paths.root
        var attrs = rootAttrs
        val segments = if (relative.isEmpty()) emptyList() else relative.split('/')
        segments.forEachIndexed { index, segment ->
            current = if (current == "/") "/$segment" else "$current/$segment"
            attrs = sftp.lstat(current)
            require(!attrs.isLink) { "Refusing symbolic link in remote workspace path: $current" }
            if (index < segments.lastIndex) {
                require(attrs.isDir) { "Remote path parent is not a directory: $current" }
            }
        }
        return attrs.also {
            if (expectFile) require(it.isReg) { "Remote path is not a regular file: $absolute" }
        }
    }

    /**
     * For a path whose parent directories were just checked below the root (by [ensureParents], or an
     * earlier [requireSafePath] of its parent): refuses a link at the path itself with one `lstat`.
     */
    private fun requireSafeLeaf(sftp: ChannelSftp, absolute: String, expectFile: Boolean = false): SftpATTRS {
        val attrs = sftp.lstat(absolute)
        require(!attrs.isLink) { "Refusing symbolic link in remote workspace path: $absolute" }
        if (expectFile) require(attrs.isReg) { "Remote path is not a regular file: $absolute" }
        return attrs
    }

    private fun optionalAttrs(sftp: ChannelSftp, absolute: String): SftpATTRS? = try {
        sftp.lstat(absolute)
    } catch (error: SftpException) {
        if (error.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw error
    }

    private fun ensureParents(sftp: ChannelSftp, absolute: String) {
        ensureDirectory(sftp, absolute.substringBeforeLast('/', "/").ifEmpty { "/" })
    }

    private fun ensureDirectory(sftp: ChannelSftp, absolute: String) {
        requireDirectoryPath(sftp, paths.root)
        val relative = absolute.removePrefix(paths.root).trimStart('/')
        var current = paths.root
        if (relative.isEmpty()) return
        relative.split('/').forEach { segment ->
            current = if (current == "/") "/$segment" else "$current/$segment"
            val attrs = optionalAttrs(sftp, current)
            if (attrs == null) sftp.mkdir(current)
            else require(attrs.isDir && !attrs.isLink) { "Remote directory is a link or file: $current" }
        }
    }

    private fun removeDirectory(sftp: ChannelSftp, absolute: String, recursive: Boolean) {
        @Suppress("UNCHECKED_CAST")
        val children = sftp.ls(absolute) as List<ChannelSftp.LsEntry>
        val present = children.filterNot { it.filename == "." || it.filename == ".." }
        require(recursive || present.isEmpty()) { "Remote directory is not empty" }
        present.forEach { child ->
            val childPath = "$absolute/${child.filename}"
            // `absolute` was checked from the root by the caller, so each child needs only its own check.
            require(!child.attrs.isLink) { "Refusing symbolic link in remote workspace path: $childPath" }
            val attrs = requireSafeLeaf(sftp, childPath)
            if (attrs.isDir) removeDirectory(sftp, childPath, true) else sftp.rm(childPath)
        }
        sftp.rmdir(absolute)
    }

    private fun entry(relative: String, attrs: SftpATTRS) = WorkspaceFileEntry(
        path = relative,
        name = relative.substringAfterLast('/'),
        isDirectory = attrs.isDir,
        sizeBytes = if (attrs.isReg) attrs.size else 0,
        updatedAt = attrs.mTime.toLong() * 1000,
    )
}

/** One persistent remote PTY. [input] is remote output; [output] sends keyboard bytes. */
class RemoteTerminalSession internal constructor(
    private val owner: RemoteWorkspaceSession,
    private val channel: ChannelExec,
    override val input: InputStream,
    keyboard: OutputStream,
) : RemoteTerminal, RemoteWorkspaceSession.LongLivedChannel {
    private val closed = AtomicBoolean(false)
    private val controlLock = Any()
    @Volatile private var lastInputNanos = System.nanoTime()

    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) { lastInputNanos = System.nanoTime(); keyboard.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) { lastInputNanos = System.nanoTime(); keyboard.write(b, off, len) }
        override fun flush() = keyboard.flush()
        override fun close() = keyboard.close()
    }

    /** Kept alive while typed in within [TERMINAL_KEEPALIVE_NANOS]; a forgotten terminal may close. */
    override fun wantsKeepAlive(nowNanos: Long): Boolean = isConnected && nowNanos - lastInputNanos < TERMINAL_KEEPALIVE_NANOS

    val platform: RemotePlatform get() = owner.platform
    override val isConnected: Boolean get() = !closed.get() && owner.isConnected && channel.isConnected && !channel.isClosed
    override val exitStatus: Int get() = channel.exitStatus

    override fun resize(columns: Int, rows: Int) {
        require(columns in 1..4096 && rows in 1..4096) { "Invalid terminal size" }
        synchronized(controlLock) {
            check(isConnected) { "Remote terminal is disconnected" }
            channel.setPtySize(columns, rows, 0, 0)
        }
    }

    /** A literal ETX byte; with an SSH PTY this is the terminal's Ctrl-C input. */
    override fun sendCtrlC() {
        synchronized(controlLock) {
            check(isConnected) { "Remote terminal is disconnected" }
            output.write(3)
            output.flush()
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            owner.untrack(this)
            closeSshChannelOnIo(channel, input, output)
        }
    }
}

/** A raw SSH channel byte stream; the caller owns the parent SSH session. */
class RemoteChannelStream internal constructor(
    private val owner: RemoteWorkspaceSession,
    private val channel: Channel,
    val input: InputStream,
    val output: OutputStream,
    val errors: InputStream?,
) : Closeable, RemoteWorkspaceSession.LongLivedChannel {
    private val closed = AtomicBoolean(false)

    init {
        owner.track(this)
    }

    val platform: RemotePlatform get() = owner.platform
    val isConnected: Boolean get() = !closed.get() && owner.isConnected && channel.isConnected && !channel.isClosed

    /** Why the relay ended this stream's session, once it has; see [RemoteWorkspaceSession.relayClose]. */
    val relayClose: me.rerere.workspace.relay.RelaySessionClosedException? get() = owner.relayClose

    /**
     * Whether this open stream keeps a relay session from closing when idle (see
     * [RemoteWorkspaceSession.busy]). Its owner clears it while nobody needs the stream, for example
     * a screen in the background or one that stopped refreshing.
     */
    @Volatile var holdsSessionOpen: Boolean = true

    /** An open process or forwarded stream is work in progress while it stays open and [holdsSessionOpen]. */
    override fun wantsKeepAlive(nowNanos: Long): Boolean = holdsSessionOpen && isConnected

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            owner.untrack(this)
            closeSshChannelOnIo(channel, input, output, errors)
        }
    }
}

private val sshChannelCleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private const val RELAY_KEEPALIVE_CHECK_MILLIS = 10_000L
/** A terminal nobody typed in for this long no longer holds its relay session open. */
private const val TERMINAL_KEEPALIVE_NANOS = 10L * 60 * 1_000_000_000

private val relayKeepAliveScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
    Thread(runnable, "miffan-relay-keepalive").apply { isDaemon = true }
}

/**
 * JSch disconnect sends SSH CLOSE, and OutputStream.close may send EOF. A main-thread
 * network exception is swallowed by JSch after packet encoding has advanced cipher state,
 * leaving the shared SSH session unusable. Logical closure above is immediate; all network
 * cleanup runs on IO, independently of the cancelled viewer/terminal scope.
 */
private fun closeSshChannelOnIo(channel: Channel, input: InputStream, output: OutputStream, errors: InputStream? = null) {
    sshChannelCleanup.launch {
        runCatching { input.close() }
        try { channel.disconnect() } finally {
            runCatching { output.close() }
            runCatching { errors?.close() }
        }
    }
}

private class FingerprintHostKeyRepository(private val trusted: String?, private val acceptUntrusted: Boolean = false) : HostKeyRepository {
    var seenKey: RemoteHostKey? = null
        private set

    override fun check(host: String, key: ByteArray): Int {
        val fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(key))
        val algorithm = try { HostKey(host, key).type } catch (_: JSchException) { "unknown" }
        seenKey = RemoteHostKey(algorithm, fingerprint)
        return if (acceptUntrusted || trusted == fingerprint) HostKeyRepository.OK else HostKeyRepository.NOT_INCLUDED
    }

    override fun add(hostkey: HostKey, ui: UserInfo?) = Unit
    override fun remove(host: String, type: String?) = Unit
    override fun remove(host: String, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID(): String = "Miffan pinned host key"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}

private class LimitedOutputStream(private val budget: AtomicInteger, private val onClose: (() -> Unit)? = null) : OutputStream() {
    private val output = ByteArrayOutputStream()
    @Volatile var truncated: Boolean = false
        private set

    @Synchronized override fun write(value: Int) {
        if (budget.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) output.write(value)
        else truncated = true
    }

    @Synchronized override fun write(bytes: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size)
        val allowed = budget.getAndUpdate { (it - length).coerceAtLeast(0) }.coerceAtMost(length)
        output.write(bytes, offset, allowed)
        if (allowed < length) truncated = true
    }

    override fun close() {
        onClose?.invoke()
    }

    @Synchronized fun text(): String = output.toString(StandardCharsets.UTF_8.name())
}

private class BoundedInputStream(input: InputStream, private val maxBytes: Long) : InputStream() {
    private val source = input
    private var readBytes = 0L
    override fun read(): Int {
        val value = source.read()
        if (value >= 0 && ++readBytes > maxBytes) throw IllegalArgumentException("Remote upload exceeds limit")
        return value
    }
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        val count = source.read(bytes, offset, length)
        if (count > 0 && (readBytes + count).also { readBytes = it } > maxBytes) {
            throw IllegalArgumentException("Remote upload exceeds limit")
        }
        return count
    }
}

private class BoundedProgressOutputStream(
    private val delegate: OutputStream,
    private val maxBytes: Long,
    private val totalBytes: Long?,
    private val channel: RemoteTransferChannel,
    private val onActivity: () -> Unit,
    private val onProgress: ((FileTransferProgress) -> Unit)?,
    private val onFatalError: (() -> Unit)? = null,
    private val onCloseFlushDone: (() -> Unit)? = null,
    private val rethrowOnError: Boolean = true,
) : OutputStream() {
    @Volatile var written: Long = 0L
        private set
    val error = AtomicReference<Throwable?>(null)
    private var lastReportedBytes = 0L
    private var lastReportedNanos = System.nanoTime()

    fun emitStart() {
        onProgress?.invoke(FileTransferProgress(0L, totalBytes, channel))
    }

    fun emitFinished() {
        onProgress?.invoke(FileTransferProgress(written, totalBytes, channel))
    }

    override fun write(b: Int) {
        write(byteArrayOf(b.toByte()), 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0 || error.get() != null) return
        val next = written + len
        if (next > maxBytes) {
            fail(IllegalArgumentException("Remote download exceeds limit"))
            return
        }
        try {
            delegate.write(b, off, len)
        } catch (t: Throwable) {
            fail(t)
            return
        }
        written = next
        onActivity()
        val callback = onProgress ?: return
        val now = System.nanoTime()
        if (written - lastReportedBytes >= PROGRESS_REPORT_STEP_BYTES || now - lastReportedNanos >= PROGRESS_REPORT_INTERVAL_NANOS) {
            lastReportedBytes = written
            lastReportedNanos = now
            callback(FileTransferProgress(written, totalBytes, channel))
        }
    }

    override fun flush() {
        if (error.get() != null) return
        try {
            delegate.flush()
        } catch (t: Throwable) {
            fail(t)
        }
    }

    override fun close() {
        // Never close the caller's underlying OutputStream; only flush buffered bytes and signal EOF.
        try {
            if (error.get() == null) delegate.flush()
        } catch (t: Throwable) {
            error.compareAndSet(null, t)
        } finally {
            onCloseFlushDone?.invoke()
        }
    }

    private fun fail(t: Throwable) {
        error.compareAndSet(null, t)
        onFatalError?.invoke()
        if (rethrowOnError) throw t
    }
}

internal fun isAlreadyCompressedFileName(path: String): Boolean {
    val name = path.substringAfterLast('/')
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.lastIndex) return false
    return name.substring(dot + 1).lowercase() in ALREADY_COMPRESSED_EXTENSIONS
}

private val ALREADY_COMPRESSED_EXTENSIONS = setOf(
    "apk", "aab", "xapk", "apks", "apkm", "ipa",
    "zip", "jar", "war", "ear", "whl", "egg",
    "gz", "tgz", "bz2", "tbz2", "xz", "txz", "zst", "tzst", "lz4", "lzma", "7z", "rar", "br", "cab", "deb", "rpm", "dmg", "pkg",
    "jpg", "jpeg", "png", "gif", "webp", "avif", "heic", "heif", "jxl",
    "mp4", "m4v", "mkv", "mov", "webm", "avi", "flv", "ts", "m2ts",
    "mp3", "m4a", "aac", "ogg", "opus", "flac", "wma",
    "woff", "woff2",
    "pdf", "docx", "xlsx", "pptx", "odt", "ods", "odp", "epub",
    "parquet", "orc",
)

private const val MAX_LIST_ENTRIES = 500

// Long enough for a slow relay to answer a channel open, short next to the command that already timed out.
private const val STALL_CHECK_MILLIS = 5_000

/** Receive window for forwarded streams: 4 MiB keeps a LAN or Tailscale link full (128 KiB managed ~4 MB/s). */
private const val STREAM_WINDOW_BYTES = 4 * 1024 * 1024
/** Receive window for bulk unidirectional file export streams. */
private const val EXPORT_STREAM_WINDOW_BYTES = 8 * 1024 * 1024
private const val STREAM_PACKET_BYTES = 32 * 1024
/** Fixed-capacity pipe buffer for high-throughput SSH streams (file exports, forwarded sockets). */
private const val STREAM_PIPE_BUFFER_BYTES = 1024 * 1024
/** Fixed-capacity pipe buffer for interactive terminals and process stdio channels. */
private const val PROCESS_PIPE_BUFFER_BYTES = 256 * 1024
/** SFTP read/write requests kept in flight (JSch's default is 16). */
private const val SFTP_BULK_REQUESTS = 64
/** Minimum file size to switch POSIX exports from SFTP to unidirectional SSH streaming. */
private const val FAST_STREAM_THRESHOLD_BYTES = 512L * 1024
private const val EXPORT_BUFFER_BYTES = 256 * 1024
private const val SYMLINK_EXIT_CODE = 66
private const val PROGRESS_REPORT_STEP_BYTES = 64L * 1024
private const val PROGRESS_REPORT_INTERVAL_NANOS = 100_000_000L

/** How long a checked working directory is trusted before [RemoteWorkspaceSession.execute] checks it again. */
private const val DIRECTORY_CHECK_TTL_NANOS = 60_000_000_000L
