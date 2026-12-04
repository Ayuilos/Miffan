package me.ayuilos.miffan.data.ai

import me.ayuilos.miffan.data.audit.AuditRepository
import me.ayuilos.miffan.data.audit.waitForApproval
import me.ayuilos.miffan.data.audit.recordAutomaticApproval
import me.rerere.ai.ui.ToolDecision
import me.rerere.ai.ui.recordDecision
import me.ayuilos.miffan.data.revision.RevisionOrigin
import me.ayuilos.miffan.data.revision.RevisionAuthor
import me.ayuilos.miffan.data.model.MessageRef
import kotlinx.coroutines.withContext
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.update
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.limitContext
import me.ayuilos.miffan.R
import me.ayuilos.miffan.data.ai.transformers.InputMessageTransformer
import me.ayuilos.miffan.data.ai.transformers.MessageTransformer
import me.ayuilos.miffan.data.ai.transformers.OutputMessageTransformer
import me.ayuilos.miffan.data.ai.transformers.onGenerationFinish
import me.ayuilos.miffan.data.ai.transformers.transforms
import me.ayuilos.miffan.data.ai.transformers.visualTransforms
import me.ayuilos.miffan.data.ai.tools.buildMemoryTools
import me.ayuilos.miffan.data.ai.tools.WorkspaceToolTargetBinder
import me.ayuilos.miffan.data.ai.tools.executeToolWithTargetGuard
import me.ayuilos.miffan.data.datastore.Settings
import me.ayuilos.miffan.data.datastore.findProvider
import me.ayuilos.miffan.data.files.FileFolders
import me.ayuilos.miffan.data.model.Assistant
import me.ayuilos.miffan.data.model.AssistantMemory
import me.ayuilos.miffan.data.repository.MemoryRepository
import me.rerere.workspace.WorkspaceManager
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "GenerationHandler"
private const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024

// 搜索结果的体积由用户设置的结果数决定，且结果列表 UI 与引用跳转都依赖完整的 JSON 结构，不参与截断
private val TOOLS_WITHOUT_OUTPUT_TRUNCATION = setOf("search_web")
private const val MAX_PROVIDER_NETWORK_RETRIES = 3
private const val INITIAL_PROVIDER_RETRY_DELAY_MS = 1_000L

/** Calls of one batch that may run side by side (see [Tool.concurrent]) share this many slots. */
private const val MAX_CONCURRENT_TOOL_CALLS = 3

/** A streamed reply reaches the screen at most once per frame of a 60 Hz display. */
private const val STREAM_UPDATE_INTERVAL_MS = 16L

private class StreamChunkHandlingException(cause: Throwable) : RuntimeException(cause)

/** How a provider's stream ended when it did not end well; travels behind the chunks that came before it. */
private class StreamFailure(val cause: Throwable)

@Serializable
sealed interface GenerationChunk {
    data class Messages(
        val messages: List<UIMessage>
    ) : GenerationChunk

    /**
     * The reply so far is worth saving: a call that may have changed something has its result, or a batch of reads
     * is in. A turn cut short after this is picked up from here rather than run again from the start.
     */
    data object Checkpoint : GenerationChunk
}

