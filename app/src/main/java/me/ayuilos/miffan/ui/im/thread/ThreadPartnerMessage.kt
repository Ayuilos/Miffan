package me.ayuilos.miffan.ui.im.thread

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.ayuilos.miffan.R
import me.ayuilos.miffan.ui.im.ImActionCard
import me.ayuilos.miffan.ui.im.ImCardBlock
import me.ayuilos.miffan.ui.im.ImCardButton
import me.ayuilos.miffan.ui.im.ImCardButtons
import me.ayuilos.miffan.ui.im.ImCardOutlinedButton
import me.ayuilos.miffan.Screen
import me.ayuilos.miffan.data.model.Assistant
import me.ayuilos.miffan.data.model.PartnerMessageTool
import me.ayuilos.miffan.ui.components.ui.AssistantAvatar
import me.ayuilos.miffan.ui.context.LocalNavController
import me.ayuilos.miffan.ui.context.LocalSettings
import me.ayuilos.miffan.ui.im.partnerName
import me.ayuilos.miffan.ui.modifier.shimmer
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.ToolDecision
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

internal val LocalThreadPartnerChatState = staticCompositionLocalOf { ThreadPartnerChatState() }

internal fun UIMessagePart.Tool.isPartnerMessage(): Boolean = toolName == PartnerMessageTool.NAME

/** The send_message call as the thread shows it: who it went to and how it ended. */
private data class PartnerMessageCall(
    val to: Uuid?,
    val text: String,
    val status: String?,
    val chatId: Uuid?,
    val messageId: Uuid?,
)

internal enum class PartnerMessageRowState {
    Declined,
    WaitingForOwner,
    Asking,
    Replied,
    Pending,
    Refused,
}

internal fun partnerMessageRowState(
    tool: UIMessagePart.Tool,
    status: String?,
    to: Uuid?,
    chatId: Uuid?,
    messageId: Uuid?,
    partnerChatState: ThreadPartnerChatState,
): PartnerMessageRowState {
    val cancelled = status == "cancelled"
    val declined = !cancelled && (
        tool.approvalRecord?.decision == ToolDecision.DECLINED ||
            tool.approvalRecord?.decision == ToolDecision.REPLIED_IN_CHAT ||
            tool.approvalState is ToolApprovalState.Denied
    )
    if (declined) return PartnerMessageRowState.Declined
    val running = !tool.isExecuted
    val pendingInFlight = status == PartnerMessageTool.STATUS_PENDING &&
        messageId != null && messageId in partnerChatState.pendingReplyIds
    val active = running || pendingInFlight
    val waitingForOwner = chatId != null && to != null &&
        (active || (status == PartnerMessageTool.STATUS_PENDING && messageId == null)) &&
        to in partnerChatState.approvalMembersByChat[chatId].orEmpty()
    return when {
        waitingForOwner -> PartnerMessageRowState.WaitingForOwner
        active -> PartnerMessageRowState.Asking
        status == PartnerMessageTool.STATUS_REPLIED -> PartnerMessageRowState.Replied
        status == PartnerMessageTool.STATUS_PENDING -> when {
            messageId != null && messageId in partnerChatState.failedReplyIds -> PartnerMessageRowState.Refused
            messageId != null -> PartnerMessageRowState.Replied
            else -> PartnerMessageRowState.Pending
        }
        else -> PartnerMessageRowState.Refused
    }
}

private fun UIMessagePart.Tool.partnerMessageCall(): PartnerMessageCall {
    val input = inputAsJson() as? JsonObject
    val result = output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text
        ?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
    fun JsonObject.string(key: String) = this[key]?.jsonPrimitive?.contentOrNull
    val to = (result?.string(PartnerMessageTool.RESULT_PARTNER_ID) ?: input?.string(PartnerMessageTool.ARG_TO))
        ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
    return PartnerMessageCall(
        to = to,
        text = input?.string(PartnerMessageTool.ARG_TEXT).orEmpty(),
        status = result?.string(PartnerMessageTool.RESULT_STATUS),
        chatId = result?.string(PartnerMessageTool.RESULT_CHAT_ID)?.let { runCatching { Uuid.parse(it) }.getOrNull() },
        messageId = result?.string(PartnerMessageTool.RESULT_MESSAGE_ID)?.let { runCatching { Uuid.parse(it) }.getOrNull() },
    )
}

