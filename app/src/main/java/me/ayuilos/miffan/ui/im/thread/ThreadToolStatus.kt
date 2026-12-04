package me.ayuilos.miffan.ui.im.thread

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.ayuilos.miffan.R
import me.ayuilos.miffan.data.ai.tools.PartnerAbility
import me.ayuilos.miffan.data.ai.tools.REQUEST_ABILITY
import me.ayuilos.miffan.ui.im.title
import me.ayuilos.miffan.ui.im.ImActionCard
import me.ayuilos.miffan.ui.im.ImFoldedLine
import me.ayuilos.miffan.ui.im.ImOption
import me.ayuilos.miffan.ui.im.ImOptionList
import me.ayuilos.miffan.data.model.Assistant
import me.ayuilos.miffan.data.model.Avatar
import me.ayuilos.miffan.data.revision.RevisionService
import me.ayuilos.miffan.data.revision.ToolCallChangeState
import org.koin.compose.koinInject
import me.ayuilos.miffan.ui.im.partnerName
import me.ayuilos.miffan.ui.components.ui.AssistantAvatar
import androidx.compose.ui.text.font.FontWeight
import me.ayuilos.miffan.ui.components.ui.AssistantGenerationPhase
import me.ayuilos.miffan.data.ai.tools.WORKSPACE_TERMINAL_TOOL_NAME
import me.ayuilos.miffan.ui.components.message.ChatMessageToolStep
import me.ayuilos.miffan.ui.components.message.LocalTerminalConversationId
import me.ayuilos.miffan.ui.components.message.approvalDecisionText
import me.ayuilos.miffan.ui.components.message.tools.ToolUIContext
import me.ayuilos.miffan.ui.components.message.tools.ToolUIRegistry
import me.ayuilos.miffan.ui.components.message.ThinkingStep
import me.ayuilos.miffan.ui.components.ui.ChainOfThought
import me.ayuilos.miffan.ui.modifier.shimmer
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.ToolDecision
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Tick01

internal const val ASK_USER = "ask_user"
internal const val REQUEST_WEB_SEARCH = "request_web_search"
internal const val UPDATE_MY_PROFILE = "update_my_profile"

/**
 * What a streaming reply is doing right now, or null once its own text (or a prompt card) is the feedback.
 * Before anything arrives it reads as connecting (or offline) until the provider has answered, see [waitingStatus].
 * Easy mode keeps only a plain step record ([ThreadStepRecord]); process details belong to professional mode.
 */
@StringRes
internal fun threadLiveStatus(parts: List<UIMessagePart>, streaming: Boolean, connected: Boolean, online: Boolean): Int? {
    if (!streaming) return null
    for (part in parts.asReversed()) {
        when (part) {
            is UIMessagePart.Text -> if (part.text.isNotBlank()) return null
            is UIMessagePart.Reasoning -> return R.string.im_thread_status_thinking
            // A partner message has its own line in the reply, which already says it is asking; a drawing has its placeholder.
            is UIMessagePart.Tool -> return when {
                part.approvalState is ToolApprovalState.Pending || part.isPartnerMessage() || part.isImageGeneration() -> null
                !part.isExecuted -> toolStatus(part.toolName)
                connected -> R.string.im_thread_status_thinking
                !online -> R.string.im_thread_status_offline
                else -> R.string.im_thread_tools_working
            }
            is UIMessagePart.ServerTool -> return toolStatus(part.toolName)
            is UIMessagePart.Image, is UIMessagePart.Audio, is UIMessagePart.Video -> return null
            else -> Unit
        }
    }
    return waitingStatus(connected, online).label
}

/** What the Chats list says a partner at work is doing: [step] in its own words while a call is under way, else [label]. */
internal data class ChatLiveStatus(@StringRes val label: Int, val step: ThreadStep? = null)

/**
 * The line for a partner whose reply is under way; [last] is the newest message of that conversation, the owner's
 * own until the reply has begun. Says the same as the thread does: [threadLiveStatus] and the step being taken.
 */
internal fun chatLiveStatus(last: UIMessage?, connected: Boolean, online: Boolean, starts: Map<String, Long>): ChatLiveStatus {
    val reply = last?.takeIf { it.role == MessageRole.ASSISTANT } ?: return ChatLiveStatus(waitingStatus(connected, online).label)
    val label = threadLiveStatus(reply.parts, streaming = true, connected, online) ?: return ChatLiveStatus(R.string.im_chats_typing)
    // Only calls without a result yet can be the step under way, and wording those reads no output.
    return ChatLiveStatus(label, threadSteps(reply.parts.filter { it is UIMessagePart.Tool && !it.isExecuted }).current(starts))
}

