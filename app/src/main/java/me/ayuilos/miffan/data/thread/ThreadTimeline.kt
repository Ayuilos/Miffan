package me.ayuilos.miffan.data.thread

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.ayuilos.miffan.data.model.TopicStart
import me.ayuilos.miffan.data.model.Conversation
import me.ayuilos.miffan.data.model.MessageOrigin
import me.ayuilos.miffan.data.model.MessageNode
import me.ayuilos.miffan.data.model.MessageRef
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.time.Instant
import me.ayuilos.miffan.utils.stripMarkdown
import java.time.ZoneId
import kotlin.uuid.Uuid

/** Kind of the event that introduces a newly added partner, who then says hello on its own. */
const val PARTNER_ADDED_EVENT = "partner_added"

/** One row of an assistant's IM timeline, which merges every segment (conversation) by time. */
sealed interface TimelineItem {
    val key: String

    /** Why a sent message has not been taken up: a turn is under way before it, or the queue stands still after a stop or a failure. */
    enum class Queued { Waiting, Held }

    /** Time label shown before a message after a long pause or a change of day. */
    data class DateSeparator(val at: Instant) : TimelineItem {
        override val key: String get() = "date-${at.toEpochMilli()}"
    }

    data class TopicBoundary(
        val segmentId: Uuid,
        val start: TopicStart,
        val at: Instant,
        val mergeable: Boolean,
    ) : TimelineItem {
        override val key: String get() = "boundary-$segmentId"
    }

    data class Message(
        val segmentId: Uuid,
        val node: MessageNode,
        val at: Instant,
        /** Stable per-segment index; the UI maps it to a topic color. */
        val topicIndex: Int,
        /** Quote bar shown on top of the bubble, or null. */
        val quote: Quote?,
        /** Same sender as the previous message without a separator: hide the avatar. */
        val groupedWithPrevious: Boolean,
        /** The segment is generating and this is its newest message. */
        val streaming: Boolean,
        /** The newest settled assistant reply of its segment. */
        val canRegenerate: Boolean,
        /** Set for a message of the owner's that its segment has not taken up yet. */
        val queued: Queued? = null,
    ) : TimelineItem {
        val message: UIMessage get() = node.message
        val ref: MessageRef get() = MessageRef(segmentId, node.message.id)
        override val key: String get() = "msg-${node.message.id}"
    }

    /** A system line such as a self-configuration or memory change (filled by the revision history). */
    data class Notice(val notice: ThreadNotice) : TimelineItem {
        override val key: String get() = "notice-${notice.id}"
    }

    /**
     * A USER message that did not come from the owner but from an event (see
     * [me.ayuilos.miffan.data.model.MessageOrigin.Event]); shown as a system line, not as the owner's bubble.
     */
    data class Event(
        val segmentId: Uuid,
        val node: MessageNode,
        val at: Instant,
        val origin: me.ayuilos.miffan.data.model.MessageOrigin.Event,
    ) : TimelineItem {
        override val key: String get() = "event-${node.message.id}"
    }

    /** A segment is waiting for its first reply token. */
    data class Typing(val segmentIds: Set<Uuid>) : TimelineItem {
        override val key: String get() = "typing"
    }
}

data class Quote(
    val ref: MessageRef,
    val preview: String,
    val topicIndex: Int,
    /** The user chose to reply to this message, as opposed to an automatically shown trigger. */
    val explicit: Boolean,
)

enum class ThreadNoticeKind {
    /** The assistant changed its own settings or abilities. */
    SETTINGS,

    /** The assistant remembered or updated a memory. */
    MEMORY,

    /** The assistant removed a memory. */
    MEMORY_FORGOTTEN,
}

data class ThreadNotice(
    val id: String,
    val at: Instant,
    val kind: ThreadNoticeKind,
    val summary: String,
    /** The user message that caused the change; the notice is placed right after it. */
    val trigger: MessageRef?,
    val revisionId: String?,
    val undoable: Boolean,
)