/**
 * A partner contacting another partner, inside its reply: the owner's approval the first time,
 * then one line that says how it went and opens the partners' chat.
 */
@Composable
internal fun ThreadPartnerMessage(tool: UIMessagePart.Tool, sender: Assistant?, onApproval: (String, Boolean) -> Unit) {
    val call = remember(tool.input, tool.output) { tool.partnerMessageCall() }
    val target = LocalSettings.current.assistants.firstOrNull { it.id == call.to }
    val targetName = target?.let { partnerName(it) } ?: call.to?.toString().orEmpty()
    if (tool.approvalState is ToolApprovalState.Pending) {
        PartnerMessagePermission(tool, sender, target, targetName, call.text, onApproval)
        return
    }
    val nav = LocalNavController.current
    val partnerChatState = LocalThreadPartnerChatState.current
    val resolvedChatId = call.chatId ?: if (!tool.isExecuted) call.to?.let { partnerChatState.directChatIds[it] } else null
    val rowState = partnerMessageRowState(tool, call.status, call.to, resolvedChatId, call.messageId, partnerChatState)
    val chatId = if (rowState == PartnerMessageRowState.Declined) null else resolvedChatId
    val waitingForOwner = rowState == PartnerMessageRowState.WaitingForOwner
    val label = when (rowState) {
        PartnerMessageRowState.Declined -> stringResource(R.string.im_partner_msg_declined, targetName)
        PartnerMessageRowState.WaitingForOwner -> stringResource(R.string.im_gc_needs_ok, targetName)
        PartnerMessageRowState.Asking -> stringResource(R.string.im_partner_msg_asking, targetName)
        PartnerMessageRowState.Replied -> stringResource(R.string.im_partner_msg_replied, targetName)
        PartnerMessageRowState.Pending -> stringResource(R.string.im_partner_msg_pending, targetName)
        PartnerMessageRowState.Refused -> stringResource(R.string.im_partner_msg_refused, targetName)
    }
    Surface(onClick = { chatId?.let { nav.navigate(Screen.PartnerChat(it.toString())) } }, enabled = chatId != null,
        color = Color.Transparent, shape = MaterialTheme.shapes.small) {
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            target?.let { AssistantAvatar(it.name, it.avatar, Modifier.size(22.dp)) }
            Text(label, Modifier.weight(1f, fill = false).shimmer(isLoading = rowState == PartnerMessageRowState.Asking),
                style = MaterialTheme.typography.bodyMedium,
                color = if (waitingForOwner) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (chatId != null) Text(stringResource(R.string.im_thread_view), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun PartnerMessagePermission(
    tool: UIMessagePart.Tool,
    sender: Assistant?,
    target: Assistant?,
    targetName: String,
    text: String,
    onApproval: (String, Boolean) -> Unit,
) {
    val toolCallId = tool.toolCallId
    var answered by remember(toolCallId) { mutableStateOf(false) }
    val senderName = sender?.let { partnerName(it) }.orEmpty()
    ImActionCard(title = stringResource(R.string.im_partner_msg_permission_title, senderName, targetName),
        leading = target?.let { { AssistantAvatar(it.name, it.avatar, Modifier.size(40.dp)) } }) {
        if (text.isNotBlank()) ImCardBlock {
            Text(text, Modifier.fillMaxWidth().padding(12.dp), maxLines = 6, overflow = TextOverflow.Ellipsis)
        }
        if (tool.isRelayApproval()) RelayApprovalNotice(tool)
        else Text(stringResource(R.string.im_partner_msg_permission_desc), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        ImCardButtons {
            ImCardButton(stringResource(R.string.im_p5_allow), enabled = !answered, onClick = { answered = true; onApproval(toolCallId, true) })
            ImCardOutlinedButton(stringResource(R.string.im_p5_not_now), enabled = !answered,
                onClick = { answered = true; onApproval(toolCallId, false) })
        }
    }
}
