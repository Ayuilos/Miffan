package me.ayuilos.miffan.data.repository.relay

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import me.rerere.workspace.relay.RELAY_STREAM_CONTENT_TYPE
import me.rerere.workspace.relay.RelayHttpResponse
import me.rerere.workspace.relay.RelayRawStream
import me.rerere.workspace.relay.RelayRawStreamListener
import me.rerere.workspace.relay.RelayStreamTransport
import okhttp3.OkHttpClient
import org.chromium.net.BidirectionalStream
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.CronetProvider
import org.chromium.net.ExperimentalCronetEngine
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import org.chromium.net.impl.NativeCronetEngineBuilderWithLibraryLoaderImpl

/**
 * [RelayStreamTransport] backed by Cronet for HTTP/3 (QUIC over UDP) with transparent HTTP/2 fallback.
 *
 * Provider resolution order (never falling back to `JavaCronetProvider`):
 * 1. Verified on-demand native library (`libcronet.143.0.7445.0.so`) via [CronetNativeInstaller]
 * 2. Enabled GMS Cronet provider (`Google-Play-Services-Cronet-Provider`)
 * 3. Enabled Android 14+ system `HttpEngine` provider (if `ExperimentalCronetEngine` is supported)
 *
 * Because TCP may be completely blocked by an ISP (making HTTP `Alt-Svc` unreachable), every target
 * `(host, port)` is registered proactively via [CronetEngine.Builder.addQuicHint].
 */
