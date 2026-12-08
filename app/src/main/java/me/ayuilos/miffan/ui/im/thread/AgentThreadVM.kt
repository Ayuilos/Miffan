package me.ayuilos.miffan.ui.im.thread

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import me.ayuilos.miffan.data.repository.FavoriteRepository
import me.ayuilos.miffan.data.model.FavoriteType
import me.ayuilos.miffan.data.model.NodeFavoriteTarget
import me.ayuilos.miffan.data.favorite.NodeFavoriteAdapter
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.ayuilos.miffan.data.datastore.SettingsStore
import me.ayuilos.miffan.data.datastore.getAssistantById
import me.ayuilos.miffan.ui.im.ThinkTime
import me.ayuilos.miffan.ui.im.thinkingModelOf
import me.rerere.ai.core.ReasoningLevel
import me.ayuilos.miffan.data.model.Assistant
import me.ayuilos.miffan.data.model.Conversation
import me.ayuilos.miffan.data.model.MessageNode
import me.ayuilos.miffan.data.revision.RestoreResult
import me.ayuilos.miffan.data.revision.RevisionService
import me.ayuilos.miffan.data.thread.MergeResult
import me.ayuilos.miffan.data.thread.UndoableMerge
import me.ayuilos.miffan.data.thread.listPreviewText
import me.ayuilos.miffan.data.model.MessageOrigin
import me.ayuilos.miffan.data.model.PartnerChatKind
import me.ayuilos.miffan.data.partner.PartnerChatService
import me.ayuilos.miffan.data.db.dao.ThreadCatalogEntry
import me.ayuilos.miffan.data.thread.LiveSegmentHandoff
import me.ayuilos.miffan.data.thread.ThreadNotice
import me.ayuilos.miffan.data.thread.ThreadListState
import me.ayuilos.miffan.data.thread.ThreadNoticeSource
import me.ayuilos.miffan.data.thread.ThreadRepository
import me.ayuilos.miffan.data.thread.ThreadService
import me.ayuilos.miffan.data.thread.ThreadTimeline
import me.ayuilos.miffan.data.thread.TimelineItem
import me.ayuilos.miffan.service.ChatError
import me.ayuilos.miffan.service.ChatService
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.time.Instant
import kotlin.uuid.Uuid

/** A topic (segment) the user can filter the timeline to. */
data class ThreadTopic(
    val segmentId: Uuid,
    val title: String?,
    val topicIndex: Int,
    val preview: String = "",
    val speaker: MessageRole? = null,
    val updateAt: Instant = Instant.EPOCH,
)

private data class IndexedThreadSegments(
    val segments: List<Conversation>?,
    val indices: Map<Uuid, Int>,
    val earlier: Map<Uuid, Set<Uuid>>,
)

/**
 * Timeline items and whether the first page is already in them. They travel together so an empty
 * list is never read as an empty thread while the stored segments are still on their way in.
 */
data class ThreadTimelineState(val items: List<TimelineItem>, val loaded: Boolean)

@Immutable
data class ThreadPartnerApproval(
    val chatId: Uuid,
    val memberId: Uuid,
)

@Immutable
data class ThreadPartnerChatState(
    val directChatIds: Map<Uuid, Uuid> = emptyMap(),
    val approvalMembersByChat: Map<Uuid, Set<Uuid>> = emptyMap(),
    val pendingApprovals: List<ThreadPartnerApproval> = emptyList(),
    val pendingReplyIds: Set<Uuid> = emptySet(),
    val failedReplyIds: Set<Uuid> = emptySet(),
)

