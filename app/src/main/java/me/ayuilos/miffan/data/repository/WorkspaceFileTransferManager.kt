package me.ayuilos.miffan.data.repository

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.ayuilos.miffan.R
import me.ayuilos.miffan.data.ai.tools.WorkspaceArtifact
import me.ayuilos.miffan.service.WorkspaceTransferForegroundService
import me.ayuilos.miffan.utils.WorkspaceTransferNotifications
import me.ayuilos.miffan.utils.workspaceErrorMessage
import me.rerere.workspace.FileTransferProgress
import me.rerere.workspace.RemoteTransferChannel
import me.rerere.workspace.WorkspaceStorageArea
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class WorkspaceTransferKind {
    EXPORT,
    CACHE_OPEN,
    CACHE_SHARE,
}

enum class WorkspaceTransferStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class WorkspaceFileTransfer(
    val id: String,
    val workspaceId: String,
    val fileName: String,
    val kind: WorkspaceTransferKind,
    val area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    val directoryPath: String = "",
    val filePath: String = "",
    val scopeId: String? = null,
    val status: WorkspaceTransferStatus = WorkspaceTransferStatus.RUNNING,
    val transferredBytes: Long = 0L,
    val totalBytes: Long? = null,
    val bytesPerSecond: Long = 0L,
    val channel: RemoteTransferChannel = RemoteTransferChannel.SFTP,
    val relayMedia: Boolean = false,
    val p2pDirect: Boolean = false,
    val startedAtMillis: Long = System.currentTimeMillis(),
    val finishedAtMillis: Long? = null,
    val errorMessage: String? = null,
    val targetUri: Uri? = null,
    val cachedFile: File? = null,
) {
    val isActive: Boolean get() = status == WorkspaceTransferStatus.RUNNING

    val progressFraction: Float?
        get() = totalBytes?.takeIf { it > 0L }?.let {
            (transferredBytes.toDouble() / it).toFloat().coerceIn(0f, 1f)
        }

    val elapsedMillis: Long
        get() = ((finishedAtMillis ?: System.currentTimeMillis()) - startedAtMillis).coerceAtLeast(0L)
}

sealed interface WorkspaceFileTransferEvent {
    val transfer: WorkspaceFileTransfer

    data class Completed(override val transfer: WorkspaceFileTransfer) : WorkspaceFileTransferEvent
    data class Failed(override val transfer: WorkspaceFileTransfer) : WorkspaceFileTransferEvent
    data class Cancelled(override val transfer: WorkspaceFileTransfer) : WorkspaceFileTransferEvent
}

private val locateRequestIdCounter = AtomicLong(0L)

data class WorkspaceLocateRequest(
    val workspaceId: String,
    val area: WorkspaceStorageArea,
    val directoryPath: String,
    val fileName: String? = null,
    val scopeId: String? = null,
    val requestId: Long = locateRequestIdCounter.incrementAndGet(),
)

/**
 * Application-scoped manager for workspace file exports and cache fetches. Transfers run on
 * [appScope] and pair with [WorkspaceTransferForegroundService] so large downloads survive
 * navigating away, switching apps, or locking the screen.
 */