class CronetRelayStreamTransport(
    context: Context,
    okHttpClient: OkHttpClient,
    private val installer: CronetNativeInstaller = CronetNativeInstaller(
        installRootDir = File(context.noBackupFilesDir, "cronet/${CronetNativeInstaller.CRONET_AAR_VERSION}"),
        okHttpClient = okHttpClient,
    ),
) : RelayStreamTransport {
    private val appContext = context.applicationContext ?: context
    private val engineLock = Any()
    private val warmupStarted = AtomicBoolean(false)
    private val quicHints = LinkedHashSet<Pair<String, Int>>()
    @Volatile private var cachedEngine: ManagedEngine? = null
    /** Whether a live engine owns [QUIC_CACHE_DIR]: only one engine at a time may use the on-disk cache. */
    private var diskCacheActive = false
    @Volatile private var gmsFailed = false
    @Volatile private var httpEngineFailed = false

    private val callbackExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "miffan-cronet-cb").apply { isDaemon = true }
    }
    private val warmupExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "miffan-cronet-init").apply { isDaemon = true }
    }
    private val timeoutScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "miffan-cronet-timer").apply { isDaemon = true }
    }

    override fun isAvailable(): Boolean {
        if (cachedEngine != null) return true
        if (installer.installedFile() != null) return true
        if (!gmsFailed && enabledGmsProvider() != null) return true
        if (!httpEngineFailed && enabledSystemHttpEngineProvider() != null) return true
        return false
    }

    override fun startWarmup() {
        if (isAvailable()) return
        if (!warmupStarted.compareAndSet(false, true)) return
        warmupExecutor.execute {
            runCatching { ensureReady() }
        }
    }

    override fun ensureReady(): Boolean {
        if (cachedEngine != null) return true
        if (installer.installedFile() != null) return true
        if (!gmsFailed && enabledGmsProvider() != null) return true
        if (!httpEngineFailed && enabledSystemHttpEngineProvider() != null) return true
        return installer.ensureInstalled() != null
    }

    override fun get(url: String, headers: Map<String, String>, timeoutMillis: Int): RelayHttpResponse {
        val managed = acquireEngine(url)
        return getWith(managed, url, headers, timeoutMillis)
    }

    private fun getWith(managed: ManagedEngine, url: String, headers: Map<String, String>, timeoutMillis: Int): RelayHttpResponse {
        val engine = managed.engine
        val latch = CountDownLatch(1)
        val bodyOut = ByteArrayOutputStream()
        var status = 0
        var failure: Throwable? = null
        val done = AtomicBoolean(false)
        val engineReleased = AtomicBoolean(false)
        fun releaseEngineAsync() {
            if (engineReleased.compareAndSet(false, true)) {
                warmupExecutor.execute { releaseEngine(managed) }
            }
        }

        val callback = object : UrlRequest.Callback() {
            override fun onRedirectReceived(request: UrlRequest, info: UrlResponseInfo, newLocationUrl: String) {
                if (done.compareAndSet(false, true)) {
                    failure = IOException("Unexpected redirect to $newLocationUrl")
                    request.cancel()
                    latch.countDown()
                }
            }

            override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                status = info.httpStatusCode
                request.read(ByteBuffer.allocateDirect(16 * 1024))
            }

            override fun onReadCompleted(request: UrlRequest, info: UrlResponseInfo, byteBuffer: ByteBuffer) {
                byteBuffer.flip()
                val n = byteBuffer.remaining()
                if (n > 0) {
                    val remainingCap = MAX_UNARY_BODY_BYTES - bodyOut.size()
                    if (remainingCap > 0) {
                        val take = minOf(n, remainingCap)
                        val chunk = ByteArray(take)
                        byteBuffer.get(chunk)
                        bodyOut.write(chunk)
                    }
                }
                if (bodyOut.size() >= MAX_UNARY_BODY_BYTES) {
                    if (done.compareAndSet(false, true)) {
                        request.cancel()
                        latch.countDown()
                    }
                    return
                }
                byteBuffer.clear()
                request.read(byteBuffer)
            }

            override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                if (done.compareAndSet(false, true)) latch.countDown()
                releaseEngineAsync()
            }

            override fun onFailed(request: UrlRequest, info: UrlResponseInfo?, error: CronetException) {
                if (done.compareAndSet(false, true)) {
                    failure = error
                    latch.countDown()
                }
                releaseEngineAsync()
            }

            override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
                if (done.compareAndSet(false, true)) {
                    if (status == 0) failure = IOException("Cronet request canceled")
                    latch.countDown()
                }
                releaseEngineAsync()
            }
        }

        val req = try {
            engine.newUrlRequestBuilder(url, callback, callbackExecutor).apply {
                setHttpMethod("GET")
                for ((k, v) in headers) addHeader(k, v)
            }.build().also { it.start() }
        } catch (error: Throwable) {
            releaseEngineAsync()
            throw error
        }

        if (!latch.await(timeoutMillis.toLong(), TimeUnit.MILLISECONDS)) {
            if (done.compareAndSet(false, true)) failure = IOException("Cronet GET timed out after $timeoutMillis ms")
            req.cancel()
            throw (failure as IOException)
        }
        failure?.let { throw if (it is IOException) it else IOException(it) }
        return RelayHttpResponse(status, bodyOut.toString(Charsets.UTF_8.name()))
    }

    override fun openStream(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMillis: Int,
        listener: RelayRawStreamListener,
    ): RelayRawStream {
        val managed = acquireEngine(url)
        val wrapper = CronetBidirectionalWrapper(connectTimeoutMillis, listener, managed)
        try {
            val builder = managed.engine.newBidirectionalStreamBuilder(url, wrapper.callback, callbackExecutor)
            builder.setHttpMethod("POST")
            builder.addHeader("Content-Type", RELAY_STREAM_CONTENT_TYPE)
            for ((k, v) in headers) {
                if (!k.equals("Content-Type", ignoreCase = true)) {
                    builder.addHeader(k, v)
                }
            }
            builder.delayRequestHeadersUntilFirstFlush(false)
            val stream = builder.build()
            wrapper.start(stream)
        } catch (error: Throwable) {
            wrapper.releaseEngineOnce()
            throw error
        }
        return wrapper
    }

    /** An engine and what is using it; one that a new relay host replaced ends when its last user does. */
    private class ManagedEngine(
        val engine: ExperimentalCronetEngine,
        val usesDiskCache: Boolean,
    ) {
        val activeOps = AtomicInteger(0)
        @Volatile var retired = false
        val shutDown = AtomicBoolean(false)
    }

    /** The engine for [url]'s relay, counted as in use until [releaseEngine]. */
    private fun acquireEngine(url: String): ManagedEngine {
        val hint = extractHttpsHint(url)
        synchronized(engineLock) {
            val added = hint != null && quicHints.add(hint)
            val current = cachedEngine
            if (current != null && !added && !current.retired && !current.shutDown.get()) {
                current.activeOps.incrementAndGet()
                return current
            }
            // If an idle engine holds the on-disk QUIC cache, clear cachedEngine and try shutting it down
            // first so the replacement can reuse the cache; if building the new engine fails, roll back
            // the hint so subsequent calls never see a shut-down engine.
            if (current != null && current.activeOps.get() == 0) {
                current.retired = true
                cachedEngine = null
                shutdownEngineLocked(current, attempt = 0)
            }
            val hintsSnapshot = LinkedHashSet(quicHints)
            val built = try {
                buildEngineLocked(hintsSnapshot, wantDiskCache = !diskCacheActive)
            } catch (error: Throwable) {
                if (added) quicHints.remove(hint)
                throw error
            }
            if (built == null) {
                if (added) quicHints.remove(hint)
                throw IOException("No native Cronet or HttpEngine QUIC provider available")
            }
            if (current != null && !current.retired) {
                current.retired = true
            }
            val managed = ManagedEngine(built.first, built.second)
            if (built.second) diskCacheActive = true
            managed.activeOps.incrementAndGet()
            cachedEngine = managed
            return managed
        }
    }

    private fun releaseEngine(managed: ManagedEngine) {
        if (managed.activeOps.decrementAndGet() <= 0 && managed.retired) {
            warmupExecutor.execute { synchronized(engineLock) { shutdownEngineLocked(managed, attempt = 0) } }
        }
    }

    private fun shutdownEngineLocked(managed: ManagedEngine, attempt: Int) {
        if (managed.shutDown.get() || managed.activeOps.get() > 0) return
        try {
            managed.engine.shutdown()
            managed.shutDown.set(true)
            if (managed.usesDiskCache) diskCacheActive = false
        } catch (error: IllegalStateException) {
            if (attempt < MAX_SHUTDOWN_RETRIES) {
                timeoutScheduler.schedule(
                    { warmupExecutor.execute { synchronized(engineLock) { shutdownEngineLocked(managed, attempt + 1) } } },
                    200L * (attempt + 1),
                    TimeUnit.MILLISECONDS,
                )
            } else {
                Log.w(TAG, "Deferred Cronet engine shutdown failed after retries: ${error.message}")
            }
        } catch (error: Throwable) {
            managed.shutDown.set(true)
            if (managed.usesDiskCache) diskCacheActive = false
            Log.w(TAG, "Cronet engine shutdown error: ${error.message}")
        }
    }

    /** Builds an engine, with the on-disk QUIC cache (0-RTT after a restart) when [wantDiskCache] and it works. */
    private fun buildEngineLocked(hints: Set<Pair<String, Int>>, wantDiskCache: Boolean): Pair<ExperimentalCronetEngine, Boolean>? {
        fun attempt(build: (Boolean) -> ExperimentalCronetEngine?): Pair<ExperimentalCronetEngine, Boolean>? {
            if (wantDiskCache) runCatching { build(true) }.getOrNull()?.let { return it to true }
            return runCatching { build(false) }.getOrNull()?.let { it to false }
        }
        installer.installedFile()?.let { soFile ->
            attempt { disk -> buildDownloadedNativeEngine(soFile, hints, disk) }?.let { return it }
        }
        if (!gmsFailed) {
            enabledGmsProvider()?.let { provider ->
                val engine = attempt { disk -> buildFromProvider(provider, hints, disk) }
                if (engine != null) return engine
                gmsFailed = true
            }
        }
        if (!httpEngineFailed) {
            enabledSystemHttpEngineProvider()?.let { provider ->
                val engine = attempt { disk -> buildFromProvider(provider, hints, disk) }
                if (engine != null) return engine
                httpEngineFailed = true
            }
        }
        installer.ensureInstalled()?.let { soFile ->
            return attempt { disk -> buildDownloadedNativeEngine(soFile, hints, disk) }
        }
        return null
    }

    private fun buildDownloadedNativeEngine(soFile: File, hints: Set<Pair<String, Int>>, diskCache: Boolean): ExperimentalCronetEngine {
        // Construct NativeCronetEngineBuilderWithLibraryLoaderImpl directly rather than NativeCronetProvider.createBuilder(),
        // because NativeCronetProvider delegates to HttpEngineNativeProvider on Android 14+ and ignores setLibraryLoader.
        val implBuilder = NativeCronetEngineBuilderWithLibraryLoaderImpl(appContext)
        val builder = ExperimentalCronetEngine.Builder(implBuilder)
        builder.setLibraryLoader(object : CronetEngine.Builder.LibraryLoader() {
            override fun loadLibrary(libName: String) {
                System.load(soFile.absolutePath)
            }
        })
        configureBuilder(builder, hints, diskCache)
        return builder.build() as ExperimentalCronetEngine
    }

    private fun buildFromProvider(provider: CronetProvider, hints: Set<Pair<String, Int>>, diskCache: Boolean): ExperimentalCronetEngine? {
        val builder = provider.createBuilder()
        configureBuilder(builder, hints, diskCache)
        val engine = builder.build()
        if (engine is ExperimentalCronetEngine) return engine
        runCatching { engine.shutdown() }
        return null
    }

    private fun configureBuilder(builder: CronetEngine.Builder, hints: Set<Pair<String, Int>>, diskCache: Boolean) {
        builder.enableQuic(true)
        builder.enableHttp2(true)
        if (diskCache) {
            // Only what QUIC needs to resume (server configs, so the next connection to a relay sends data
            // in its first flight); no HTTP responses are cached.
            val dir = File(appContext.cacheDir, QUIC_CACHE_DIR).apply { mkdirs() }
            builder.setStoragePath(dir.absolutePath)
            builder.enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISK_NO_HTTP, QUIC_CACHE_BYTES)
        }
        for ((host, port) in hints) {
            builder.addQuicHint(host, port, port)
        }
    }

    private fun enabledGmsProvider(): CronetProvider? = runCatching {
        CronetProvider.getAllProviders(appContext).firstOrNull {
            it.isEnabled && it.name == GMS_PROVIDER_NAME
        }
    }.getOrNull()

    private fun enabledSystemHttpEngineProvider(): CronetProvider? = runCatching {
        CronetProvider.getAllProviders(appContext).firstOrNull {
            it.isEnabled &&
                it.name != CronetProvider.PROVIDER_NAME_FALLBACK &&
                it.name != CronetProvider.PROVIDER_NAME_APP_PACKAGED &&
                it.name != GMS_PROVIDER_NAME
        }
    }.getOrNull()

    private fun extractHttpsHint(url: String): Pair<String, Int>? = runCatching {
        val uri = URI(url)
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 443
        host to port
    }.getOrNull()

    private inner class CronetBidirectionalWrapper(
        private val connectTimeoutMillis: Int,
        private val listener: RelayRawStreamListener,
        private val managed: ManagedEngine,
    ) : RelayRawStream {
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private val sendLock = java.lang.Object()
        private val engineReleased = AtomicBoolean(false)

        /** One outbound write at a time reuses this buffer; Cronet owns it until `onWriteCompleted`. */
        private var writeBuf: ByteBuffer = ByteBuffer.allocateDirect(WRITE_BUFFER_BYTES)
        /** Bytes of a read are handed to the listener from here (it consumes them before returning). */
        private var readScratch = ByteArray(READ_BUFFER_BYTES)

        fun releaseEngineOnce() {
            if (engineReleased.compareAndSet(false, true)) this@CronetRelayStreamTransport.releaseEngine(managed)
        }
        private val outbound = ArrayDeque<ByteArray>()
        private val queuedByteCount = AtomicLong(0L)
        private val finishOnce = AtomicBoolean(false)

        private var streamReady = false
        private var inFlightWrite = false
        private var inFlightSize = 0
        private var localClosing = false
        private var terminated = false

        @Volatile private lateinit var stream: BidirectionalStream
        @Volatile private var httpStatus = 0
        private val errorBody = ByteArrayOutputStream()
        private val responseStarted = AtomicBoolean(false)
        @Volatile private var connectTimeoutFuture: ScheduledFuture<*>? = null

        val callback: BidirectionalStream.Callback = object : BidirectionalStream.Callback() {
            override fun onStreamReady(stream: BidirectionalStream) {
                synchronized(sendLock) {
                    streamReady = true
                    pumpWriteLocked()
                }
            }

            override fun onResponseHeadersReceived(stream: BidirectionalStream, info: UrlResponseInfo) {
                responseStarted.set(true)
                connectTimeoutFuture?.cancel(false)
                httpStatus = info.httpStatusCode
                if (httpStatus == 200) {
                    listener.onOpen(this@CronetBidirectionalWrapper)
                }
                stream.read(ByteBuffer.allocateDirect(READ_BUFFER_BYTES))
            }

            override fun onReadCompleted(
                stream: BidirectionalStream,
                info: UrlResponseInfo,
                buffer: ByteBuffer,
                endOfStream: Boolean,
            ) {
                buffer.flip()
                val n = buffer.remaining()
                if (n > 0) {
                    if (n > readScratch.size) readScratch = ByteArray(n)
                    val bytes = readScratch
                    buffer.get(bytes, 0, n)
                    if (httpStatus == 200) {
                        listener.onBytes(this@CronetBidirectionalWrapper, bytes, 0, n)
                    } else {
                        val remain = MAX_ERROR_BODY_BYTES - errorBody.size()
                        if (remain > 0) errorBody.write(bytes, 0, minOf(n, remain))
                    }
                }
                if (!endOfStream && !finishOnce.get()) {
                    buffer.clear()
                    stream.read(buffer)
                }
            }

            override fun onWriteCompleted(
                stream: BidirectionalStream,
                info: UrlResponseInfo,
                buffer: ByteBuffer,
                endOfStream: Boolean,
            ) {
                synchronized(sendLock) {
                    queuedByteCount.addAndGet(-inFlightSize.toLong())
                    inFlightSize = 0
                    inFlightWrite = false
                    sendLock.notifyAll()
                    pumpWriteLocked()
                }
            }

            override fun onSucceeded(stream: BidirectionalStream, info: UrlResponseInfo) {
                markTerminated(releaseEngine = true)
                if (!finishOnce.compareAndSet(false, true)) return
                val status = httpStatus
                if (status != 0 && status != 200) {
                    listener.onHttpError(
                        this@CronetBidirectionalWrapper,
                        status,
                        errorBody.toString(Charsets.UTF_8.name()),
                    )
                } else {
                    listener.onClosed(this@CronetBidirectionalWrapper)
                }
            }

            override fun onFailed(stream: BidirectionalStream, info: UrlResponseInfo?, error: CronetException) {
                connectTimeoutFuture?.cancel(false)
                markTerminated(releaseEngine = true)
                if (!finishOnce.compareAndSet(false, true)) return
                listener.onFailure(this@CronetBidirectionalWrapper, error)
            }

            override fun onCanceled(stream: BidirectionalStream, info: UrlResponseInfo?) {
                connectTimeoutFuture?.cancel(false)
                markTerminated(releaseEngine = true)
                if (!finishOnce.compareAndSet(false, true)) return
                listener.onClosed(this@CronetBidirectionalWrapper)
            }
        }

        fun start(s: BidirectionalStream) {
            stream = s
            connectTimeoutFuture = timeoutScheduler.schedule(
                {
                    if (!responseStarted.get() && finishOnce.compareAndSet(false, true)) {
                        // Do not releaseEngine here: s.cancel() triggers onCanceled which releases safely.
                        markTerminated(releaseEngine = false)
                        runCatching { s.cancel() }
                        listener.onFailure(this, IOException("Cronet stream connect timed out after $connectTimeoutMillis ms"))
                    }
                },
                connectTimeoutMillis.toLong(),
                TimeUnit.MILLISECONDS,
            )
            s.start()
        }

        override fun send(bytes: ByteArray): Boolean {
            if (bytes.isEmpty()) return true
            synchronized(sendLock) {
                if (localClosing || terminated || finishOnce.get()) return false
                outbound.addLast(bytes)
                queuedByteCount.addAndGet(bytes.size.toLong())
                pumpWriteLocked()
                return true
            }
        }

        override fun queuedBytes(): Long = queuedByteCount.get().coerceAtLeast(0L)

        override fun awaitQueueBelow(limitBytes: Long, timeoutMillis: Long) {
            val endNanos = System.nanoTime() + timeoutMillis.coerceAtLeast(1L) * 1_000_000L
            synchronized(sendLock) {
                while (!terminated && !localClosing && !finishOnce.get() && queuedByteCount.get() > limitBytes) {
                    val remainMs = (endNanos - System.nanoTime()) / 1_000_000L
                    if (remainMs <= 0L) break
                    try {
                        sendLock.wait(remainMs)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("Cronet send interrupted").apply { initCause(e) }
                    }
                }
            }
        }

        override fun close(code: Int, reason: String) {
            var cancelNow = false
            synchronized(sendLock) {
                if (!localClosing) {
                    localClosing = true
                    if (streamReady && !inFlightWrite && outbound.isEmpty() && !terminated) {
                        val empty = ByteBuffer.allocateDirect(0)
                        runCatching {
                            stream.write(empty, true)
                            stream.flush()
                        }.onFailure { cancelNow = true }
                    }
                }
                if (terminated) cancelNow = true
                sendLock.notifyAll()
            }
            if (cancelNow || !responseStarted.get()) {
                runCatching { stream.cancel() }
            } else {
                // Ensure half-closed peer streams don't linger indefinitely if peer vanished.
                timeoutScheduler.schedule({ runCatching { stream.cancel() } }, 1_500, TimeUnit.MILLISECONDS)
            }
        }

        private fun markTerminated(releaseEngine: Boolean) {
            synchronized(sendLock) {
                terminated = true
                outbound.clear()
                queuedByteCount.set(0L)
                sendLock.notifyAll()
            }
            if (releaseEngine) {
                warmupExecutor.execute { releaseEngineOnce() }
            }
        }

        private fun pumpWriteLocked() {
            if (!streamReady || inFlightWrite || outbound.isEmpty() || terminated) return
            // Everything queued that fits goes out in one write: a burst of small frames is one QUIC send.
            val firstSize = outbound.first().size
            if (firstSize > writeBuf.capacity()) writeBuf = ByteBuffer.allocateDirect(firstSize)
            writeBuf.clear()
            var total = 0
            while (outbound.isNotEmpty() && outbound.first().size <= writeBuf.remaining()) {
                val next = outbound.removeFirst()
                writeBuf.put(next)
                total += next.size
            }
            writeBuf.flip()
            val endOfStream = localClosing && outbound.isEmpty()
            inFlightWrite = true
            inFlightSize = total
            runCatching {
                stream.write(writeBuf, endOfStream)
                stream.flush()
            }.onFailure { err ->
                queuedByteCount.addAndGet(-inFlightSize.toLong())
                inFlightSize = 0
                inFlightWrite = false
                terminated = true
                sendLock.notifyAll()
                runCatching { stream.cancel() }
                if (finishOnce.compareAndSet(false, true)) {
                    listener.onFailure(this, err)
                }
            }
        }
    }

    companion object {
        private const val TAG = "CronetRelayStream"
        private const val MAX_SHUTDOWN_RETRIES = 10
        private const val GMS_PROVIDER_NAME = "Google-Play-Services-Cronet-Provider"
        private const val MAX_UNARY_BODY_BYTES = 256 * 1024
        private const val MAX_ERROR_BODY_BYTES = 4096
        private const val WRITE_BUFFER_BYTES = 128 * 1024
        private const val READ_BUFFER_BYTES = 64 * 1024
        private const val QUIC_CACHE_DIR = "miffan-cronet-quic"
        private const val QUIC_CACHE_BYTES = 1024L * 1024
    }
}