/** What a partner in a partner chat is doing right now, or null while an approval card speaks for it. */
internal data class PartnerLiveStatus(
    @StringRes val label: Int,
    val phase: AssistantGenerationPhase,
)

internal fun partnerTurnLiveStatus(
    parts: List<UIMessagePart>,
    connected: Boolean,
    online: Boolean,
): PartnerLiveStatus? {
    if (parts.any { it is UIMessagePart.Tool && it.isPending }) return null
    for (part in parts.asReversed()) {
        when (part) {
            is UIMessagePart.Text -> if (part.text.isNotBlank()) {
                return PartnerLiveStatus(R.string.im_thread_typing, AssistantGenerationPhase.Responding)
            }
            is UIMessagePart.Image, is UIMessagePart.Audio, is UIMessagePart.Video -> {
                return PartnerLiveStatus(R.string.im_thread_typing, AssistantGenerationPhase.Responding)
            }
            is UIMessagePart.Reasoning -> {
                return PartnerLiveStatus(R.string.im_thread_status_thinking, AssistantGenerationPhase.Reasoning)
            }
            is UIMessagePart.Tool -> {
                return when {
                    !part.isExecuted -> PartnerLiveStatus(toolStatus(part.toolName), AssistantGenerationPhase.Waiting)
                    connected -> PartnerLiveStatus(R.string.im_thread_status_thinking, AssistantGenerationPhase.Reasoning)
                    !online -> PartnerLiveStatus(R.string.im_thread_status_offline, AssistantGenerationPhase.Waiting)
                    else -> PartnerLiveStatus(R.string.im_thread_tools_working, AssistantGenerationPhase.Waiting)
                }
            }
            is UIMessagePart.ServerTool -> {
                return PartnerLiveStatus(toolStatus(part.toolName), AssistantGenerationPhase.Waiting)
            }
            else -> Unit
        }
    }
    val waiting = waitingStatus(connected, online)
    return PartnerLiveStatus(
        label = waiting.label,
        phase = if (waiting == ThreadHeaderStatus.Thinking) AssistantGenerationPhase.Reasoning else AssistantGenerationPhase.Waiting,
    )
}

private fun toolStatus(name: String): Int =
    if (name.contains("search", true) || name.contains("web", true)) R.string.im_thread_tools_running else R.string.im_thread_tools_working

/**
 * Tool calls that stay in the chat: prompts waiting for the user, questions the user already answered,
 * and permission requests the user already settled.
 */
internal fun UIMessagePart.Tool.isThreadPrompt(): Boolean =
    approvalState is ToolApprovalState.Pending || (toolName == ASK_USER && approvalState is ToolApprovalState.Answered) ||
        isConnectRecord() ||
        isQuestionRepliedInChat() ||
        (isSettledPermission() && !isImageGeneration()) || isPartnerMessage()

/** Questions the owner did not answer on the card because they wrote in the chat instead. */
internal fun UIMessagePart.Tool.isQuestionRepliedInChat(): Boolean =
    toolName == ASK_USER && approvalRecord?.decision == ToolDecision.REPLIED_IN_CHAT

/** A permission card the user (or stopping the reply) already settled; it shrinks to a one-line record in place. */
internal fun UIMessagePart.Tool.isSettledPermission(): Boolean {
    if (toolName == ASK_USER || approvalState is ToolApprovalState.Pending) return false
    val record = approvalRecord ?: return false
    return record.decidedAt != null && record.decision != null &&
        record.decision != ToolDecision.ANSWERED && record.decision != ToolDecision.AUTO_ALLOWED
}