/**
 * State and actions of one assistant's IM timeline. The UI renders [timeline] and never needs to
 * know about conversations: sending, replying and filtering are expressed in timeline terms.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentThreadVM(
    val assistantId: Uuid,
    private val settingsStore: SettingsStore,
    private val threadRepository: ThreadRepository,
    noticeSource: ThreadNoticeSource,
    private val chatService: ChatService,
    private val threadService: ThreadService,
    private val revisionService: RevisionService,
    private val listState: ThreadListState,
    private val favoriteRepository: FavoriteRepository,
    private val partnerChatService: PartnerChatService? = null,
) : ViewModel() {
    /** Messages the owner saved, by node, so the press menu offers to save or unsave. */
    val favoriteNodes: StateFlow<Set<Uuid>> = favoriteRepository.listByType(FavoriteType.NODE)
        .map { favorites -> favorites.mapNotNullTo(HashSet()) { NodeFavoriteAdapter.decodeRef(it)?.nodeId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Saves the message to (or takes it out of) the owner's favorites, shown under Discover. */
    fun toggleFavorite(item: TimelineItem.Message, title: String) {
        viewModelScope.launch {
            if (favoriteRepository.isNodeFavorited(item.segmentId, item.node.id)) favoriteRepository.removeNodeFavorite(item.segmentId, item.node.id)
            else favoriteRepository.addNodeFavorite(NodeFavoriteTarget(item.segmentId, title, item.node.id, item.node))
        }
    }

    private val visible = MutableStateFlow(false)
    private val segmentLimit = MutableStateFlow(PAGE_SEGMENTS)

    private val _topicFilter = MutableStateFlow<Uuid?>(null)

    /** Segment shown alone, or null for the whole thread. */
    val topicFilter: StateFlow<Uuid?> = _topicFilter.asStateFlow()

    /** Sent messages still being routed; shown immediately until the segment records them. */
    private val pending = MutableStateFlow<List<UIMessage>>(emptyList())

    /** Sent messages waiting in a segment behind its turn: where each waits, and whether that queue stands still. */
    private val queued = MutableStateFlow<Map<Uuid, Pair<Uuid, TimelineItem.Queued>>>(emptyMap())

    private val _replyTarget = MutableStateFlow<TimelineItem.Message?>(null)

    /** Message the next send replies to; shown above the composer. */
    val replyTarget: StateFlow<TimelineItem.Message?> = _replyTarget.asStateFlow()

    private val _thinkHarder = MutableStateFlow(false)

    /** The next message gets the deepest thinking its model offers, whatever the partner's own setting. */
    val thinkHarder: StateFlow<Boolean> = _thinkHarder.asStateFlow()

    private val _deepMessageIds = MutableStateFlow<Set<Uuid>>(emptySet())

    /** Messages sent with [thinkHarder], so the header can say the partner is thinking hard about them. */
    val deepMessageIds: StateFlow<Set<Uuid>> = _deepMessageIds.asStateFlow()

    fun setThinkHarder(on: Boolean) {
        _thinkHarder.value = on
    }

    val assistant: StateFlow<Assistant?> = settingsStore.settingsFlow
        .map { it.getAssistantById(assistantId) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, settingsStore.settingsFlow.value.getAssistantById(assistantId))

    private val storedSegments: StateFlow<List<Conversation>?> = segmentLimit
        .flatMapLatest { limit -> threadRepository.observeSegments(assistantId, limit) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Segments with an active generation, read from their live sessions so streaming shows. */
    private val liveSegments: Flow<List<Conversation>> = chatService.getConversationJobs()
        .map { jobs -> jobs.keys }
        .distinctUntilChanged()
        .flatMapLatest { ids ->
            if (ids.isEmpty()) {
                flowOf(emptyList())
            } else {
                combine(ids.map { chatService.getConversationFlow(it) }) { conversations ->
                    conversations.filter { it.assistantId == assistantId && it.chatId == null }
                }
            }
        }

    // Shared, so every reader sees the same hand-off from a finished live segment to its stored copy.
    // Null until the first page of stored segments is in.
    private val loadedSegments: StateFlow<List<Conversation>?> = combine(storedSegments, liveSegments) { stored, live -> stored to live }
        .scan(LiveSegmentHandoff() to false) { (handoff, _), (stored, live) -> handoff.next(stored, live) to (stored != null) }
        .map { (handoff, loaded) -> handoff.merged.takeIf { loaded } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val segments: StateFlow<List<Conversation>> = loadedSegments.map { it.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val generatingSegmentIds: StateFlow<Set<Uuid>> = liveSegments
        .map { live -> live.mapTo(HashSet()) { it.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Generating segments whose request the provider has answered; the others are still connecting. */
    val connectedSegmentIds: StateFlow<Set<Uuid>> = chatService.getConversationJobs()
        .map { jobs -> jobs.keys }
        .distinctUntilChanged()
        .flatMapLatest { ids ->
            if (ids.isEmpty()) {
                flowOf(emptySet())
            } else {
                combine(ids.map { id -> chatService.getConnectedFlow(id).map { connected -> id to connected } }) { states ->
                    states.filter { it.second }.mapTo(HashSet()) { it.first }
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** When each tool call now running started (epoch millis), by tool call id, for the time shown next to the step. */
    val runningToolStarts: StateFlow<Map<String, Long>> = chatService.getConversationJobs()
        .map { jobs -> jobs.keys }
        .distinctUntilChanged()
        .flatMapLatest { ids ->
            if (ids.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(ids.map { chatService.getRunningToolsFlow(it) }) { running ->
                    running.fold(emptyMap<String, Long>()) { all, tools -> all + tools }
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private val catalog: StateFlow<List<ThreadCatalogEntry>?> = threadRepository.observeCatalog(assistantId)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The order of the thread's topics; it only changes when a topic starts, goes or moves, not with a streamed chunk. */
    private class SegmentOrder(
        val catalog: List<ThreadCatalogEntry>?,
        val loaded: List<Pair<Uuid, Instant>>,
        val indices: Map<Uuid, Int>,
        val earlier: Map<Uuid, Set<Uuid>>,
    )

    private val indexedSegments = run {
        // Read and written by the one collector below.
        var order: SegmentOrder? = null
        combine(loadedSegments, catalog) { loaded, stored ->
            val started = loaded.orEmpty().map { it.id to it.createAt }
            val current = order?.takeIf { it.catalog === stored && it.loaded == started } ?: run {
                val dates = stored.orEmpty().associate { Uuid.parse(it.id) to Instant.ofEpochMilli(it.createAt) } + started
                val sorted = dates.entries.sortedWith(compareBy<Map.Entry<Uuid, Instant>> { it.value }.thenBy { it.key.toString() })
                SegmentOrder(
                    stored, started,
                    sorted.withIndex().associate { (index, entry) -> entry.key to index },
                    started.associate { (source, startedAt) ->
                        source to dates.filter { (id, at) -> id != source && at < startedAt }.keys
                    },
                ).also { order = it }
            }
            IndexedThreadSegments(loaded.takeIf { stored != null }, current.indices, current.earlier)
        }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Eagerly, IndexedThreadSegments(null, emptyMap(), emptyMap()))
    }

    val newTopicPending: StateFlow<Boolean> = threadService.pendingNewTopic.map { assistantId in it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, assistantId in threadService.pendingNewTopic.value)

    private var undoWindowVersion = 0L
    private val _undoableMerge = MutableStateFlow<UndoableMerge?>(null)
    val undoableMerge: StateFlow<UndoableMerge?> = _undoableMerge.asStateFlow()

    // Quote bars of settled messages keep their text between the timeline's rebuilds (one per streamed chunk).
    private val quotePreviews = ThreadTimeline.QuotePreviews()

    val timelineState: StateFlow<ThreadTimelineState> = combine(
        indexedSegments,
        noticeSource.observe(assistantId),
        generatingSegmentIds,
        _topicFilter,
        combine(pending, queued) { pending, queued -> pending to queued },
    ) { indexed, notices, generating, filter, (pending, queued) ->
        val segments = indexed.segments
        val items = ThreadTimeline.build(segments.orEmpty(), notices, generating, filter,
            topicIndices = indexed.indices, earlierSegmentIds = indexed.earlier, previews = quotePreviews)
        val shown = items.mapNotNullTo(HashSet()) { (it as? TimelineItem.Message)?.message?.id }
        val outgoing = pending.filter { it.id !in shown }
        ThreadTimelineState(if (outgoing.isEmpty()) items else items.withPending(outgoing, queued), loaded = segments != null)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, ThreadTimelineState(emptyList(), loaded = false))

    val timeline: StateFlow<List<TimelineItem>> = timelineState.map { it.items }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Title and color index of each loaded topic. Without the preview line and its speaker: those follow the
     * newest message, so they would change (and be worked out again) with every streamed chunk, and only the
     * merge sheet shows them ([mergeTargets]).
     */
    val topics: StateFlow<Map<Uuid, ThreadTopic>> = indexedSegments
        .map { indexed -> indexed.segments.orEmpty().associate { segment ->
            segment.id to ThreadTopic(segment.id, segment.title.takeIf { it.isNotBlank() }, indexed.indices[segment.id] ?: 0)
        } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Up to three earlier topics, including those above the loaded timeline page. */
    suspend fun mergeTargets(segmentId: Uuid): List<ThreadTopic> {
        val source = chatService.readThreadSegment(segmentId) ?: return emptyList()
        val stored = catalog.first { it != null }.orEmpty()
        val live = segments.value.associateBy { it.id }
        val dates = stored.associate { Uuid.parse(it.id) to Instant.ofEpochMilli(it.createAt) } + live.mapValues { it.value.createAt }
        val indices = dates.entries.sortedWith(compareBy<Map.Entry<Uuid, Instant>> { it.value }.thenBy { it.key.toString() })
            .withIndex().associate { (index, entry) -> entry.key to index }
        val updates = stored.associate { Uuid.parse(it.id) to Instant.ofEpochMilli(it.updateAt) } + live.mapValues { it.value.updateAt }
        return dates.filter { (id, at) -> id != segmentId && at < source.createAt }.keys
            .sortedByDescending { updates[it] }.take(3).mapNotNull { id ->
                (chatService.readThreadSegment(id) ?: threadRepository.getSegment(id))?.asTopic(indices.getValue(id))
            }
    }

    fun requestNewTopic() {
        _topicFilter.value = null
        _replyTarget.value = null
        threadService.requestNewTopic(assistantId)
    }
    fun cancelNewTopic() = threadService.cancelNewTopic(assistantId)

    /** Failures are surfaced with the thread's existing error cards. */
    fun merge(sourceId: Uuid, targetId: Uuid) {
        val version = undoWindowVersion
        viewModelScope.launch {
            try {
                when (val result = threadService.mergeSegment(assistantId, sourceId, targetId)) {
                    is MergeResult.Success -> {
                        _topicFilter.value = null
                        _replyTarget.value = null
                        if (version == undoWindowVersion) _undoableMerge.value = result.merge
                        else threadService.forgetMerge(assistantId)
                    }
                    is MergeResult.Failure -> chatService.addError(IllegalStateException(result.reason), targetId)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { chatService.addError(e, targetId) }
        }
    }

    fun undoMerge() {
        val merge = _undoableMerge.value ?: return
        viewModelScope.launch {
            try {
                when (val result = threadService.undoMerge(assistantId)) {
                    is MergeResult.Success -> _undoableMerge.value = null
                    is MergeResult.Failure -> {
                        _undoableMerge.value = null
                        chatService.addError(IllegalStateException(result.reason), merge.targetId)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { chatService.addError(e, merge.targetId) }
        }
    }

    private fun clearUndoMerge() {
        undoWindowVersion++
        _undoableMerge.value = null
        threadService.forgetMerge(assistantId)
    }

    init {
        // Everything shown while the thread is on screen counts as read. A reply counts from when it finishes, so
        // marking when a row comes or goes, or a reply starts or finishes, is enough: marking on every streamed
        // chunk wrote the read time to disk and had the Chats list work itself out again many times a second.
        // A reply that takes several steps finishes once per step, each with a later time: that counts too, or a
        // reply watched up to its second step would be unread on the Chats list.
        viewModelScope.launch {
            val arrivals = timeline.map { items ->
                val newest = items.lastOrNull { it is TimelineItem.Message } as TimelineItem.Message?
                listOf(items.size, items.lastOrNull()?.key, items.count { it is TimelineItem.Message && it.streaming },
                    newest?.message?.finishedAt)
            }.distinctUntilChanged()
            combine(visible, arrivals) { shown, _ -> shown }.collect { shown ->
                if (shown) listState.markRead(assistantId)
            }
        }
        // A queued message shows like one still being routed, also when the page was left and opened again, and
        // stays shown from leaving the queue until its segment records it.
        viewModelScope.launch {
            chatService.getQueuedOwnerMessages(assistantId).collect { queues ->
                queued.value = buildMap {
                    queues.forEach { (segmentId, queue) ->
                        val state = if (queue.paused) TimelineItem.Queued.Held else TimelineItem.Queued.Waiting
                        queue.messages.forEach { put(it.id, segmentId to state) }
                    }
                }
                pending.update { outgoing ->
                    val known = outgoing.mapTo(HashSet()) { it.id }
                    outgoing + queues.values.flatMap { it.messages }.filter { it.id !in known }.map { message ->
                        UIMessage(id = message.id, role = MessageRole.USER, parts = message.content)
                            .let { if (message.createdAt != null) it.copy(createdAt = message.createdAt) else it }
                    }
                }
            }
        }
        // A pending message is released once its segment shows it, so it never flickers.
        viewModelScope.launch {
            segments.collect { list ->
                if (pending.value.isEmpty()) return@collect
                val recorded = list.flatMapTo(HashSet()) { segment -> segment.messageNodes.map { it.message.id } }
                pending.update { outgoing -> outgoing.filter { it.id !in recorded } }
            }
        }
        // "换个话题" from the partner profile: the next message must not stick to an old topic.
        viewModelScope.launch {
            threadService.topicChanges.collect { changed ->
                if (changed == assistantId) {
                    _topicFilter.value = null
                    _replyTarget.value = null
                }
            }
        }
    }

    /** Errors of this thread's segments, oldest first. */
    val errors: StateFlow<List<ChatError>> = combine(chatService.errors, segments) { errors, segments ->
        val ids = segments.mapTo(HashSet()) { it.id }
        errors.filter { it.conversationId in ids }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Partner-chat links and pending approvals involving this partner. */
    val partnerChatState: StateFlow<ThreadPartnerChatState> = if (partnerChatService == null) {
        MutableStateFlow(ThreadPartnerChatState()).asStateFlow()
    } else {
        combine(
            partnerChatService.observeSummaries(),
            partnerChatService.observeApprovalMembers(),
            partnerChatService.observePendingReplies(),
            partnerChatService.observeFailedReplies(),
        ) { summaries, approvals, pendingReplies, failedReplies ->
            val relevant = summaries.filter { assistantId in it.chat.memberIds }
            val directChatIds = buildMap {
                relevant.forEach { summary ->
                    if (summary.chat.kind == PartnerChatKind.DIRECT) {
                        summary.chat.memberIds.firstOrNull { it != assistantId }?.let { other ->
                            put(other, summary.chat.id)
                        }
                    }
                }
            }
            val relevantChatIds = relevant.mapTo(HashSet()) { it.chat.id }
            val approvalMembersByChat = approvals
                .filterKeys { it in relevantChatIds }
                .filterValues { it.isNotEmpty() }
            val pendingApprovals = approvalMembersByChat.entries
                .flatMap { (chatId, members) ->
                    members.map { memberId -> ThreadPartnerApproval(chatId, memberId) }
                }
                .sortedWith(
                    compareBy<ThreadPartnerApproval> { it.memberId == assistantId }
                        .thenBy { it.chatId.toString() }
                        .thenBy { it.memberId.toString() }
                )
            ThreadPartnerChatState(
                directChatIds = directChatIds,
                approvalMembersByChat = approvalMembersByChat,
                pendingApprovals = pendingApprovals,
                pendingReplyIds = pendingReplies,
                failedReplyIds = failedReplies,
            )
        }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ThreadPartnerChatState())
    }

    /** Sends [parts] (text, images, files) to the thread; routing picks the segment. */
    fun send(parts: List<UIMessagePart>, freshStart: Boolean = false, reviewedHistory: Boolean = false) {
        clearUndoMerge()
        val topicSegmentId = _topicFilter.value
        val replyTo = _replyTarget.value?.ref
        _replyTarget.value = null
        val message = UIMessage(role = MessageRole.USER, parts = parts)
        val reasoningLevel = if (_thinkHarder.value) deepReasoningLevel() else null
        _thinkHarder.value = false
        if (reasoningLevel != null) _deepMessageIds.update { it + message.id }
        pending.update { it + message }
        viewModelScope.launch {
            try {
                threadService.send(
                    assistantId = assistantId,
                    content = parts,
                    segments = storedSegments.first { it != null }.orEmpty(),
                    replyTo = replyTo,
                    topicSegmentId = topicSegmentId,
                    freshStart = freshStart,
                    reviewedHistory = reviewedHistory,
                    messageId = message.id,
                    createdAt = message.createdAt,
                    reasoningLevel = reasoningLevel,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pending.update { list -> list.filter { it.id != message.id } }
                chatService.addError(e)
            }
        }
    }

    private fun deepReasoningLevel(): ReasoningLevel? {
        val settings = settingsStore.settingsFlow.value
        val partner = settings.getAssistantById(assistantId) ?: return null
        return settings.thinkingModelOf(partner)?.let { ThinkTime.DEEP.levelFor(it) }
    }

    fun sendText(text: String) {
        if (text.isBlank()) return
        send(listOf(UIMessagePart.Text(text)))
    }

    fun setReplyTarget(item: TimelineItem.Message?) {
        _replyTarget.value = item
    }

    fun setTopicFilter(segmentId: Uuid?) {
        _topicFilter.value = segmentId
    }

    fun regenerate(item: TimelineItem.Message) {
        if (!item.canRegenerate) return
        viewModelScope.launch { threadService.regenerate(assistantId, item.segmentId, item.message) }
    }

    /**
     * Retries a failed reply in [segmentId]: a reply whose tools already did something goes on from there, any other
     * is answered again from its user message. Unlike [regenerate], this also works when no reply existed yet.
     */
    fun retry(segmentId: Uuid) {
        viewModelScope.launch {
            val segment = segments.value.firstOrNull { it.id == segmentId } ?: return@launch
            threadService.retry(assistantId, segment)
        }
    }

    /** Approves or declines a tool call that waits for the user (for example turning on web search). */
    fun answerToolApproval(item: TimelineItem.Message, toolCallId: String, approved: Boolean, via: me.rerere.ai.ui.ToolDecisionVia = me.rerere.ai.ui.ToolDecisionVia.CARD) {
        viewModelScope.launch { threadService.answerTool(assistantId, item.segmentId, toolCallId, approved, via = via) }
    }

    /** Answers several pending calls of [item] in one step, e.g. "allow these steps". */
    fun answerToolApprovals(item: TimelineItem.Message, toolCallIds: List<String>, approved: Boolean) {
        viewModelScope.launch { threadService.answerTools(assistantId, item.segmentId, toolCallIds, approved) }
    }

    /** The extra answers a card in [item] can give: always allow, and allow with corrected arguments. */
    internal fun toolCardActions(item: TimelineItem.Message) = ToolCardActions(
        alwaysAllow = { id -> viewModelScope.launch { threadService.alwaysAllowTool(assistantId, item.segmentId, id) } },
        grantStanding = { key -> threadService.grantStandingApproval(assistantId, key) },
        approveWithInput = { id, input -> viewModelScope.launch { threadService.approveToolWithInput(assistantId, item.segmentId, id, input) } },
    )

    /** Answers a tool call that asks the user a question. */
    fun answerToolQuestion(item: TimelineItem.Message, toolCallId: String, answer: String) {
        viewModelScope.launch { threadService.answerTool(assistantId, item.segmentId, toolCallId, approved = true, answer = answer) }
    }

    /** Sends a queued message now: the turn it waits behind is stopped and it is answered next. */
    fun sendQueuedNow(item: TimelineItem.Message) = chatService.sendQueuedMessageImmediately(item.segmentId, item.message.id)

    /** Takes a queued message back before the partner has seen it. */
    fun removeQueued(item: TimelineItem.Message) {
        chatService.removeQueuedMessage(item.segmentId, item.message.id)
        pending.update { outgoing -> outgoing.filter { it.id != item.message.id } }
    }

    /** Stops every generating segment of this thread. */
    fun stop() {
        viewModelScope.launch {
            generatingSegmentIds.value.forEach { threadService.stop(it) }
        }
    }

    /** Called by the page when it starts or stops being visible. */
    fun setVisible(shown: Boolean) {
        visible.value = shown
        if (!shown) clearUndoMerge()
    }

    fun loadMore() {
        segmentLimit.value += PAGE_SEGMENTS
    }

    fun dismissError(error: ChatError) = chatService.dismissError(error.id)

    /** Reverts the change behind an undoable notice; [onResult] reports a conflict or success. */
    fun undoNotice(notice: ThreadNotice, onResult: (RestoreResult) -> Unit = {}) {
        val revisionId = notice.revisionId ?: return
        viewModelScope.launch { onResult(revisionService.undo(revisionId)) }
    }

    override fun onCleared() {
        clearUndoMerge()
        super.onCleared()
    }

    companion object {
        const val PAGE_SEGMENTS = 12
    }
}

/**
 * Appends the messages no segment shows yet after the timeline: those still being routed, followed by a typing row,
 * and those [queued] in their segment behind its turn.
 */
private fun List<TimelineItem>.withPending(
    outgoing: List<UIMessage>,
    queued: Map<Uuid, Pair<Uuid, TimelineItem.Queued>>,
): List<TimelineItem> {
    val base = filterNot { it is TimelineItem.Typing }
    val typing = filterIsInstance<TimelineItem.Typing>().firstOrNull()
    val last = base.lastOrNull { it is TimelineItem.Message } as? TimelineItem.Message
    val pendingItems = outgoing.mapIndexed { index, message ->
        TimelineItem.Message(
            segmentId = queued[message.id]?.first ?: PENDING_SEGMENT,
            node = MessageNode.of(message),
            at = Instant.now(),
            topicIndex = last?.topicIndex ?: 0,
            quote = null,
            groupedWithPrevious = index > 0 || last?.message?.role == MessageRole.USER,
            streaming = false,
            canRegenerate = false,
            queued = queued[message.id]?.second,
        )
    }
    // A queued message knows its segment and waits there; only routing shows the partner as about to answer.
    val routing = outgoing.any { it.id !in queued }
    return base + pendingItems + if (routing) listOf(TimelineItem.Typing(typing?.segmentIds.orEmpty())) else listOfNotNull(typing)
}

/** Segment id of messages that are still being routed. */
val PENDING_SEGMENT: Uuid = Uuid.parse("00000000-0000-0000-0000-000000000000")

private fun Conversation.asTopic(index: Int): ThreadTopic {
    val last = currentMessageNodes.lastOrNull {
        it.origin !is MessageOrigin.Partner && it.origin !is MessageOrigin.Event &&
            (it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT)
    }
    return ThreadTopic(id, title.takeIf { it.isNotBlank() }, index,
        last?.message?.listPreviewText().orEmpty(), last?.role, updateAt)
}