class WorkspaceFileTransferManager(
    private val context: Context,
    private val repository: WorkspaceRepository,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val openUriOutput: (Uri) -> OutputStream? = { uri -> context.contentResolver.openOutputStream(uri) },
    private val deleteUri: (Uri) -> Unit = { uri -> deleteIncompleteExportUri(context, uri) },
    private val startService: () -> Unit = { WorkspaceTransferForegroundService.start(context) },
    private val notifyResult: (WorkspaceFileTransfer) -> Unit = { transfer -> WorkspaceTransferNotifications.completed(context, transfer) },
) {
    private val _transfers = MutableStateFlow<List<WorkspaceFileTransfer>>(emptyList())
    val transfers: StateFlow<List<WorkspaceFileTransfer>> = _transfers.asStateFlow()

    private val _events = MutableSharedFlow<WorkspaceFileTransferEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<WorkspaceFileTransferEvent> = _events.asSharedFlow()

    private val _pendingLocateRequest = MutableStateFlow<WorkspaceLocateRequest?>(null)
    val pendingLocateRequest: StateFlow<WorkspaceLocateRequest?> = _pendingLocateRequest.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()

    fun requestLocate(request: WorkspaceLocateRequest) {
        _pendingLocateRequest.value = request
    }

    fun consumeLocateRequest(request: WorkspaceLocateRequest): Boolean =
        _pendingLocateRequest.compareAndSet(request, null)

    fun exportToUri(
        workspaceId: String,
        area: WorkspaceStorageArea,
        path: String,
        fileName: String,
        expectedSizeBytes: Long?,
        uri: Uri,
        scopeId: String? = null,
        isRemote: Boolean = true,
    ): String {
        val normalizedPath = path.trim('/')
        return launchTransfer(
            workspaceId = workspaceId,
            fileName = fileName,
            kind = WorkspaceTransferKind.EXPORT,
            area = area,
            directoryPath = normalizedPath.substringBeforeLast('/', missingDelimiterValue = ""),
            filePath = normalizedPath,
            scopeId = scopeId,
            expectedSizeBytes = expectedSizeBytes,
            isRemote = isRemote,
            targetUri = uri,
        ) { onProgress ->
            writeToUriOrDelete(uri) { buffered ->
                repository.exportFile(
                    id = workspaceId,
                    area = area,
                    path = path,
                    outputStream = buffered,
                    scopeId = scopeId,
                    expectedSizeBytes = expectedSizeBytes,
                    onProgress = onProgress,
                )
            }
            null
        }
    }

    fun exportRootfsArtifactToUri(
        workspaceId: String,
        path: String,
        fileName: String,
        uri: Uri,
        scopeId: String? = null,
        expectedSizeBytes: Long? = null,
        isRemote: Boolean = true,
        area: WorkspaceStorageArea? = null,
        directoryPath: String? = null,
    ): String {
        val (resolvedArea, resolvedDir, resolvedFilePath) = resolveArtifactLocation(
            workspaceId = workspaceId,
            path = path,
            fileName = fileName,
            scopeId = scopeId,
            explicitArea = area,
            explicitDirectory = directoryPath,
        )
        return launchTransfer(
            workspaceId = workspaceId,
            fileName = fileName,
            kind = WorkspaceTransferKind.EXPORT,
            area = resolvedArea,
            directoryPath = resolvedDir,
            filePath = resolvedFilePath,
            scopeId = scopeId,
            expectedSizeBytes = expectedSizeBytes,
            isRemote = isRemote,
            targetUri = uri,
        ) { onProgress ->
            writeToUriOrDelete(uri) { buffered ->
                repository.exportRootfsArtifact(
                    id = workspaceId,
                    path = path,
                    outputStream = buffered,
                    scopeId = scopeId,
                    expectedSizeBytes = expectedSizeBytes,
                    onProgress = onProgress,
                )
            }
            null
        }
    }

    fun exportToCache(
        workspaceId: String,
        area: WorkspaceStorageArea,
        path: String,
        fileName: String,
        expectedSizeBytes: Long?,
        targetFile: File,
        kind: WorkspaceTransferKind = WorkspaceTransferKind.CACHE_SHARE,
        scopeId: String? = null,
        isRemote: Boolean = true,
        onReady: ((File) -> Unit)? = null,
    ): String {
        val normalizedPath = path.trim('/')
        return launchTransfer(
            workspaceId = workspaceId,
            fileName = fileName,
            kind = kind,
            area = area,
            directoryPath = normalizedPath.substringBeforeLast('/', missingDelimiterValue = ""),
            filePath = normalizedPath,
            scopeId = scopeId,
            expectedSizeBytes = expectedSizeBytes,
            isRemote = isRemote,
            onReady = onReady,
        ) { onProgress ->
            writeToPartAndCommit(targetFile) { buffered ->
                repository.exportFile(
                    id = workspaceId,
                    area = area,
                    path = path,
                    outputStream = buffered,
                    scopeId = scopeId,
                    expectedSizeBytes = expectedSizeBytes,
                    onProgress = onProgress,
                )
            }
        }
    }

    fun exportRootfsArtifactToCache(
        workspaceId: String,
        path: String,
        fileName: String,
        targetFile: File,
        kind: WorkspaceTransferKind = WorkspaceTransferKind.CACHE_OPEN,
        scopeId: String? = null,
        expectedSizeBytes: Long? = null,
        isRemote: Boolean = true,
        area: WorkspaceStorageArea? = null,
        directoryPath: String? = null,
        onReady: ((File) -> Unit)? = null,
    ): String {
        val (resolvedArea, resolvedDir, resolvedFilePath) = resolveArtifactLocation(
            workspaceId = workspaceId,
            path = path,
            fileName = fileName,
            scopeId = scopeId,
            explicitArea = area,
            explicitDirectory = directoryPath,
        )
        return launchTransfer(
            workspaceId = workspaceId,
            fileName = fileName,
            kind = kind,
            area = resolvedArea,
            directoryPath = resolvedDir,
            filePath = resolvedFilePath,
            scopeId = scopeId,
            expectedSizeBytes = expectedSizeBytes,
            isRemote = isRemote,
            onReady = onReady,
        ) { onProgress ->
            writeToPartAndCommit(targetFile) { buffered ->
                repository.exportRootfsArtifact(
                    id = workspaceId,
                    path = path,
                    outputStream = buffered,
                    scopeId = scopeId,
                    expectedSizeBytes = expectedSizeBytes,
                    onProgress = onProgress,
                )
            }
        }
    }

    fun cancel(transferId: String) {
        activeJobs[transferId]?.cancel()
    }

    fun cancelAll() {
        activeJobs.values.forEach { it.cancel() }
    }

    fun dismiss(transferId: String) {
        _transfers.update { list -> list.filterNot { it.id == transferId && !it.isActive } }
    }

    private suspend fun writeToUriOrDelete(
        uri: Uri,
        write: suspend (OutputStream) -> Unit,
    ) {
        var succeeded = false
        try {
            val rawOut = openUriOutput(uri)
                ?: error(runCatching { context.getString(R.string.workspace_export_destination_failed) }.getOrDefault("Unable to open export destination"))
            rawOut.use { raw ->
                BufferedOutputStream(raw, EXPORT_OUTPUT_BUFFER_BYTES).use { buffered ->
                    write(buffered)
                    buffered.flush()
                }
            }
            succeeded = true
        } finally {
            if (!succeeded) {
                withContext(NonCancellable + ioDispatcher) {
                    runCatching { deleteUri(uri) }
                }
            }
        }
    }

    private suspend fun writeToPartAndCommit(
        targetFile: File,
        write: suspend (OutputStream) -> Unit,
    ): File {
        targetFile.parentFile?.mkdirs()
        val part = File(targetFile.parentFile, "${targetFile.name}.${UUID.randomUUID().toString().take(8)}.part")
        try {
            part.outputStream().use { raw ->
                BufferedOutputStream(raw, EXPORT_OUTPUT_BUFFER_BYTES).use { buffered ->
                    write(buffered)
                    buffered.flush()
                }
            }
            if (!part.renameTo(targetFile)) {
                targetFile.delete()
                check(part.renameTo(targetFile)) { "Unable to finalize cached file: ${targetFile.name}" }
            }
            return targetFile
        } catch (error: Throwable) {
            runCatching { part.delete() }
            throw error
        }
    }

    private fun resolveArtifactLocation(
        workspaceId: String,
        path: String,
        fileName: String,
        scopeId: String?,
        explicitArea: WorkspaceStorageArea?,
        explicitDirectory: String?,
    ): Triple<WorkspaceStorageArea, String, String> {
        val artifactLocation = if (path.startsWith('/')) {
            runCatching { WorkspaceArtifact(workspaceId, path, scopeId, fileName.ifBlank { "file" }).location() }.getOrNull()
        } else null
        val area = explicitArea ?: artifactLocation?.area ?: WorkspaceStorageArea.FILES
        val relPath = (artifactLocation?.relativePath ?: path).trim('/')
        val dir = (explicitDirectory ?: relPath.substringBeforeLast('/', missingDelimiterValue = "")).trim('/')
        return Triple(area, dir, relPath)
    }

    private fun launchTransfer(
        workspaceId: String,
        fileName: String,
        kind: WorkspaceTransferKind,
        area: WorkspaceStorageArea,
        directoryPath: String,
        filePath: String,
        scopeId: String?,
        expectedSizeBytes: Long?,
        isRemote: Boolean,
        targetUri: Uri? = null,
        onReady: ((File) -> Unit)? = null,
        block: suspend (onProgress: (FileTransferProgress) -> Unit) -> File?,
    ): String {
        val transferId = UUID.randomUUID().toString()
        val initial = WorkspaceFileTransfer(
            id = transferId,
            workspaceId = workspaceId,
            fileName = fileName,
            kind = kind,
            area = area,
            directoryPath = directoryPath,
            filePath = filePath,
            scopeId = scopeId,
            totalBytes = expectedSizeBytes?.takeIf { it > 0L },
            channel = if (isRemote) RemoteTransferChannel.SFTP else RemoteTransferChannel.LOCAL,
            targetUri = targetUri,
        )
        upsertTransfer(initial)
        val shouldStartForeground = isRemote || expectedSizeBytes == null || expectedSizeBytes >= FOREGROUND_SERVICE_MIN_BYTES
        if (shouldStartForeground) {
            runCatching { startService() }
        }

        val rateTracker = SlidingRateTracker()
        lateinit var job: Job
        job = appScope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            var lastUiPublishNanos = 0L
            var lastChannel = initial.channel
            var lastRelayMedia = initial.relayMedia
            var lastP2pDirect = initial.p2pDirect
            var lastTotal = initial.totalBytes
            var latestBytes = 0L

            val onProgress: (FileTransferProgress) -> Unit = { progress ->
                val now = System.nanoTime()
                latestBytes = progress.transferredBytes
                val speed = rateTracker.sample(now, progress.transferredBytes)
                val resolvedTotal = progress.totalBytes?.takeIf { it > 0L } ?: lastTotal
                val metaChanged = progress.channel != lastChannel ||
                    progress.relayMedia != lastRelayMedia ||
                    progress.p2pDirect != lastP2pDirect ||
                    resolvedTotal != lastTotal
                if (metaChanged || now - lastUiPublishNanos >= PROGRESS_UI_INTERVAL_NANOS) {
                    lastUiPublishNanos = now
                    lastChannel = progress.channel
                    lastRelayMedia = progress.relayMedia
                    lastP2pDirect = progress.p2pDirect
                    lastTotal = resolvedTotal
                    updateTransfer(transferId) { current ->
                        if (!current.isActive) current else current.copy(
                            transferredBytes = progress.transferredBytes,
                            totalBytes = resolvedTotal,
                            bytesPerSecond = speed,
                            channel = progress.channel,
                            relayMedia = progress.relayMedia,
                            p2pDirect = progress.p2pDirect,
                        )
                    }
                }
            }

            try {
                val cachedFile = block(onProgress)
                val finishedAt = System.currentTimeMillis()
                val completed = updateAndGetTransfer(transferId) { current ->
                    val finalTotal = current.totalBytes ?: latestBytes.takeIf { it > 0L }
                    val finalTransferred = maxOf(latestBytes, finalTotal ?: 0L)
                    current.copy(
                        status = WorkspaceTransferStatus.COMPLETED,
                        transferredBytes = finalTransferred,
                        totalBytes = finalTotal,
                        bytesPerSecond = 0L,
                        finishedAtMillis = finishedAt,
                        cachedFile = cachedFile,
                    )
                }
                if (completed != null) {
                    _events.tryEmit(WorkspaceFileTransferEvent.Completed(completed))
                    if (kind == WorkspaceTransferKind.EXPORT || shouldStartForeground) {
                        runCatching { notifyResult(completed) }
                    }
                }
                if (cachedFile != null && onReady != null) {
                    withContext(mainDispatcher) {
                        runCatching { onReady(cachedFile) }
                    }
                }
            } catch (cancelled: CancellationException) {
                val cancelledTransfer = updateAndGetTransfer(transferId) { current ->
                    current.copy(
                        status = WorkspaceTransferStatus.CANCELLED,
                        bytesPerSecond = 0L,
                        finishedAtMillis = System.currentTimeMillis(),
                    )
                }
                if (cancelledTransfer != null) {
                    _events.tryEmit(WorkspaceFileTransferEvent.Cancelled(cancelledTransfer))
                }
                throw cancelled
            } catch (error: Throwable) {
                val message = runCatching {
                    error.workspaceErrorMessage(context.resources)
                        ?: context.getString(R.string.workspace_export_files_failed)
                }.getOrElse { error.message ?: "Export failed" }
                val failed = updateAndGetTransfer(transferId) { current ->
                    current.copy(
                        status = WorkspaceTransferStatus.FAILED,
                        bytesPerSecond = 0L,
                        finishedAtMillis = System.currentTimeMillis(),
                        errorMessage = message,
                    )
                }
                if (failed != null) {
                    _events.tryEmit(WorkspaceFileTransferEvent.Failed(failed))
                    if (kind == WorkspaceTransferKind.EXPORT || shouldStartForeground) {
                        runCatching { notifyResult(failed) }
                    }
                }
            } finally {
                activeJobs.remove(transferId, job)
            }
        }
        activeJobs[transferId] = job
        job.start()
        return transferId
    }

    private fun upsertTransfer(transfer: WorkspaceFileTransfer) {
        _transfers.update { current -> pruneTransfers(listOf(transfer) + current) }
    }

    private fun updateTransfer(transferId: String, transform: (WorkspaceFileTransfer) -> WorkspaceFileTransfer) {
        _transfers.update { current ->
            var changed = false
            val next = current.map { item ->
                if (item.id == transferId) {
                    changed = true
                    transform(item)
                } else item
            }
            if (changed) pruneTransfers(next) else current
        }
    }

    private fun updateAndGetTransfer(
        transferId: String,
        transform: (WorkspaceFileTransfer) -> WorkspaceFileTransfer,
    ): WorkspaceFileTransfer? {
        var updated: WorkspaceFileTransfer? = null
        _transfers.update { current ->
            val next = current.map { item ->
                if (item.id == transferId) {
                    transform(item).also { updated = it }
                } else item
            }
            pruneTransfers(next)
        }
        return updated
    }

    private fun pruneTransfers(list: List<WorkspaceFileTransfer>): List<WorkspaceFileTransfer> {
        val active = list.filter { it.isActive }
        val terminal = list.filterNot { it.isActive }
            .sortedByDescending { it.finishedAtMillis ?: it.startedAtMillis }
            .take(MAX_RETAINED_TERMINAL_TRANSFERS)
        return active + terminal
    }

    private class SlidingRateTracker {
        private data class Sample(val nanos: Long, val bytes: Long)
        private val samples = ArrayDeque<Sample>()

        @Synchronized
        fun sample(nowNanos: Long, bytes: Long): Long {
            samples.addLast(Sample(nowNanos, bytes))
            val cutoff = nowNanos - RATE_WINDOW_NANOS
            while (samples.size > 2 && samples.first().nanos < cutoff) {
                samples.removeFirst()
            }
            val oldest = samples.first()
            val dtNanos = nowNanos - oldest.nanos
            if (dtNanos < MIN_RATE_SAMPLE_NANOS) return 0L
            val dBytes = (bytes - oldest.bytes).coerceAtLeast(0L)
            return ((dBytes * 1_000_000_000.0) / dtNanos).toLong()
        }
    }

    companion object {
        private const val EXPORT_OUTPUT_BUFFER_BYTES = 256 * 1024
        private const val FOREGROUND_SERVICE_MIN_BYTES = 256L * 1024
        private const val PROGRESS_UI_INTERVAL_NANOS = 200_000_000L
        private const val RATE_WINDOW_NANOS = 2_000_000_000L
        private const val MIN_RATE_SAMPLE_NANOS = 150_000_000L
        private const val MAX_RETAINED_TERMINAL_TRANSFERS = 3
    }
}

internal fun deleteIncompleteExportUri(context: Context, uri: Uri) {
    val deletedByDocuments = runCatching {
        DocumentsContract.isDocumentUri(context, uri) &&
            DocumentsContract.deleteDocument(context.contentResolver, uri)
    }.getOrDefault(false)
    if (!deletedByDocuments) {
        runCatching { context.contentResolver.delete(uri, null, null) }
    }
}
