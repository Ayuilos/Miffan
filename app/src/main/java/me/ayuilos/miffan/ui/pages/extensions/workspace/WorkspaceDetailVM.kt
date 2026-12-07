package me.ayuilos.miffan.ui.pages.extensions.workspace

import android.content.res.Resources
import me.ayuilos.miffan.utils.workspaceErrorMessage
import me.ayuilos.miffan.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import android.net.Uri
import android.content.ContentResolver
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import me.ayuilos.miffan.data.db.entity.WorkspaceEntity
import me.ayuilos.miffan.data.db.entity.RemoteHostEntity
import me.ayuilos.miffan.data.files.SkillManager
import me.ayuilos.miffan.data.files.SkillMetadata
import me.ayuilos.miffan.data.repository.WorkspaceFileTransfer
import me.ayuilos.miffan.data.repository.WorkspaceFileTransferEvent
import me.ayuilos.miffan.data.repository.WorkspaceFileTransferManager
import me.ayuilos.miffan.data.repository.WorkspaceLocateRequest
import me.ayuilos.miffan.data.repository.WorkspaceRepository
import me.ayuilos.miffan.data.repository.WorkspaceTransferKind
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstallStage
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.RemoteHostKey

class WorkspaceDetailVM(
    private val args: WorkspaceDetailArgs,
    private val repository: WorkspaceRepository,
    private val skillManager: SkillManager,
    private val workspaceStrings: Resources,
    private val transferManager: WorkspaceFileTransferManager? = null,
) : ViewModel() {
    val remoteHostStates = repository.remoteHostStates
    val remoteWorkspaceStates = repository.remoteWorkspaceStates
    val remoteConnectionStates = repository.remoteConnectionStates
    private val id = args.id
    private val scopeId = args.scopeId
    private var filesLoadJob: Job? = null
    private var filesLoadGeneration = 0L

    val transfers: StateFlow<List<WorkspaceFileTransfer>> = transferManager?.transfers
        ?.map { list -> list.filter { it.workspaceId == id } }
        ?.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
        ?: MutableStateFlow(emptyList())

    val transferEvents: Flow<WorkspaceFileTransferEvent> = transferManager?.events
        ?.filter { it.transfer.workspaceId == id }
        ?: emptyFlow()

    val locateRequests: Flow<WorkspaceLocateRequest> = transferManager?.pendingLocateRequest
        ?.filterNotNull()
        ?.filter { it.workspaceId == id && it.scopeId == scopeId }
        ?: emptyFlow()

    fun consumeLocateRequest(request: WorkspaceLocateRequest): Boolean =
        transferManager?.consumeLocateRequest(request) ?: false

    private val _state = MutableStateFlow(WorkspaceDetailState(
        area = args.initialArea,
        path = args.initialPath.trim('/'),
        scopeId = args.scopeId,
        scopeName = args.scopeName,
        highlightedFileName = args.initialHighlightFile?.takeIf { it.isNotBlank() },
    ))
    val state = _state.asStateFlow()

    private val _terminalState = MutableStateFlow(WorkspaceTerminalState())
    val terminalState = _terminalState.asStateFlow()

    private val _installProgress = MutableStateFlow<RootfsInstallProgress?>(null)
    val installProgress = _installProgress.asStateFlow()

    private val _installError = MutableStateFlow<String?>(null)
    val installError = _installError.asStateFlow()

    init {
        if (args.loadFilesInitially) refresh() else reloadMetadataOnly()
    }

    fun selectArea(area: WorkspaceStorageArea) {
        if (state.value.workspace?.isRemote == true && area != WorkspaceStorageArea.FILES) return
        _state.update {
            it.copy(
                area = area,
                path = "",
                entries = emptyList(),
                searchQuery = "",
                highlightedFileName = null,
                error = null,
            )
        }
        refresh()
    }

    fun navigateTo(area: WorkspaceStorageArea, path: String) {
        val targetArea = resolveDetailArea(area, state.value.workspace?.isRemote == true)
        val targetPath = path.trim('/')
        if (state.value.area == targetArea && state.value.path == targetPath) return
        _state.update {
            it.copy(
                area = targetArea,
                path = targetPath,
                entries = emptyList(),
                searchQuery = "",
                highlightedFileName = null,
                error = null,
            )
        }
        refresh()
    }

    fun locateFile(area: WorkspaceStorageArea, directoryPath: String, fileName: String? = null) {
        val isRemote = state.value.workspace?.isRemote == true
        val targetArea = resolveDetailArea(area, isRemote)
        val targetPath = resolveDetailPath(area, directoryPath.trim('/'), isRemote, state.value.workspace?.remotePath).trim('/')
        val highlight = fileName?.takeIf { it.isNotBlank() }
        if (state.value.area == targetArea && state.value.path == targetPath) {
            _state.update { it.copy(searchQuery = "", highlightedFileName = highlight) }
            return
        }
        _state.update {
            it.copy(
                area = targetArea,
                path = targetPath,
                entries = emptyList(),
                searchQuery = "",
                highlightedFileName = highlight,
                error = null,
            )
        }
        refresh()
    }

    fun updateSearchQuery(query: String) {
        _state.update { it.copy(searchQuery = query) }
    }

    fun clearHighlight() {
        _state.update { if (it.highlightedFileName == null) it else it.copy(highlightedFileName = null) }
    }

    fun open(entry: WorkspaceFileEntry) {
        if (!entry.isDirectory) return
        _state.update {
            it.copy(
                path = entry.path,
                entries = emptyList(),
                searchQuery = "",
                highlightedFileName = null,
                error = null,
            )
        }
        refresh()
    }

    fun goUp() {
        val path = state.value.path
        if (path.isBlank()) return
        _state.update {
            it.copy(
                path = path.substringBeforeLast('/', missingDelimiterValue = ""),
                entries = emptyList(),
                searchQuery = "",
                highlightedFileName = null,
                error = null,
            )
        }
        refresh()
    }

    fun refresh() {
        val generation = ++filesLoadGeneration
        val area = state.value.area
        var path = state.value.path
        filesLoadJob?.cancel()
        _state.update { it.copy(loading = true, error = null) }
        filesLoadJob = viewModelScope.launch {
            try {
                val metadata = fetchWorkspaceMetadata()
                currentCoroutineContext().ensureActive()
                if (generation != filesLoadGeneration) return@launch
                val effectiveArea = resolveDetailArea(area, metadata.workspace?.isRemote == true)
                val effectivePath = resolveDetailPath(area, path, metadata.workspace?.isRemote == true, metadata.workspace?.remotePath)
                _state.update { current ->
                    if (generation != filesLoadGeneration || current.area != area || current.path != path) current
                    else current.withMetadata(metadata).copy(area = effectiveArea, path = effectivePath)
                }
                path = effectivePath
                if (generation != filesLoadGeneration) return@launch
                val entries = repository.listFiles(
                    id = id,
                    area = effectiveArea,
                    path = path,
                    scopeId = scopeId,
                )
                currentCoroutineContext().ensureActive()
                _state.update { current ->
                    if (generation != filesLoadGeneration || current.area != effectiveArea || current.path != path) current
                    else current.copy(entries = entries, loading = false, error = null)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                _state.update { current ->
                    if (generation != filesLoadGeneration || current.path != path) current
                    else current.copy(
                        entries = emptyList(),
                        loading = false,
                        error = error.workspaceErrorMessage(workspaceStrings) ?: workspaceStrings.getString(R.string.workspace_load_files_failed),
                    )
                }
            }
        }
    }

    fun openWorkspaceSkill(skill: SkillMetadata) {
        if (skill.workspaceId != id || skill.workspaceScopeId != scopeId) return
        _state.update {
            it.copy(
                area = WorkspaceStorageArea.FILES,
                path = "${SkillManager.WORKSPACE_SKILLS_PATH}/${skill.skillDir.name}",
                entries = emptyList(),
                error = null,
            )
        }
        refresh()
    }

    fun delete(entry: WorkspaceFileEntry) {
        viewModelScope.launch {
            runCatching {
                repository.deleteFile(
                    id = id,
                    area = state.value.area,
                    path = entry.path,
                    recursive = entry.isDirectory,
                    scopeId = scopeId,
                )
            }.onSuccess {
                refresh()
            }.onFailure { error ->
                _state.update { it.copy(error = error.workspaceErrorMessage(workspaceStrings) ?: workspaceStrings.getString(R.string.skill_detail_page_delete_failed)) }
            }
        }
    }

    fun importFile(inputStream: InputStream, fileName: String) {
        viewModelScope.launch {
            runCatching {
                repository.importFile(
                    id = id,
                    area = state.value.area,
                    destinationPath = state.value.path,
                    fileName = fileName,
                    inputStream = inputStream,
                    scopeId = scopeId,
                )
            }.onSuccess {
                refresh()
            }.onFailure { error ->
                _state.update { it.copy(error = error.workspaceErrorMessage(workspaceStrings) ?: workspaceStrings.getString(R.string.text_area_import_failed)) }
            }
        }
    }

    fun cancelTransfer(transferId: String) {
        transferManager?.cancel(transferId)
    }

    fun dismissTransfer(transferId: String) {
        transferManager?.dismiss(transferId)
    }

    fun exportFile(entry: WorkspaceFileEntry, uri: Uri, resolver: ContentResolver) {
        val manager = transferManager
        if (manager != null) {
            manager.exportToUri(
                workspaceId = id,
                area = state.value.area,
                path = entry.path,
                fileName = entry.name,
                expectedSizeBytes = entry.sizeBytes.takeIf { it > 0L },
                uri = uri,
                scopeId = scopeId,
                isRemote = state.value.workspace?.isRemote == true,
            )
            return
        }
        viewModelScope.launch {
            runCatching {
                var succeeded = false
                try {
                    // Some ROMs' document pickers return a Uri that was never created; opening it throws.
                    val outputStream = withContext(Dispatchers.IO) { resolver.openOutputStream(uri) }
                        ?: error("Cannot open $uri")
                    withContext(Dispatchers.IO) {
                        outputStream.use { raw ->
                            BufferedOutputStream(raw, 256 * 1024).use { buffered ->
                                repository.exportFile(
                                    id = id,
                                    area = state.value.area,
                                    path = entry.path,
                                    outputStream = buffered,
                                    scopeId = scopeId,
                                    expectedSizeBytes = entry.sizeBytes.takeIf { it > 0L },
                                )
                                buffered.flush()
                            }
                        }
                    }
                    succeeded = true
                } finally {
                    if (!succeeded) {
                        withContext(NonCancellable + Dispatchers.IO) {
                            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                        }
                    }
                }
            }.onFailure { error ->
                _state.update { it.copy(error = error.workspaceErrorMessage(workspaceStrings) ?: workspaceStrings.getString(R.string.workspace_export_files_failed)) }
            }
        }
    }

    private fun buildIsolatedShareFile(cacheDir: File, entry: WorkspaceFileEntry): File {
        val safeName = entry.name
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .takeUnless { it.isBlank() || it == "." || it == ".." }
            ?: "file"
        val key = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$id\u0000$scopeId\u0000${state.value.area.name}\u0000${entry.path}".toByteArray())
            .take(12)
            .joinToString("") { byte -> "%02x".format(byte) }
        val dir = File(cacheDir, "workspace_share/$key").apply { mkdirs() }
        return File(dir, safeName)
    }

    /**
     * 把当前区域下的文件导出到 cacheDir 的隔离临时文件.
     * 走 [WorkspaceFileTransferManager] 时返回 transferId，由页面监听 [transferEvents] 在前台触发分享，
     * 避免应用级协程捕获 Activity Context 导致内存泄漏；无 manager 回退路径则通过 [onReady] 回调。
     */
    fun exportToCacheFile(
        entry: WorkspaceFileEntry,
        cacheDir: File,
        onReady: ((File) -> Unit)? = null,
    ): String? {
        val file = buildIsolatedShareFile(cacheDir, entry)
        val manager = transferManager
        if (manager != null) {
            return manager.exportToCache(
                workspaceId = id,
                area = state.value.area,
                path = entry.path,
                fileName = entry.name,
                expectedSizeBytes = entry.sizeBytes.takeIf { it > 0L },
                targetFile = file,
                kind = WorkspaceTransferKind.CACHE_SHARE,
                scopeId = scopeId,
                isRemote = state.value.workspace?.isRemote == true,
                onReady = null,
            )
        }
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    file.outputStream().use { raw ->
                        BufferedOutputStream(raw, 256 * 1024).use { buffered ->
                            repository.exportFile(
                                id = id,
                                area = state.value.area,
                                path = entry.path,
                                outputStream = buffered,
                                scopeId = scopeId,
                                expectedSizeBytes = entry.sizeBytes.takeIf { it > 0L },
                            )
                            buffered.flush()
                        }
                    }
                }
                file
            }.onSuccess { readyFile ->
                onReady?.invoke(readyFile)
            }.onFailure { error ->
                _state.update { it.copy(error = error.workspaceErrorMessage(workspaceStrings) ?: workspaceStrings.getString(R.string.workspace_export_files_failed)) }
            }
        }
        return null
    }

    fun setToolApproval(toolName: String, needsApproval: Boolean) {
        viewModelScope.launch {
            val workspace = state.value.workspace ?: return@launch
            try {
                repository.setToolApproval(workspace.id, toolName, needsApproval)
                refreshMetadata()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                _state.update { it.copy(error = error.workspaceErrorMessage(workspaceStrings) ?: workspaceStrings.getString(R.string.workspace_update_approval_failed)) }
            }
        }
    }

    fun discoverHostKey(onResult: (Result<RemoteHostKey>) -> Unit) {
        val hostId = state.value.remoteHost?.id ?: return onResult(Result.failure(IllegalStateException(workspaceStrings.getString(R.string.workspace_host_config_unavailable))))
        runRemoteCheck({ repository.discoverHostKey(hostId) }, onResult)
    }

    fun trustHostKey(fingerprint: String, onResult: (Result<Boolean>) -> Unit) {
        val hostId = state.value.remoteHost?.id ?: return onResult(Result.failure(IllegalStateException(workspaceStrings.getString(R.string.workspace_host_config_unavailable))))
        runRemoteCheck({ repository.trustHostKey(hostId, fingerprint) }, onResult)
    }

    fun testHost(onResult: (Result<Boolean>) -> Unit) {
        val hostId = state.value.remoteHost?.id ?: return onResult(Result.failure(IllegalStateException(workspaceStrings.getString(R.string.workspace_host_config_unavailable))))
        runRemoteCheck({ repository.testHost(hostId) }, onResult)
    }

    private fun <T> runRemoteCheck(block: suspend () -> T, onResult: (Result<T>) -> Unit) {
        viewModelScope.launch {
            val result = try {
                Result.success(block())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                Result.failure(error)
            }
            onResult(result)
            if (result.isSuccess) refreshMetadata()
        }
    }

    fun installRootfs() {
        viewModelScope.launch {
            _installError.value = null
            val workspace = state.value.workspace ?: return@launch
            if (workspace.isRemote) return@launch
            _installProgress.value = RootfsInstallProgress(stage = RootfsInstallStage.DOWNLOADING)
            try {
                repository.installRootfs(workspace.id) { progress ->
                    _installProgress.value = progress
                }
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (error: Throwable) {
                _installError.value = error.workspaceErrorMessage(workspaceStrings) ?: workspaceStrings.getString(R.string.workspace_detail_rootfs_install_failed)
            } finally {
                _installProgress.value = null
            }
        }
    }

    fun dismissInstallError() {
        _installError.value = null
    }

    fun executeTerminalCommand(command: String) {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return
        // 原子地完成「检查 running」与「置 running=true」, 避免两次快速提交并发启动两条命令
        val previous = _terminalState.getAndUpdate { state ->
            if (state.running) {
                state
            } else {
                state.copy(
                    running = true,
                    input = "",
                    history = state.history + WorkspaceTerminalEntry.Command(trimmed),
                )
            }
        }
        if (previous.running) return
        viewModelScope.launch {
            runCatching {
                repository.executeCommand(id, trimmed, scopeId = scopeId)
            }.onSuccess { result ->
                _terminalState.update {
                    it.copy(
                        running = false,
                        history = it.history + WorkspaceTerminalEntry.Result(result),
                    )
                }
            }.onFailure { error ->
                _terminalState.update {
                    it.copy(
                        running = false,
                        history = it.history + WorkspaceTerminalEntry.Error(error.workspaceErrorMessage(workspaceStrings) ?: workspaceStrings.getString(R.string.workspace_command_execution_failed)),
                    )
                }
            }
        }
    }

    fun updateTerminalInput(input: String) {
        _terminalState.update { it.copy(input = input) }
    }

    fun clearTerminal() {
        _terminalState.update { it.copy(history = emptyList()) }
    }

    private suspend fun fetchWorkspaceMetadata(): WorkspaceDetailMetadata {
        val workspace = repository.getById(id)
        val remoteHost = workspace?.remoteHostId?.let { repository.getHostById(it) }
        val skills = if (workspace == null || workspace.isRemote) {
            emptyList()
        } else {
            withContext(Dispatchers.IO) {
                skillManager.listWorkspaceSkills(
                    workspaceId = workspace.id,
                    workspaceRoot = workspace.root,
                    scopeId = scopeId,
                )
            }
        }
        currentCoroutineContext().ensureActive()
        return WorkspaceDetailMetadata(workspace, remoteHost, skills)
    }

    private suspend fun refreshMetadata() {
        try {
            val metadata = fetchWorkspaceMetadata()
            currentCoroutineContext().ensureActive()
            _state.update { it.withMetadata(metadata) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            currentCoroutineContext().ensureActive()
            _state.update { it.copy(error = error.workspaceErrorMessage(workspaceStrings) ?: workspaceStrings.getString(R.string.workspace_load_info_failed)) }
        }
    }

    fun reloadMetadataOnly() {
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                val metadata = fetchWorkspaceMetadata()
                currentCoroutineContext().ensureActive()
                _state.update { it.withMetadata(metadata).copy(loading = false, error = null) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                _state.update { it.copy(loading = false, error = error.workspaceErrorMessage(workspaceStrings) ?: workspaceStrings.getString(R.string.workspace_load_info_failed)) }
            }
        }
    }
}