@Composable
internal fun ThreadToolPrompt(
    tool: UIMessagePart.Tool,
    onApproval: (String, Boolean) -> Unit,
    onAnswer: (String, String) -> Unit,
    assistant: Assistant? = null,
    /** The segment the tool call belongs to; an interactive terminal only opens for its own chat. */
    conversationId: String? = null,
    replyHint: Boolean = true,
) {
    when {
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == ASK_USER -> ThreadQuestionCard(tool, onAnswer, replyHint = replyHint)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName in me.ayuilos.miffan.data.appsettings.SECRET_CARD_TOOLS ->
            ThreadConnectProviderCard(tool, assistant, conversationId, onApproval)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == WORKSPACE_TERMINAL_TOOL_NAME ->
            ThreadTerminalCard(tool, conversationId, onApproval, onAnswer)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == UPDATE_MY_PROFILE ->
            ThreadProfileCard(tool, assistant, onApproval)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == CREATE_PARTNER ->
            ThreadCreatePartnerCard(tool, assistant, onApproval)
        tool.approvalState is ToolApprovalState.Pending && (tool.toolName == CREATE_GROUP_CHAT || tool.toolName == INVITE_TO_GROUP_CHAT) ->
            ThreadGroupChatCard(tool, assistant, onApproval)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == ORGANIZE_CHAT_LIST ->
            ThreadOrganizeCard(tool, onApproval)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == DRAFT_BUG_REPORT ->
            ThreadBugReportCard(tool, onApproval)
        tool.approvalState is ToolApprovalState.Pending && tool.isImageGeneration() ->
            ThreadDrawingSetupCard(tool, onApproval)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == CALENDAR_CREATE ->
            ThreadCalendarCard(tool, assistant, onApproval)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == me.ayuilos.miffan.data.appsettings.CHANGE_APP_SETTINGS_TOOL ->
            ThreadAppSettingsCard(tool, onApproval)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == EXTENSIONS_APPLY ->
            ThreadExtensionCard(tool, assistant, onApproval)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == SCHEDULE_TASK ->
            ThreadScheduleTaskCard(tool, assistant, onApproval)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == AGENT_TOOLS ->
            ThreadAgentToolCard(tool, assistant, onApproval)
        tool.approvalState is ToolApprovalState.Pending && tool.toolName == me.ayuilos.miffan.data.ai.tools.SPACE_NETWORK_FIX_TOOL ->
            ThreadSpaceNetworkCard(tool, onApproval)
        tool.approvalState is ToolApprovalState.Pending -> ThreadGenericApprovalCard(tool, assistant, onApproval)
        tool.isQuestionRepliedInChat() -> ThreadSkippedQuestions(tool)
        tool.toolName == ASK_USER -> ThreadAnsweredQuestions(tool)
        tool.isConnectRecord() -> ThreadConnectRecord(tool)
        tool.toolName == DRAFT_BUG_REPORT && tool.isSettledPermission() -> ThreadBugReportRecord(tool)
        // The event itself says it was added; the decision stays one tap away in the record sheet.
        tool.addedCalendarEvent() != null -> ThreadCalendarEvent(tool.addedCalendarEvent()!!)
        tool.isSettledPermission() -> ThreadPermissionRecord(tool, assistant)
    }
}

/** [label], or the step of [steps] being taken right now in its own words, with how long it has run. */
@Composable
internal fun ThreadLiveStatus(@StringRes label: Int, steps: List<ThreadStep> = emptyList()) {
    val starts = LocalRunningToolStarts.current
    val step = steps.current(starts)
    val elapsed = stepElapsed(step?.toolCallId?.let(starts::get))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(step?.text() ?: stringResource(slowAwareLabel(label)), Modifier.weight(1f, fill = false).shimmer(isLoading = true),
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        elapsed?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1) }
    }
}