class GenerationHandler(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val json: Json,
    private val memoryRepo: MemoryRepository,
    private val workspaceManager: WorkspaceManager,
    private val auditRepository: AuditRepository,
) {
    fun generateText(
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer> = emptyList(),
        outputTransformers: List<OutputMessageTransformer> = emptyList(),
        assistant: Assistant,
        memories: List<AssistantMemory>? = null,
        tools: List<Tool> = emptyList(),
        /** Read again at every step, for tools that load during the generation. */
        dynamicTools: () -> List<Tool> = { emptyList() },
        maxSteps: Int = 256,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        /** True once the provider answered the current request; false again while the next request (or a retry) is on its way. */
        connected: MutableStateFlow<Boolean> = MutableStateFlow(false),
        /** When each tool call now executing started (epoch millis), by tool call id. */
        runningTools: MutableStateFlow<Map<String, Long>> = MutableStateFlow(emptyMap()),
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        localToolOutputRoot: String? = assistant.workspaceId?.toString(),
        /** Summaries of earlier IM thread segments, appended to the system prompt. */
        threadContext: String? = null,
        access: AgentAccess,
        memoryTrigger: MessageRef? = null,
    ): Flow<GenerationChunk> = flow {
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val providerImpl = providerManager.getProviderByType(provider)

        var messages: List<UIMessage> = messages
        // Memory changes in this turn are attributed to the user message that started it.
        val memoryOrigin = RevisionOrigin(
            author = RevisionAuthor.AGENT,
            trigger = memoryTrigger,
        )

        for (stepIndex in 0 until maxSteps) {
            Log.i(TAG, "streamText: start step #$stepIndex (${model.id})")

            val toolsInternal = buildList {
                if (access.ownerInitiated && assistant.enableMemory) {
                    val memoryAssistantId = access.memoryOwnerId
                    buildMemoryTools(
                        json = json,
                        onCreation = { content ->
                            withContext(memoryOrigin) { memoryRepo.addMemory(memoryAssistantId, content) }
                        },
                        onUpdate = { id, content ->
                            withContext(memoryOrigin) { memoryRepo.updateContent(id, content, access) }
                        },
                        onDelete = { id ->
                            withContext(memoryOrigin) { memoryRepo.deleteMemory(id, access) }
                        }
                    ).let(this::addAll)
                }
                addAll(tools)
                addAll(dynamicTools())
            }
            val targetBinder = WorkspaceToolTargetBinder(messages, toolsInternal)

            // Check if we have tool calls ready to continue after user interaction.
            val pendingTools = messages.lastOrNull()?.getTools()?.filter {
                it.canResumeExecution
            } ?: emptyList()

            val toolsToProcess: List<UIMessagePart.Tool>

            // Skip generation if we have approved/denied tool calls to handle
            if (pendingTools.isEmpty()) {
                generateInternal(
                    assistant = assistant,
                    settings = settings,
                    messages = messages,
                    onUpdateMessages = {
                        messages = targetBinder.bind(it).transforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings
                        )
                        emit(
                            GenerationChunk.Messages(
                                messages.visualTransforms(
                                    transformers = outputTransformers,
                                    context = context,
                                    model = model,
                                    assistant = assistant,
                                    settings = settings
                                )
                            )
                        )
                    },
                    transformers = inputTransformers,
                    model = model,
                    providerImpl = providerImpl,
                    provider = provider,
                    tools = toolsInternal,
                    memories = memories ?: emptyList(),
                    stream = assistant.streamOutput,
                    processingStatus = processingStatus,
                    connected = connected,
                    conversationSystemPrompt = conversationSystemPrompt,
                    conversationId = conversationId,
                    conversationModeInjectionIds = conversationModeInjectionIds,
                    conversationLorebookIds = conversationLorebookIds,
                    workspaceCwd = workspaceCwd,
                    targetBinder = targetBinder,
                    threadContext = threadContext,
                )
                messages = messages.visualTransforms(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings
                )
                messages = messages.onGenerationFinish(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings
                )
                messages = messages.slice(0 until messages.lastIndex) + messages.last().copy(
                    finishedAt = Clock.System.now()
                        .toLocalDateTime(TimeZone.currentSystemDefault())
                )
                emit(GenerationChunk.Messages(messages))

                val tools = targetBinder.newTools(messages).filter { !it.isExecuted }
                if (tools.isEmpty()) {
                    // no tool calls, break
                    break
                }

                // Check for tools that need approval
                var hasPendingApproval = false
                val updatedTools = tools.map { tool ->
                    val toolDef = toolsInternal.find { it.name == tool.toolName }
                    when {
                        // Tool needs approval and state is Auto -> set to Pending
                        toolDef?.needsApproval(tool.inputAsJson()) == true &&
                            tool.approvalState is ToolApprovalState.Auto -> {
                            hasPendingApproval = true
                            tool.waitForApproval(Clock.System.now().toEpochMilliseconds(), toolDef.approvalReason).copy(
                                terminalRequestId = if (tool.toolName == "workspace_terminal") {
                                    java.util.UUID.randomUUID().toString()
                                } else null,
                            )
                        }
                        // State is Pending -> keep waiting
                        tool.approvalState is ToolApprovalState.Pending -> {
                            hasPendingApproval = true
                            tool
                        }

                        else -> tool
                    }
                }

                // If any tools were updated to Pending, update the message and break
                if (updatedTools != tools) {
                    val lastMessage = messages.last()
                    val newToolIndexes = targetBinder.newToolPartIndexes(lastMessage)
                    val updatedParts = lastMessage.parts.mapIndexed { index, part ->
                        if (index in newToolIndexes && part is UIMessagePart.Tool) {
                            updatedTools.find { it.toolCallId == part.toolCallId } ?: part
                        } else {
                            part
                        }
                    }
                    messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
                    emit(GenerationChunk.Messages(messages))
                }

                // If there are pending approvals, break and wait for user
                if (hasPendingApproval) {
                    Log.i(TAG, "generateText: waiting for tool approval")
                    break
                }

                toolsToProcess = updatedTools
            } else {
                // Resuming after user interaction - use the resumable tools directly.
                Log.i(TAG, "generateText: resuming with ${pendingTools.size} resumable tools")
                toolsToProcess = messages.last().getTools().filter { it.canResumeExecution }
            }

            // Handle tools (execute approved tools, handle denied tools)
            val executedTools = arrayListOf<UIMessagePart.Tool>()
            // Update last message with executed tools (NOT create TOOL message)
            suspend fun publishExecutedTools() {
                val lastMessage = messages.last()
                val newToolIndexes = if (pendingTools.isEmpty()) {
                    targetBinder.newToolPartIndexes(lastMessage)
                } else {
                    lastMessage.parts.indices.toSet()
                }
                val updatedParts = lastMessage.parts.mapIndexed { index, part ->
                    if (index in newToolIndexes && part is UIMessagePart.Tool) {
                        executedTools.find { it.toolCallId == part.toolCallId } ?: part
                    } else part
                }
                messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
                emit(
                    GenerationChunk.Messages(
                        messages.transforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings
                        )
                    )
                )
            }
            suspend fun execute(tool: UIMessagePart.Tool): UIMessagePart.Tool {
                runningTools.update { it + (tool.toolCallId to Clock.System.now().toEpochMilliseconds()) }
                return runCatching {
                    val toolDef = toolsInternal.find { toolDef -> toolDef.name == tool.toolName }
                    val args = runCatching {
                        json.parseToJsonElement(tool.input.ifBlank { "{}" })
                    }.getOrElse {
                        error("Invalid tool arguments JSON for ${tool.toolName}: ${it.message}")
                    }
                    Log.i(TAG, "generateText: executing tool ${tool.toolName} with args: $args")
                    val result = withContext(me.ayuilos.miffan.data.revision.CurrentToolCall(tool.toolCallId,
                        approved = tool.approvalState is ToolApprovalState.Approved)) {
                        executeToolWithTargetGuard(tool, toolDef, args)
                    }
                    val hasShellAccess = toolsInternal.any { it.name == "workspace_shell" }
                    val annotatedResult = me.ayuilos.miffan.data.ai.tools.appendCardEditNoteToToolOutput(
                        tool = tool,
                        output = result,
                    )
                    tool.copy(
                        output = maybeTruncateToolOutput(
                            tool = tool,
                            output = annotatedResult,
                            hasShellAccess = hasShellAccess,
                            workspaceRoot = localToolOutputRoot,
                        )
                    )
                }.also { _ ->
                    runningTools.update { it - tool.toolCallId }
                }.getOrElse {
                    // 取消必须向上传播，否则停止生成会被误报为工具执行错误
                    if (it is CancellationException) throw it
                    it.printStackTrace()
                    tool.copy(
                        output = listOf(
                            UIMessagePart.Text(
                                json.encodeToString(
                                    buildJsonObject {
                                        put(
                                            "error",
                                            JsonPrimitive(buildString {
                                                append("[${it.javaClass.name}] ${it.message}")
                                                append("\n${it.stackTraceToString()}")
                                            })
                                        )
                                    }
                                )
                            )
                        )
                    )
                }
            }
            val sideBySide = arrayListOf<UIMessagePart.Tool>()
            suspend fun executeSideBySide() {
                val calls = sideBySide.toList()
                sideBySide.clear()
                if (calls.isEmpty()) return
                if (calls.size == 1) {
                    executedTools += execute(calls.single())
                    publishExecutedTools()
                } else coroutineScope {
                    val results = Channel<UIMessagePart.Tool>(calls.size)
                    val slots = Semaphore(MAX_CONCURRENT_TOOL_CALLS)
                    calls.forEach { call -> launch { results.send(slots.withPermit { execute(call) }) } }
                    repeat(calls.size) {
                        executedTools += results.receive()
                        publishExecutedTools()
                    }
                }
                emit(GenerationChunk.Checkpoint)
            }
            toolsToProcess.forEach { originalTool ->
                val definition = toolsInternal.find { it.name == originalTool.toolName }
                val tool = originalTool.recordAutomaticApproval(definition, Clock.System.now().toEpochMilliseconds())
                if (tool != originalTool) {
                    messages = messages.dropLast(1) + messages.last().copy(parts = messages.last().parts.map {
                        if (it === originalTool) tool else it
                    })
                    auditRepository.recordApproval(assistant.id, conversationId, messages.last().id, tool)
                    emit(GenerationChunk.Messages(messages))
                }
                if (definition?.concurrent == true &&
                    (tool.approvalState is ToolApprovalState.Auto || tool.approvalState is ToolApprovalState.Approved)
                ) {
                    sideBySide += tool
                    return@forEach
                }
                executeSideBySide()
                val executedBefore = executedTools.size
                when (tool.approvalState) {
                    is ToolApprovalState.Denied -> {
                        // Tool was denied by user
                        val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                        executedTools += tool.copy(
                            output = listOf(
                                UIMessagePart.Text(
                                    json.encodeToString(
                                        buildJsonObject {
                                            put(
                                                "error",
                                                JsonPrimitive("Tool execution denied by user. Reason: ${reason.ifBlank { "No reason provided" }}")
                                            )
                                        }
                                    )
                                )
                            )
                        )
                    }

                    is ToolApprovalState.Answered -> {
                        // Tool was answered by user (e.g., ask_user tool)
                        val answer = (tool.approvalState as ToolApprovalState.Answered).answer
                        executedTools += tool.copy(
                            output = listOf(
                                UIMessagePart.Text(answer)
                            )
                        )
                    }

                    is ToolApprovalState.Pending -> {
                        // Should not reach here, but just in case
                    }

                    else -> {
                        // Auto or Approved - execute the tool
                        executedTools += execute(tool)
                    }
                }
                if (executedTools.size > executedBefore) {
                    publishExecutedTools()
                    emit(GenerationChunk.Checkpoint)
                }
            }
            executeSideBySide()

            if (executedTools.isEmpty()) {
                // No results to add (all tools were pending)
                break
            }
        }

    }
        // flowOn hands updates over through a buffer, and a failing producer cancels the collector with updates still
        // in it: the end of a reply that broke off was lost. The failure travels as an element behind those updates
        // and is thrown again on the other side, as the same exception.
        .map<GenerationChunk, Any> { it }.catch { emit(StreamFailure(it)) }
        .flowOn(Dispatchers.IO)
        .map { if (it is StreamFailure) throw it.cause else it as GenerationChunk }

    private suspend fun generateInternal(
        assistant: Assistant,
        settings: Settings,
        messages: List<UIMessage>,
        onUpdateMessages: suspend (List<UIMessage>) -> Unit,
        transformers: List<MessageTransformer>,
        model: Model,
        providerImpl: Provider<ProviderSetting>,
        provider: ProviderSetting,
        tools: List<Tool>,
        memories: List<AssistantMemory>,
        stream: Boolean,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        connected: MutableStateFlow<Boolean> = MutableStateFlow(false),
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        targetBinder: WorkspaceToolTargetBinder,
        threadContext: String? = null,
    ) {
        val internalMessages = buildList {
            val system = buildString {
                val effectiveSystemPrompt =
                    if (assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()) {
                        conversationSystemPrompt
                    } else {
                        assistant.systemPrompt
                    }
                if (effectiveSystemPrompt.isNotBlank()) {
                    append(effectiveSystemPrompt)
                }
                if (assistant.learnedPreferences.isNotBlank()) {
                    appendLine()
                    appendLine("<learned_preferences>")
                    appendLine("The user asked you to keep these preferences:")
                    appendLine(assistant.learnedPreferences.trim())
                    append("</learned_preferences>")
                }

                // 记忆
                if (assistant.enableMemory) {
                    appendLine()
                    append(buildMemoryPrompt(memories = memories))
                }
                if (!threadContext.isNullOrBlank()) {
                    appendLine()
                    append(threadContext)
                }
                // 工具prompt
                tools.forEach { tool ->
                    appendLine()
                    append(tool.systemPrompt(model, messages))
                }
            }
            if (system.isNotBlank()) {
                add(UIMessage.system(prompt = system).copy(isSynthetic = true))
            }
            addAll(messages.limitContext(assistant.contextMessageLimit))
        }.transforms(
            transformers = transformers,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
            conversationModeInjectionIds = conversationModeInjectionIds,
            conversationLorebookIds = conversationLorebookIds,
            processingStatus = processingStatus,
            workspaceCwd = workspaceCwd,
            conversationId = conversationId,
        )

        var messages: List<UIMessage> = messages
        val params = TextGenerationParams(
            model = model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            tools = tools,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(model.customBodies)
            },
            sessionId = conversationId?.toString(),
        )
        try {
            if (stream) {
                // 每次重试都从本次模型调用开始前的消息快照重新合并，避免将重试响应
                // 追加到已经展示的半截回复后面。预先创建助手消息可让所有尝试复用同一 ID，
                // ChatService 因而会覆盖当前分支，而不是创建新的候选消息。
                val responseBaseMessages =
                    if (messages.lastOrNull()?.role == MessageRole.ASSISTANT) {
                        messages
                    } else {
                        messages + UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = emptyList(),
                            modelId = model.id,
                        )
                    }
                var retryCount = 0

                while (true) {
                    connected.value = false
                    targetBinder.beginAttempt()
                    val streamChunkHandler = StreamChunkHandler(model)
                    var attemptMessages = responseBaseMessages
                    try {
                        coroutineScope {
                            // A fast model sends several chunks per frame. Everything downstream of one update
                            // (transformers, the conversation, the timeline, the screen) works on the whole reply,
                            // so chunks that have already arrived are merged first and shown together, and the
                            // next update waits a frame for more. Nothing is dropped and nothing waits longer.
                            // A failing stream arrives as its last element instead of failing the scope: the
                            // chunks that came before it are still waiting here and must be shown first.
                            val chunks = providerImpl.streamText(
                                providerSetting = provider,
                                messages = internalMessages,
                                params = params
                            ).map<StreamChunk, Any> { it }.catch { emit(StreamFailure(it)) }.produceIn(this)
                            for (first in chunks) {
                                var next: Any? = first
                                var changed = false
                                var failure: Throwable? = null
                                try {
                                    while (next != null) {
                                        when (val chunk = next) {
                                            is StreamFailure -> failure = chunk.cause
                                            is StreamChunk.Connected -> connected.value = true
                                            is StreamChunk -> {
                                                attemptMessages = targetBinder.bind(streamChunkHandler.handle(attemptMessages, chunk))
                                                changed = true
                                            }
                                        }
                                        next = if (failure == null) chunks.tryReceive().getOrNull() else null
                                    }
                                    if (changed) {
                                        if (retryCount > 0) {
                                            processingStatus.value = null
                                        }
                                        onUpdateMessages(attemptMessages)
                                    }
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Throwable) {
                                    // 下游消息转换或 UI 更新失败不属于网络故障，不能重放模型请求。
                                    throw StreamChunkHandlingException(error)
                                }
                                failure?.let { throw it }
                                if (changed) delay(STREAM_UPDATE_INTERVAL_MS)
                            }
                        }
                        messages = attemptMessages
                        break
                    } catch (error: Throwable) {
                        if (error is StreamChunkHandlingException) {
                            throw error.cause ?: error
                        }
                        connected.value = false
                        retryCount = awaitNetworkRetryOrThrow(
                            error = error,
                            retryCount = retryCount,
                            processingStatus = processingStatus,
                            enabled = settings.networkSetting.enableAutoRetry,
                        )
                    }
                }
            } else {
                // A blocking request has no early answer to wait for, so it reads as the model working.
                connected.value = true
                val result = executeProviderRequestWithRetry(
                    processingStatus = processingStatus,
                    enabled = settings.networkSetting.enableAutoRetry,
                ) {
                    providerImpl.generateText(
                        providerSetting = provider,
                        messages = internalMessages,
                        params = params,
                    )
                }
                messages = targetBinder.bind(messages.handleTextGenerationResult(result = result, model = model))
                onUpdateMessages(messages)
            }
        } finally {
            processingStatus.value = null
            connected.value = false
        }
    }

    private suspend fun <T> executeProviderRequestWithRetry(
        processingStatus: MutableStateFlow<String?>,
        enabled: Boolean,
        block: suspend () -> T,
    ): T {
        var retryCount = 0
        while (true) {
            try {
                return block()
            } catch (error: Throwable) {
                retryCount = awaitNetworkRetryOrThrow(
                    error = error,
                    retryCount = retryCount,
                    processingStatus = processingStatus,
                    enabled = enabled,
                )
            }
        }
    }

    private suspend fun awaitNetworkRetryOrThrow(
        error: Throwable,
        retryCount: Int,
        processingStatus: MutableStateFlow<String?>,
        enabled: Boolean,
    ): Int {
        // 用户主动停止生成时，底层连接也可能以 IOException("canceled") 收尾；
        // 先检查协程状态，确保取消不会被当作网络波动重新拉起。
        currentCoroutineContext().ensureActive()
        if (!enabled || error !is IOException || retryCount >= MAX_PROVIDER_NETWORK_RETRIES) {
            throw error
        }

        val nextRetryCount = retryCount + 1
        val retryDelay = INITIAL_PROVIDER_RETRY_DELAY_MS shl retryCount
        processingStatus.value = context.getString(
            R.string.chat_generation_network_retrying,
            getNetworkErrorMessage(error),
            nextRetryCount,
            MAX_PROVIDER_NETWORK_RETRIES,
        )
        Log.w(
            TAG,
            "Provider connection failed, retrying in ${retryDelay}ms " +
                    "($nextRetryCount/$MAX_PROVIDER_NETWORK_RETRIES)",
            error,
        )
        delay(retryDelay)
        return nextRetryCount
    }

    private fun getNetworkErrorMessage(error: IOException): String {
        val messageRes = when (error) {
            is UnknownHostException -> R.string.chat_generation_network_unknown_host
            is SocketTimeoutException -> R.string.chat_generation_network_timeout
            is ConnectException, is NoRouteToHostException -> R.string.chat_generation_network_unreachable
            else -> R.string.chat_generation_network_disconnected
        }
        return context.getString(messageRes)
    }

    private fun maybeTruncateToolOutput(
        tool: UIMessagePart.Tool,
        output: List<UIMessagePart>,
        hasShellAccess: Boolean,
        workspaceRoot: String?,
    ): List<UIMessagePart> {
        if (tool.toolName in TOOLS_WITHOUT_OUTPUT_TRUNCATION) return output

        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val nonTextParts = output.filter { it !is UIMessagePart.Text }
        val totalChars = textParts.sumOf { it.text.length }

        if (totalChars <= MAX_TOOL_OUTPUT_CHARS || !hasShellAccess) return output

        Log.i(TAG, "maybeTruncateToolOutput: truncating tool output ($totalChars chars)")

        val fullText = textParts.joinToString("\n") { it.text }
        val preview = fullText.take(TOOL_OUTPUT_PREVIEW_CHARS)

        val fileName = "${Uuid.random()}.txt"
        val saved = workspaceRoot?.let { root ->
            runCatching { workspaceManager.writeToolOutput(root, fileName, fullText) }
        }

        return listOf(
            UIMessagePart.Text(
                buildString {
                    appendLine("[Tool output truncated: $totalChars characters total]")
                    if (saved?.isSuccess == true) {
                        appendLine("Full output saved to: /tool_outputs/$fileName")
                        appendLine("Use `workspace_read_file` to read `/tool_outputs/$fileName`.")
                        appendLine("`/tool_outputs` is intentionally not mounted into `workspace_shell`.")
                    } else {
                        appendLine(
                            "Full output was not persisted: " +
                                (saved?.exceptionOrNull()?.message
                                    ?: "this workspace has no local tool-output store; narrow the command output or save it to a project file")
                        )
                    }
                    appendLine()
                    append(preview)
                }
            )
        ) + nonTextParts
    }

}