object ThreadTimeline {
    /** A pause longer than this starts a new time label. */
    const val SEPARATOR_GAP_MILLIS = 30 * 60 * 1000L

    /** Same-sender messages further apart than this are not grouped. */
    const val GROUP_GAP_MILLIS = 5 * 60 * 1000L

    private val visibleRoles = setOf(MessageRole.USER, MessageRole.ASSISTANT)

    /**
     * Quote bar texts by message, kept between builds of one thread's timeline. A streamed reply rebuilds the
     * timeline many times a second, and stripping Markdown from every quoted message each time adds up. An entry
     * is used as long as the message is still the same object; not safe to share between threads.
     */
    class QuotePreviews {
        private val entries = HashMap<Uuid, Pair<UIMessage, String>>()

        fun of(message: UIMessage): String {
            entries[message.id]?.let { (cached, text) -> if (cached === message) return text }
            return message.previewText(QUOTE_PREVIEW_CHARS).also { entries[message.id] = message to it }
        }

        /** Forgets messages that are no longer quoted. */
        fun retain(quoted: Set<Uuid>) {
            if (entries.size > quoted.size) entries.keys.retainAll(quoted)
        }
    }

    fun build(
        segments: List<Conversation>,
        notices: List<ThreadNotice> = emptyList(),
        generatingSegmentIds: Set<Uuid> = emptySet(),
        filterSegmentId: Uuid? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        now: Instant = Instant.now(),
        topicIndices: Map<Uuid, Int> = emptyMap(),
        earlierSegmentIds: Map<Uuid, Set<Uuid>> = emptyMap(),
        previews: QuotePreviews = QuotePreviews(),
    ): List<TimelineItem> {
        val topicIndex = segments.associate { segment ->
            segment.id to (topicIndices[segment.id] ?: (segment.id.hashCode() and Int.MAX_VALUE))
        }
        val kotlinZone = TimeZone.of(zone.id)

        data class Entry(val segment: Conversation, val node: MessageNode, val at: Instant, val order: Int)

        fun kotlinx.datetime.LocalDateTime.toJavaInstant() =
            Instant.ofEpochMilli(toInstant(kotlinZone).toEpochMilliseconds())

        val seenMessages = HashSet<Uuid>()
        var order = 0
        val entries = segments
            .filter { filterSegmentId == null || it.id == filterSegmentId }
            .flatMap { segment ->
                val path = segment.currentMessageNodes
                val newest = path.lastOrNull()
                // Where the segment's latest reply so far is shown.
                var replyAt: Instant? = null
                path.mapIndexedNotNull { index, node ->
                    if (node.origin is MessageOrigin.Partner || node.role !in visibleRoles || !seenMessages.add(node.message.id)) return@mapIndexedNotNull null
                    // Replies are placed when they arrive, as in a messenger: a finished reply at its
                    // finishing time, a reply still being written at the bottom.
                    val at = when {
                        node.role != MessageRole.ASSISTANT -> {
                            val sent = node.message.createdAt.toJavaInstant()
                            // Sent while the reply before it was being written and taken up only after that reply:
                            // it reads as what followed the reply, not as a second question asked before it. Topics
                            // put together after running side by side are told apart by their answers overlapping.
                            val before = replyAt
                            if (before != null && sent < before &&
                                path.drop(index + 1).firstOrNull { it.role == MessageRole.ASSISTANT }
                                    ?.let { it.message.createdAt.toJavaInstant() >= before } != false
                            ) before else sent
                        }
                        segment.id in generatingSegmentIds && node.id == newest?.id ->
                            maxOf(now, node.message.createdAt.toJavaInstant())
                        else -> (node.message.finishedAt ?: node.message.createdAt).toJavaInstant()
                    }
                    if (node.role == MessageRole.ASSISTANT) replyAt = at
                    Entry(segment, node, at, order++)
                }
            }
            .sortedWith(compareBy<Entry> { it.at }.thenBy { it.order })

        val byMessageId = entries.associateBy { it.node.message.id }
        val indexByNodeId = entries.withIndex().associate { (index, entry) -> entry.node.id to index }

        // Each reply is quoted when it belongs to a batch of overlapping question → reply spans
        // that involves more than one segment, so a parallel batch reads consistently.
        // The owner message each reply answers: the last user message before it in its own segment. One walk
        // per segment; this runs on every streamed chunk, and walking a long segment per reply adds up.
        val triggers = HashMap<Uuid, HashMap<Uuid, MessageNode>>()
        for (segment in segments) {
            if (filterSegmentId != null && segment.id != filterSegmentId) continue
            val bySegment = HashMap<Uuid, MessageNode>()
            var lastUser: MessageNode? = null
            for (node in segment.currentMessageNodes) {
                if (node.role == MessageRole.ASSISTANT) lastUser?.let { bySegment[node.id] = it }
                if (node.role == MessageRole.USER) lastUser = node
            }
            triggers[segment.id] = bySegment
        }
        val triggerIndex = IntArray(entries.size) { -1 }
        for ((index, entry) in entries.withIndex()) {
            if (entry.node.role != MessageRole.ASSISTANT) continue
            val trigger = triggers[entry.segment.id]?.get(entry.node.id) ?: continue
            if (trigger.origin == null) triggerIndex[index] = indexByNodeId[trigger.id] ?: -1
        }
        val quoted = BooleanArray(entries.size)
        val spans = entries.indices
            .filter { triggerIndex[it] >= 0 }
            .map { triggerIndex[it]..it }
            .sortedBy { it.first }
        var batchStart = -1
        var batchEnd = -1
        fun closeBatch() {
            if (batchStart < 0) return
            val segmentsInBatch = (batchStart..batchEnd).filter { triggerIndex[it] >= 0 }
                .mapTo(HashSet()) { entries[it].segment.id }
            if (segmentsInBatch.size > 1) {
                for (index in batchStart..batchEnd) if (triggerIndex[index] >= 0) quoted[index] = true
            }
        }
        for (span in spans) {
            if (span.first > batchEnd) {
                closeBatch()
                batchStart = span.first
                batchEnd = span.last
            } else {
                batchEnd = maxOf(batchEnd, span.last)
            }
        }
        closeBatch()

        // "Newest" follows each segment's own message order, independent of display time.
        val newestBySegment = entries.groupBy { it.segment.id }.mapValues { (_, list) -> list.maxBy { it.order }.node }
        val newestReplyBySegment = entries
            .filter { it.node.role == MessageRole.ASSISTANT }
            .groupBy { it.segment.id }
            .mapValues { (_, list) -> list.maxBy { it.order }.node.id }

        val noticesByTrigger = notices.filter { it.trigger != null && it.trigger.messageId in byMessageId }
            .groupBy { it.trigger!!.messageId }
        // Notices whose trigger is not loaded (an older page or another thread) are not shown.
        val looseNotices = notices.filter { it.trigger == null }
            .sortedBy { it.at }
            .toMutableList()

        val items = ArrayList<TimelineItem>(entries.size + notices.size + 8)
        var previous: Entry? = null
        var previousWasNotice = false

        fun addLooseNoticesBefore(at: Instant?) {
            while (looseNotices.isNotEmpty() && (at == null || !looseNotices.first().at.isAfter(at))) {
                items += TimelineItem.Notice(looseNotices.removeAt(0))
                previousWasNotice = true
            }
        }

        val started = HashSet<Uuid>()
        val quotedMessages = HashSet<Uuid>()
        for ((index, entry) in entries.withIndex()) {
            addLooseNoticesBefore(entry.at)
            val last = previous
            val separated = last == null ||
                entry.at.toEpochMilli() - last.at.toEpochMilli() > SEPARATOR_GAP_MILLIS ||
                entry.at.atZone(zone).toLocalDate() != last.at.atZone(zone).toLocalDate()
            if (separated) items += TimelineItem.DateSeparator(entry.at)

            if (started.add(entry.segment.id) && filterSegmentId == null) {
                entry.segment.topicStart?.takeIf { it != TopicStart.WELCOME }?.let { start ->
                    val targets = earlierSegmentIds[entry.segment.id]
                        ?: segments.filter { it.id != entry.segment.id && it.createAt < entry.segment.createAt }.mapTo(HashSet()) { it.id }
                    items += TimelineItem.TopicBoundary(entry.segment.id, start, entry.at,
                        entry.segment.id !in generatingSegmentIds && targets.any { it !in generatingSegmentIds })
                    previousWasNotice = true
                }
            }

            val event = entry.node.origin as? MessageOrigin.Event
            if (entry.node.role == MessageRole.USER && event != null) {
                items += TimelineItem.Event(entry.segment.id, entry.node, entry.at, event)
                previous = entry
                previousWasNotice = true
                continue
            }

            val grouped = !separated && !previousWasNotice && last != null &&
                last.node.role == entry.node.role &&
                entry.at.toEpochMilli() - last.at.toEpochMilli() <= GROUP_GAP_MILLIS

            val explicit = entry.node.replyTo?.let { ref ->
                val target = byMessageId[ref.messageId] ?: return@let null
                if (target.node.origin != null) return@let null
                quotedMessages += target.node.message.id
                Quote(ref, previews.of(target.node.message), topicIndex.getValue(target.segment.id), explicit = true)
            }
            val automatic = if (quoted[index]) {
                val trigger = entries[triggerIndex[index]]
                quotedMessages += trigger.node.message.id
                Quote(
                    MessageRef(trigger.segment.id, trigger.node.message.id),
                    previews.of(trigger.node.message),
                    topicIndex.getValue(trigger.segment.id),
                    explicit = false,
                )
            } else {
                null
            }
            val generating = entry.segment.id in generatingSegmentIds
            items += TimelineItem.Message(
                segmentId = entry.segment.id,
                node = entry.node,
                at = entry.at,
                topicIndex = topicIndex.getValue(entry.segment.id),
                quote = explicit ?: automatic,
                groupedWithPrevious = grouped,
                streaming = generating && newestBySegment[entry.segment.id]?.id == entry.node.id,
                canRegenerate = !generating && newestReplyBySegment[entry.segment.id] == entry.node.id,
            )
            previous = entry
            previousWasNotice = false

            noticesByTrigger[entry.node.message.id]?.sortedBy { it.at }?.forEach {
                items += TimelineItem.Notice(it)
                previousWasNotice = true
            }
        }
        addLooseNoticesBefore(null)
        previews.retain(quotedMessages)

        // Once a reply message exists, its streaming bubble replaces the typing row.
        val waiting = generatingSegmentIds.filterTo(HashSet()) { segmentId ->
            (filterSegmentId == null || filterSegmentId == segmentId) &&
                newestBySegment[segmentId]?.role != MessageRole.ASSISTANT
        }
        if (waiting.isNotEmpty()) items += TimelineItem.Typing(waiting)
        return items
    }
}

/**
 * The Chats list line for a message: its last text (a reply's conclusion follows its "let me
 * check"), without Markdown, on one line.
 */
fun UIMessage.listPreviewText(): String = listPreviewText(
    parts.filterIsInstance<UIMessagePart.Text>().lastOrNull { it.text.isNotBlank() }?.text.orEmpty()
)

fun listPreviewText(text: String): String = text.stripMarkdown().replace(whitespace, " ").trim()

/**
 * The text of a message on one line without Markdown marks, used by quote bars and topic labels. [limit] cuts the
 * raw text first, so a quote bar showing two lines does not strip a long reply on every streamed chunk. A message
 * that is only marks or code keeps its raw text rather than becoming blank.
 */
fun UIMessage.previewText(limit: Int = Int.MAX_VALUE): String {
    val raw = parts.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text }
    val head = if (raw.length > limit) raw.take(limit) else raw
    return head.stripMarkdown().replace(whitespace, " ").trim()
        .ifBlank { head.replace(whitespace, " ").trim() }
}

/** Enough raw text for a quote bar's two lines. */
private const val QUOTE_PREVIEW_CHARS = 300

private val whitespace = Regex("\\s+")