private data class WorkspaceDetailMetadata(
    val workspace: WorkspaceEntity?,
    val remoteHost: RemoteHostEntity?,
    val skills: List<SkillMetadata>,
)

private fun WorkspaceDetailState.withMetadata(metadata: WorkspaceDetailMetadata): WorkspaceDetailState = copy(
    workspace = metadata.workspace,
    remoteHost = metadata.remoteHost,
    skills = metadata.skills,
)

internal fun resolveDetailArea(requested: WorkspaceStorageArea, isRemote: Boolean): WorkspaceStorageArea =
    if (isRemote) WorkspaceStorageArea.FILES else requested

/**
 * A remote workspace lists files relative to its folder. A location given as a full path on that computer
 * (a file preview of `/home/me/proj/out/a.txt` opens LINUX `home/me/proj/out`) is made relative to it,
 * instead of being appended to the folder a second time.
 */
internal fun resolveDetailPath(requested: WorkspaceStorageArea, path: String, isRemote: Boolean, remoteRoot: String?): String {
    if (!isRemote || requested != WorkspaceStorageArea.LINUX) return path
    val root = remoteRoot?.trim('/')?.takeIf { it.isNotEmpty() } ?: return path
    return when {
        path == root -> ""
        path.startsWith("$root/") -> path.removePrefix("$root/")
        else -> path
    }
}