/** The question and the user's choice, kept as part of the conversation rather than as process. */
@Composable
private fun ThreadAnsweredQuestions(tool: UIMessagePart.Tool) {
    val answered = tool.approvalState as? ToolApprovalState.Answered ?: return
    val rows = remember(tool.input, answered.answer) {
        val answers = runCatching { Json.parseToJsonElement(answered.answer).jsonObject["answers"]?.jsonObject }.getOrNull()
        runCatching {
            tool.inputAsJson().jsonObject["questions"]?.jsonArray?.map { item ->
                val question = item.jsonObject
                val id = question["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                question["question"]?.jsonPrimitive?.contentOrNull.orEmpty() to
                    (answers?.get(id)?.jsonPrimitive?.contentOrNull ?: answered.answer)
            }
        }.getOrNull().orEmpty()
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        rows.forEach { (question, answer) ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (question.isNotBlank()) Text(question, style = MaterialTheme.typography.titleMedium)
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.medium) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(answer, Modifier.weight(1f))
                        Icon(HugeIcons.Tick01, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

/**
 * Questions the owner skipped by replying in the chat: folded into one line, like an answered quiz,
 * that opens to show what was asked. The options can no longer be picked.
 */
@Composable
private fun ThreadSkippedQuestions(tool: UIMessagePart.Tool) {
    val questions = remember(tool.input) { tool.userQuestions() }
    var expanded by rememberSaveable(tool.toolCallId) { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ImFoldedLine(stringResource(R.string.im_question_replied_in_chat), expanded) { expanded = !expanded }
            if (expanded) Column(Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                questions.forEach { question ->
                    if (question.question.isNotBlank()) Text(question.question, style = MaterialTheme.typography.titleSmall)
                    ImOptionList(question.options.map { ImOption(it, it) }, selected = emptySet(), onSelect = {},
                        multiple = question.type == "multi", enabled = false)
                }
            }
        }
    }
}

/**
 * A command the user runs in an interactive terminal (sudo and other prompts). It is settled by the terminal's
 * own result, not by allow/decline: a plain "allow" can never run it, so the card offers open and cancel instead.
 */
@Composable
private fun ThreadTerminalCard(
    tool: UIMessagePart.Tool,
    conversationId: String?,
    onApproval: (String, Boolean) -> Unit,
    onAnswer: (String, String) -> Unit,
) {
    ImActionCard {
        CompositionLocalProvider(LocalTerminalConversationId provides conversationId) {
            ChainOfThought(steps = listOf(ThinkingStep.ToolStep(tool)), collapsedVisibleCount = Int.MAX_VALUE) {
                ChatMessageToolStep(tool, onToolAnswer = onAnswer,
                    onToolApproval = { id, approved, _ -> onApproval(id, approved) })
            }
        }
        RelayApprovalNotice(tool)
    }
}

private fun webSearchReason(tool: UIMessagePart.Tool): String? = toolArg(tool, "reason")

/** Set by the app when a partner's message, not the owner, started this turn in the owner's private chat. */
internal fun UIMessagePart.Tool.isRelayApproval(): Boolean =
    (metadata?.get("approval_reason") as? JsonPrimitive)?.contentOrNull == "owner_thread_non_owner_turn"

/** Why a step that is usually free asks first: another partner's message started this turn. */
@Composable
internal fun RelayApprovalNotice(tool: UIMessagePart.Tool) {
    if (!tool.isRelayApproval()) return
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
        Text(stringResource(R.string.im_relay_approval_notice), Modifier.fillMaxWidth().padding(12.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

/** The partner asks to change its own profile: each changed field, as it is now and as it would become. */
@Composable
private fun ThreadProfileCard(tool: UIMessagePart.Tool, assistant: Assistant?, onApproval: (String, Boolean) -> Unit) {
    AgentChangeCard(tool, onApproval, footer = stringResource(R.string.im_profile_undo)) { ProfileChangeContent(tool, assistant) }
}

/** Each field a profile change touches, from [before] to what the call asks for. */
@Composable
internal fun ProfileChangeContent(tool: UIMessagePart.Tool, before: Assistant?) {
    val newName = toolArg(tool, "name")?.trim()
    val preset = toolArg(tool, "avatar_preset")
    val revisions: RevisionService = koinInject()
    val previous by produceState<Avatar?>(null, before?.id, preset) {
        value = if (preset == "previous" && before != null) runCatching { revisions.previousAvatar(before.id) }.getOrNull() else null
    }
    val avatarChange = preset != null || toolArg(tool, "avatar_emoji") != null
    val newAvatar = requestedAvatar(tool, before?.avatar, previous)
    val currentName = before?.let { partnerName(it) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (newName != null) ChangeField(stringResource(R.string.im_profile_name)) {
            currentName?.let {
                Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                ChangeArrow()
            }
            Text(newName, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false))
        }
        if (avatarChange) ChangeField(stringResource(R.string.im_profile_avatar)) {
            before?.let {
                AssistantAvatar(currentName.orEmpty(), it.avatar, Modifier.size(40.dp))
                ChangeArrow()
            }
            if (newAvatar != null) AssistantAvatar(newName ?: currentName.orEmpty(), newAvatar, Modifier.size(40.dp))
            else Text(stringResource(R.string.im_profile_avatar_previous), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        toolArg(tool, "system_prompt")?.let { ChangeLongText(stringResource(R.string.im_profile_prompt), it) }
    }
}

/**
 * What a settled permission card leaves behind: what was asked and how it was answered,
 * in the same wording as the approval history. Tapping it shows the request in readable form and,
 * for changes the app keeps versions of, a way to undo them.
 */
@Composable
internal fun ThreadPermissionRecord(tool: UIMessagePart.Tool, assistant: Assistant? = null) {
    val record = tool.approvalRecord ?: return
    val decision = record.decision ?: return
    val at = record.decidedAt ?: return
    val change by rememberToolCallChange(tool)
    var details by remember(tool.toolCallId) { mutableStateOf(false) }
    val allowed = decision == ToolDecision.ALLOWED
    val declined = decision == ToolDecision.DECLINED
    val reason = (tool.approvalState as? ToolApprovalState.Denied)?.reason?.takeIf { declined && it.isNotBlank() }
    val undone = change?.state == ToolCallChangeState.Undone
    Surface(onClick = { details = true }, color = Color.Transparent, shape = MaterialTheme.shapes.small) {
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(if (allowed) HugeIcons.Tick01 else HugeIcons.Cancel01, null, Modifier.padding(top = 2.dp).size(16.dp),
                tint = when {
                    allowed -> MaterialTheme.colorScheme.primary
                    declined -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                })
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(toolRecordTitle(tool), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(approvalDecisionText(decision, record.via, at) + reason?.let { ": $it" }.orEmpty() +
                    if (undone) " · " + stringResource(R.string.im_record_undone_tag) else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (declined) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(HugeIcons.ArrowRight01, null, Modifier.padding(top = 2.dp).size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (details) ModalBottomSheet(onDismissRequest = { details = false }) {
        ToolRecordDetails(tool, assistant, change) { details = false }
    }
}

/** The one-line name of a settled request, shared by the record line and its sheet. */
@Composable
internal fun toolRecordTitle(tool: UIMessagePart.Tool): String {
    // Titles of settled calls depend on their result ("applied" or "failed"), so pass the output too.
    val context = remember(tool) { ToolUIContext(tool, tool.inputAsJson(), tool.outputJsonOrNull(), false) }
    return when {
        tool.toolName == REQUEST_WEB_SEARCH -> webSearchReason(tool) ?: stringResource(R.string.im_p5_web)
        tool.toolName == me.ayuilos.miffan.data.appsettings.SET_SECRET_HEADER_TOOL ->
            stringResource(R.string.im_secret_header_title, connectProviderName(tool))
        tool.toolName in me.ayuilos.miffan.data.appsettings.SECRET_CARD_TOOLS ->
            stringResource(R.string.im_connect_title, connectProviderName(tool))
        tool.toolName == REQUEST_ABILITY -> PartnerAbility.of(toolArg(tool, "ability"))
            ?.let { stringResource(R.string.notification_approval_ability, stringResource(it.title)) } ?: tool.toolName
        tool.toolName in AGENT_CHANGE_TOOLS -> toolArg(tool, "reason") ?: stringResource(agentChangeTitle(tool.toolName))
        tool.toolName == DRAFT_BUG_REPORT -> toolArg(tool, "title")?.let { "bug: $it" } ?: stringResource(R.string.im_bug_report_title)
        tool.toolName == me.ayuilos.miffan.data.ai.tools.SPACE_NETWORK_FIX_TOOL -> stringResource(R.string.im_space_fix_card_title)
        tool.isComputerTool() -> computerActionText(tool)
        tool.toolName.startsWith("mcp__") -> mcpToolParts(tool.toolName).let { (service, step) ->
            stringResource(R.string.im_record_mcp, service, step) }
        else -> ToolUIRegistry.resolve(tool.toolName).title(context)
    }
}

/**
 * What the partner is doing right now, outside any bubble: its avatar, animated for the phase, then
 * the status. While the thread welcomes the user back, the big partner from the welcome flies here.
 */
@Composable
internal fun ThreadLiveStatusRow(assistant: Assistant?, phase: AssistantGenerationPhase, @StringRes label: Int,
    steps: List<ThreadStep> = emptyList()) {
    Row(Modifier.fillMaxWidth().padding(top = 16.dp, start = 2.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ThreadPartnerHandOff(Modifier.size(32.dp)) { modifier ->
            ThreadAvatar(assistant, phase.takeIf { it != AssistantGenerationPhase.None } ?: AssistantGenerationPhase.Waiting, modifier = modifier)
        }
        ThreadLiveStatus(label, steps)
    }
}
