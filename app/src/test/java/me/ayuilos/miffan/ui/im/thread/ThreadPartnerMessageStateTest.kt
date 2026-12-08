package me.ayuilos.miffan.ui.im.thread

import me.ayuilos.miffan.data.model.PartnerMessageTool
import me.rerere.ai.ui.ToolApprovalRecord
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.ToolDecision
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class ThreadPartnerMessageStateTest {
    private val partnerB = Uuid.random()
    private val chatId = Uuid.random()
    private val messageId = Uuid.random()

    private fun tool(
        output: List<UIMessagePart> = emptyList(),
        approvalState: ToolApprovalState = ToolApprovalState.Auto,
        decision: ToolDecision? = null,
    ) = UIMessagePart.Tool(
        toolCallId = "call-1",
        toolName = PartnerMessageTool.NAME,
        input = """{"to":"$partnerB","text":"hello"}""",
        output = output,
        approvalState = approvalState,
        approvalRecord = decision?.let { ToolApprovalRecord(decision = it) },
    )

    @Test
    fun explicitDeclineAndRepliedInChatShowDeclined() {
        val declinedTool = tool(
            output = listOf(UIMessagePart.Text("""{"error":"Tool execution denied by user."}""")),
            approvalState = ToolApprovalState.Denied("denied"),
            decision = ToolDecision.DECLINED,
        )
        assertEquals(
            PartnerMessageRowState.Declined,
            partnerMessageRowState(declinedTool, null, partnerB, chatId, null, ThreadPartnerChatState()),
        )

        val repliedInChatTool = tool(
            output = listOf(UIMessagePart.Text("""{"status":"not_run"}""")),
            approvalState = ToolApprovalState.Denied("replied"),
            decision = ToolDecision.REPLIED_IN_CHAT,
        )
        assertEquals(
            PartnerMessageRowState.Declined,
            partnerMessageRowState(repliedInChatTool, "not_run", partnerB, chatId, null, ThreadPartnerChatState()),
        )
    }

    @Test
    fun cancelledRunningToolShowsRefusedInsteadOfDeclined() {
        val cancelledTool = tool(
            output = listOf(UIMessagePart.Text("""{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}""")),
            approvalState = ToolApprovalState.Denied("Generation cancelled by user"),
            decision = ToolDecision.CANCELLED,
        )
        assertEquals(
            PartnerMessageRowState.Refused,
            partnerMessageRowState(cancelledTool, "cancelled", partnerB, chatId, null, ThreadPartnerChatState()),
        )
    }

    @Test
    fun pendingBackgroundDispatchTracksAskingApprovalRepliedAndFailedByMessageId() {
        val pendingTool = tool(
            output = listOf(UIMessagePart.Text("""{"status":"pending","chat_id":"$chatId","partner_id":"$partnerB","message_id":"$messageId"}""")),
        )

        assertEquals(
            PartnerMessageRowState.Asking,
            partnerMessageRowState(
                pendingTool,
                PartnerMessageTool.STATUS_PENDING,
                partnerB,
                chatId,
                messageId,
                ThreadPartnerChatState(pendingReplyIds = setOf(messageId)),
            ),
        )

        assertEquals(
            PartnerMessageRowState.WaitingForOwner,
            partnerMessageRowState(
                pendingTool,
                PartnerMessageTool.STATUS_PENDING,
                partnerB,
                chatId,
                messageId,
                ThreadPartnerChatState(
                    pendingReplyIds = setOf(messageId),
                    approvalMembersByChat = mapOf(chatId to setOf(partnerB)),
                ),
            ),
        )

        // Once this messageId is no longer pending, another approval for partnerB in the same chat must not re-flag it.
        assertEquals(
            PartnerMessageRowState.Replied,
            partnerMessageRowState(
                pendingTool,
                PartnerMessageTool.STATUS_PENDING,
                partnerB,
                chatId,
                messageId,
                ThreadPartnerChatState(
                    pendingReplyIds = emptySet(),
                    approvalMembersByChat = mapOf(chatId to setOf(partnerB)),
                ),
            ),
        )

        assertEquals(
            PartnerMessageRowState.Refused,
            partnerMessageRowState(
                pendingTool,
                PartnerMessageTool.STATUS_PENDING,
                partnerB,
                chatId,
                messageId,
                ThreadPartnerChatState(failedReplyIds = setOf(messageId)),
            ),
        )
    }

    @Test
    fun legacyPendingWithoutMessageIdPreservesPendingAndWaitingForOwner() {
        val legacyPending = tool(
            output = listOf(UIMessagePart.Text("""{"status":"pending","chat_id":"$chatId","partner_id":"$partnerB"}""")),
        )

        assertEquals(
            PartnerMessageRowState.Pending,
            partnerMessageRowState(legacyPending, PartnerMessageTool.STATUS_PENDING, partnerB, chatId, null, ThreadPartnerChatState()),
        )

        assertEquals(
            PartnerMessageRowState.WaitingForOwner,
            partnerMessageRowState(
                legacyPending,
                PartnerMessageTool.STATUS_PENDING,
                partnerB,
                chatId,
                null,
                ThreadPartnerChatState(approvalMembersByChat = mapOf(chatId to setOf(partnerB))),
            ),
        )
    }
}