internal fun filterWorkspaceEntries(
    entries: List<WorkspaceFileEntry>,
    query: String,
): List<WorkspaceFileEntry> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return entries
    val tokens = trimmed.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return entries
    return entries.filter { entry ->
        val name = entry.name.lowercase()
        tokens.all { token -> name.contains(token) }
    }
}

data class WorkspaceDetailState(
    val workspace: WorkspaceEntity? = null,
    val remoteHost: RemoteHostEntity? = null,
    val area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    val path: String = "",
    val entries: List<WorkspaceFileEntry> = emptyList(),
    val searchQuery: String = "",
    val highlightedFileName: String? = null,
    val skills: List<SkillMetadata> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val scopeId: String? = null,
    val scopeName: String? = null,
)

data class WorkspaceDetailArgs(
    val id: String,
    val scopeId: String? = null,
    val scopeName: String? = null,
    val initialArea: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    val initialPath: String = "",
    val initialHighlightFile: String? = null,
    val loadFilesInitially: Boolean = true,
)

data class WorkspaceTerminalState(
    val input: String = "",
    val running: Boolean = false,
    val history: List<WorkspaceTerminalEntry> = emptyList(),
)

sealed interface WorkspaceTerminalEntry {
    data class Command(val command: String) : WorkspaceTerminalEntry
    data class Result(val result: WorkspaceCommandResult) : WorkspaceTerminalEntry
    data class Error(val message: String) : WorkspaceTerminalEntry
}
