package me.ayuilos.miffan.service

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.ayuilos.miffan.data.ai.tools.local.LocalToolOption
import me.ayuilos.miffan.data.ai.tools.WORKSPACE_SHELL_TOOL_NAME
import me.ayuilos.miffan.data.datastore.Settings
import me.ayuilos.miffan.data.model.Assistant
import me.ayuilos.miffan.data.model.Conversation
import me.ayuilos.miffan.data.model.MessageNode
import me.ayuilos.miffan.data.model.MiffanHelpOverride
import me.ayuilos.miffan.data.model.toLinearMessageNodes
import me.ayuilos.miffan.data.model.withWorkspaceBinding
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.isRepliedInChat
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolTargetSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatServiceTest {
    @Test
    fun `editing a user message creates a sibling branch and preserves the original reply`() {
        val originalUserMessage = UIMessage.user("Original question")
        val editedUserMessage = UIMessage.user("Edited question")
        val originalReply = UIMessage.assistant("Original reply")
        val editedReply = UIMessage.assistant("Edited reply")
        val originalNodes = listOf(originalUserMessage, originalReply).toLinearMessageNodes()
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = originalNodes,
            selectedRootId = originalNodes.first().id,
        )

        val editedNode = MessageNode(message = editedUserMessage)
        val editedConversation = conversation.addNodeAndSelect(editedNode)
        val withReply = editedConversation.updateCurrentMessages(listOf(editedUserMessage, editedReply))

        assertEquals(listOf(editedUserMessage, editedReply), withReply.currentMessages)
        assertEquals(
            listOf(originalUserMessage, originalReply),
            withReply.selectNode(originalNodes.first().id).currentMessages,
        )
    }

    @Test
    fun `regenerating an assistant reply creates a sibling and switching restores descendants`() {
        val userMessage = UIMessage.user("Question")
        val originalReply = UIMessage.assistant("Original reply")
        val followUp = UIMessage.user("Follow-up")
        val followUpReply = UIMessage.assistant("Follow-up reply")
        val originalNodes = listOf(userMessage, originalReply, followUp, followUpReply).toLinearMessageNodes()
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = originalNodes,
            selectedRootId = originalNodes.first().id,
        )
        val regeneratedReply = UIMessage.assistant("Regenerated reply")

        val regenerated = conversation.updateCurrentMessages(listOf(userMessage, regeneratedReply))

        assertEquals(listOf(userMessage, regeneratedReply), regenerated.currentMessages)
        assertEquals(
            listOf(userMessage, originalReply, followUp, followUpReply),
            regenerated.selectNode(originalNodes[1].id).currentMessages,
        )
    }

    @Test
    fun `deleting the selected branch removes only its subtree and restores a sibling`() {
        val originalMessages = listOf(
            UIMessage.user("Original question"),
            UIMessage.assistant("Original reply"),
        )
        val originalNodes = originalMessages.toLinearMessageNodes()
        val base = Conversation(
            assistantId = Uuid.random(),
            messageNodes = originalNodes,
            selectedRootId = originalNodes.first().id,
        )
        val editedUser = UIMessage.user("Edited question")
        val editedRoot = MessageNode(message = editedUser)
        val edited = base.addNodeAndSelect(editedRoot)
            .updateCurrentMessages(listOf(editedUser, UIMessage.assistant("Edited reply")))

        val restored = edited.deleteNodeSubtree(editedRoot.id)

        assertEquals(originalMessages, restored.currentMessages)
        assertEquals(originalNodes.map { it.id }.toSet(), restored.messageNodes.map { it.id }.toSet())
    }

    @Test
    fun `completion feedback requires an assistant reply without pending approval`() {
        val reply = UIMessage.assistant("Done")
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = listOf(MessageNode.of(reply)))
        assertEquals(reply.id, conversation.completedAssistantReplyId())
        assertNull(conversation.completedAssistantReplyId(conversation))
        assertNull(conversation.copy(messageNodes = emptyList()).completedAssistantReplyId())
        assertNull(conversation.copy(messageNodes = listOf(MessageNode.of(UIMessage.user("Queued")))).completedAssistantReplyId())
        assertNull(conversation.copy(messageNodes = listOf(MessageNode.of(UIMessage.assistant("")))).completedAssistantReplyId())
        val pending = reply.copy(parts = reply.parts + tool("approval", "ask_user", ToolApprovalState.Pending))
        assertNull(conversation.copy(messageNodes = listOf(MessageNode.of(pending))).completedAssistantReplyId())
    }

    @Test
    fun `a cut-short reply goes on only when its tools already did something`() {
        fun conversation(vararg messages: UIMessage) = Conversation(assistantId = Uuid.random(), messageNodes = messages.toList().toLinearMessageNodes())
        val done = tool("done", "search_web", ToolApprovalState.Auto).copy(output = listOf(UIMessagePart.Text("{}")))
        val reply = UIMessage.assistant("我先查一下")
        assertTrue(conversation(UIMessage.user("查"), reply.copy(parts = reply.parts + done)).canContinueReply())
        // Nothing to keep: the request failed before any call returned, or no reply exists yet.
        assertFalse(conversation(UIMessage.user("查"), reply).canContinueReply())
        assertFalse(conversation(UIMessage.user("查")).canContinueReply())
        assertFalse(conversation(UIMessage.user("查"), reply.copy(parts = reply.parts + tool("a", "search_web", ToolApprovalState.Auto))).canContinueReply())
        // A waiting approval is the owner's to answer, not something to run past.
        val waiting = reply.copy(parts = reply.parts + done + tool("ask", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Pending))
        assertFalse(conversation(UIMessage.user("查"), waiting).canContinueReply())
    }

    @Test
    fun `calls a cut-short turn left without a result are told apart from refused ones`() {
        val done = tool("done", "search_web", ToolApprovalState.Auto).copy(output = listOf(UIMessagePart.Text("{}")))
        val cut = tool("cut", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Approved)
        val waiting = tool("ask", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Pending)
        val settled = UIMessage.assistant("").copy(parts = listOf(done, cut, waiting)).settleInterruptedTools().getTools()
        assertEquals(done, settled[0])
        assertTrue(settled[1].isExecuted)
        assertTrue("interrupted" in (settled[1].output.single() as UIMessagePart.Text).text)
        // Not a refusal: the owner's approval stands on record.
        assertEquals(ToolApprovalState.Approved, settled[1].approvalState)
        assertEquals(waiting, settled[2])
        val whole = UIMessage.assistant("好了").copy(parts = listOf(done))
        assertEquals(whole, whole.settleInterruptedTools())
    }

    @Test
    fun `a message written after the app closed mid-turn does not call the unfinished call cancelled`() {
        fun conversation(vararg messages: UIMessage) = Conversation(
            assistantId = Uuid.random(),
            messageNodes = messages.toList().toLinearMessageNodes(),
        )
        val done = tool("done", "search_web", ToolApprovalState.Auto).copy(output = listOf(UIMessagePart.Text("{}")))
        val cut = tool("cut", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Approved)
        val waiting = tool("ask", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Pending)
        val reply = UIMessage.assistant("").copy(parts = listOf(done, cut, waiting))
        val c = conversation(UIMessage.user("查"), reply)

        val settled = c.settleCutShortReply()
        val tools = settled.currentMessages.last().settleUnfinishedTools(repliedInChat = true).getTools()

        val cutTool = tools.single { it.toolCallId == "cut" }
        assertTrue((cutTool.output.single() as UIMessagePart.Text).text.contains("interrupted"))
        assertEquals(ToolApprovalState.Approved, cutTool.approvalState)
        assertTrue(tools.single { it.toolCallId == "ask" }.approvalState.isRepliedInChat)
        assertEquals(done, tools.single { it.toolCallId == "done" })

        val userLast = conversation(UIMessage.user("查"))
        assertSame(userLast, userLast.settleCutShortReply())
        val finishedOnly = conversation(
            UIMessage.user("查"),
            UIMessage.assistant("").copy(parts = listOf(done)),
        )
        assertSame(finishedOnly, finishedOnly.settleCutShortReply())
    }

    @Test
    fun `a cut-short notice shows only in its own conversation`() {
        val chat = Uuid.random()
        val other = Uuid.random()
        val interruptedChat = ChatError(error = GenerationInterruptedException("cut short"), conversationId = chat)
        val interruptedOther = ChatError(error = GenerationInterruptedException("cut short"), conversationId = other)
        val plainOther = ChatError(error = IllegalStateException("other"), conversationId = other)
        val plainWithoutConversation = ChatError(error = IllegalStateException("plain"), conversationId = null)
        val errors = listOf(interruptedChat, interruptedOther, plainOther, plainWithoutConversation)

        assertEquals(listOf(interruptedChat, plainOther, plainWithoutConversation), errors.shownIn(chat))
    }

    @Test
    fun `writing in chat answers a waiting approval without approving it`() {
        val reply = UIMessage.assistant("Let me click it").let {
            it.copy(parts = it.parts + tool("click", "computer_click", ToolApprovalState.Pending) +
                tool("cut", "workspace_shell", ToolApprovalState.Auto))
        }

        val finished = reply.copy(finishedAt = reply.createdAt)
        assertEquals(reply.createdAt, finished.settleUnfinishedTools(repliedInChat = true).finishedAt)
        val settled = reply.settleUnfinishedTools(repliedInChat = true).getTools()

        val click = settled.single { it.toolCallId == "click" }
        assertTrue(click.approvalState.isRepliedInChat)
        assertTrue(click.isExecuted)
        assertTrue((click.output.single() as UIMessagePart.Text).text.contains("asked to approve it"))
        // A call the user cut off was never waiting for them, so it stays cancelled.
        val cut = settled.single { it.toolCallId == "cut" }
        assertFalse(cut.approvalState.isRepliedInChat)
        assertTrue(cut.approvalState is ToolApprovalState.Denied)
        // Stopping the generation is not an answer.
        assertFalse(reply.settleUnfinishedTools(repliedInChat = false).getTools().any { it.approvalState.isRepliedInChat })
    }

    @Test
    fun `always allow approves pending shell tools on selected branches only`() {
        val target = shellTarget()
        val selectedMessage = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                tool("shell-1", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Pending, target),
                tool("other", "ask_user", ToolApprovalState.Pending),
                tool("shell-auto", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Auto, target),
            ),
        )
        val unselectedMessage = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(tool("shell-old", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Pending, target)),
        )
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(
                MessageNode(message = unselectedMessage),
                MessageNode(message = selectedMessage),
            ),
            selectedRootId = null,
        )
        val selectedConversation = conversation.selectNode(conversation.messageNodes[1].id)

        val updated = selectedConversation.approvePendingWorkspaceShellTools(target, shellEnabled = true)
        val selectedTools = updated.getMessageNodeByMessageId(selectedMessage.id)!!.message.parts
            .filterIsInstance<UIMessagePart.Tool>()

        assertEquals(ToolApprovalState.Approved, selectedTools[0].approvalState)
        assertEquals(ToolApprovalState.Pending, selectedTools[1].approvalState)
        assertEquals(ToolApprovalState.Auto, selectedTools[2].approvalState)
        assertEquals(
            ToolApprovalState.Pending,
            (updated.getMessageNodeByMessageId(unselectedMessage.id)!!.message.parts.single() as UIMessagePart.Tool).approvalState,
        )
        assertTrue(updated.hasPendingToolApprovals())
        assertFalse(updated.hasPendingWorkspaceShellTools())
    }

    @Test
    fun `always allow resolves the whole pending shell batch`() {
        val target = shellTarget()
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(
                MessageNode.of(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = (1..4).map { index ->
                            tool("shell-$index", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Pending, target)
                        },
                    )
                )
            ),
        )

        val updated = conversation.approvePendingWorkspaceShellTools(target, shellEnabled = true)

        assertFalse(updated.hasPendingToolApprovals())
        assertFalse(updated.hasPendingWorkspaceShellTools())
        assertTrue(
            updated.messageNodes.single().currentMessage.parts
                .filterIsInstance<UIMessagePart.Tool>()
                .all { it.approvalState is ToolApprovalState.Approved }
        )
    }

    @Test
    fun `always allow invalidates stale and targetless pending shell calls`() {
        val target = shellTarget()
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode.of(UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    tool("valid", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Pending, target),
                    tool("stale", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Pending,
                        target.copy(hostConnectionRevision = "changed")),
                    tool("legacy", WORKSPACE_SHELL_TOOL_NAME, ToolApprovalState.Pending),
                ),
            ))),
        )

        val tools = conversation.approvePendingWorkspaceShellTools(target, shellEnabled = true)
            .messageNodes.single().currentMessage.parts.filterIsInstance<UIMessagePart.Tool>()
        assertEquals(ToolApprovalState.Approved, tools[0].approvalState)
        assertTrue(tools[1].approvalState is ToolApprovalState.Denied)
        assertTrue(tools[2].approvalState is ToolApprovalState.Denied)
    }

    @Test
    fun `fork conversation inherits folder and workspace context`() {
        val source = Conversation(
            assistantId = Uuid.random(),
            title = "Source conversation",
            messageNodes = emptyList(),
            workspaceCwd = "/workspace/project",
            folderId = Uuid.random(),
        )

        val fork = createForkConversation(source, emptyList())

        assertNotEquals(source.id, fork.id)
        assertEquals(source.assistantId, fork.assistantId)
        assertEquals(source.workspaceCwd, fork.workspaceCwd)
        assertEquals(source.folderId, fork.folderId)
        assertEquals("", fork.title)
        assertFalse(fork.isPinned)
    }

    @Test
    fun `forking from an edited branch copies only that complete path into a new conversation`() {
        val openingQuestion = UIMessage.user("Opening question")
        val openingReply = UIMessage.assistant("Opening reply")
        val originalFollowUp = UIMessage.user("Original follow-up")
        val originalReply = UIMessage.assistant("Original follow-up reply")
        val originalNodes = listOf(
            openingQuestion,
            openingReply,
            originalFollowUp,
            originalReply,
        ).toLinearMessageNodes()
        val base = Conversation(
            assistantId = Uuid.random(),
            messageNodes = originalNodes,
            selectedRootId = originalNodes.first().id,
        )
        val editedFollowUp = UIMessage.user("Edited follow-up")
        val editedReply = UIMessage.assistant("Edited follow-up reply")
        val source = base
            .addNodeAndSelect(
                MessageNode(
                    message = editedFollowUp,
                    parentId = originalNodes[1].id,
                )
            )
            .appendMessage(editedReply)

        val copiedNodes = requireNotNull(source.copyMessagePathForFork(editedReply.id))
        val fork = createForkConversation(source, copiedNodes)

        assertNotEquals(source.id, fork.id)
        assertEquals(
            listOf(openingQuestion, openingReply, editedFollowUp, editedReply),
            fork.currentMessages,
        )
        assertFalse(fork.currentMessages.contains(originalFollowUp))
        assertFalse(fork.currentMessages.contains(originalReply))
        assertTrue(copiedNodes.map { it.id }.none(source.messageNodes.map { it.id }.toSet()::contains))
        assertNull(copiedNodes.first().parentId)
        copiedNodes.zipWithNext().forEach { (parent, child) ->
            assertEquals(parent.id, child.parentId)
            assertEquals(child.id, parent.selectedChildId)
        }
        assertNull(copiedNodes.last().selectedChildId)
        assertEquals(
            listOf(openingQuestion, openingReply, originalFollowUp, originalReply),
            source.selectNode(originalNodes[2].id).currentMessages,
        )
    }

    @Test
    fun `a hidden search result activates its complete path without losing other paths`() {
        val openingQuestion = UIMessage.user("Opening question")
        val openingReply = UIMessage.assistant("Opening reply")
        val originalFollowUp = UIMessage.user("Original follow-up")
        val originalReply = UIMessage.assistant("Original reply")
        val originalNodes = listOf(
            openingQuestion,
            openingReply,
            originalFollowUp,
            originalReply,
        ).toLinearMessageNodes()
        val base = Conversation(
            assistantId = Uuid.random(),
            messageNodes = originalNodes,
            selectedRootId = originalNodes.first().id,
        )
        val alternateFollowUp = UIMessage.user("Search target branch")
        val alternateNode = MessageNode(
            message = alternateFollowUp,
            parentId = originalNodes[1].id,
        )
        val alternateReply = UIMessage.assistant("Hidden branch reply")
        val withAlternatePath = base
            .addNodeAndSelect(alternateNode)
            .appendMessage(alternateReply)
        val showingOriginalPath = withAlternatePath.selectNode(originalNodes[2].id)

        val pathsBeforeSelection = showingOriginalPath.getMessagePaths()
        val pathMessageIdsBeforeSelection = pathsBeforeSelection.map { path ->
            path.map { it.message.id }
        }
        val searchTargetNode = requireNotNull(
            showingOriginalPath.getMessageNodeByMessageId(alternateFollowUp.id)
        )
        val activated = showingOriginalPath.selectNode(searchTargetNode.id)

        assertEquals(2, pathsBeforeSelection.size)
        assertEquals(
            listOf(openingQuestion, openingReply, alternateFollowUp, alternateReply),
            activated.currentMessages,
        )
        assertEquals(searchTargetNode.id, activated.currentMessageNodes[2].id)
        assertEquals(
            pathMessageIdsBeforeSelection,
            activated.getMessagePaths().map { path -> path.map { it.message.id } },
        )
        assertEquals(
            listOf(openingQuestion, openingReply, originalFollowUp, originalReply),
            activated.selectNode(originalNodes[2].id).currentMessages,
        )
    }

    private fun tool(
        id: String,
        name: String,
        state: ToolApprovalState,
        target: WorkspaceToolTargetSnapshot? = null,
    ) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = name,
        input = "{}",
        approvalState = state,
        workspaceTarget = target,
    )

    private fun shellTarget(assistant: Assistant = Assistant()): WorkspaceToolTargetSnapshot =
        WorkspaceToolTargetSnapshot(
            assistantId = assistant.id.toString(),
            workspacePermissionRevision = assistant.workspacePermissionRevision,
            workspaceId = assistant.workspaceId?.toString() ?: Uuid.random().toString(),
            scopeId = assistant.workspaceScopeId?.toString(),
            kind = "LOCAL",
            localRoot = "/rootfs",
            workspaceName = "Local",
        )

    @Test
    fun `background generation params include model custom request configuration`() {
        val headers = listOf(CustomHeader(name = "X-Gateway-Token", value = "test-token"))
        val bodies = listOf(CustomBody(key = "gateway_mode", value = JsonPrimitive("strict")))
        val model = Model(
            modelId = "custom-chat-model",
            customHeaders = headers,
            customBodies = bodies,
        )

        val params = backgroundTextGenerationParams(model)

        assertEquals(model, params.model)
        assertEquals(ReasoningLevel.AUTO, params.reasoningLevel)
        assertEquals(headers, params.customHeaders)
        assertEquals(bodies, params.customBody)
    }

    @Test
    fun `external web search is disabled when assistant preference is disabled`() {
        val assistant = Assistant(enableWebSearch = false)
        val model = Model()

        assertFalse(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `external web search is enabled when assistant preference is enabled`() {
        val assistant = Assistant(enableWebSearch = true)
        val model = Model()

        assertTrue(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `built-in search suppresses enabled external web search`() {
        val assistant = Assistant(enableWebSearch = true)
        val model = Model(tools = setOf(BuiltInTools.Search))

        assertFalse(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `built-in search remains exclusive when external web search is disabled`() {
        val assistant = Assistant(enableWebSearch = false)
        val model = Model(tools = setOf(BuiltInTools.Search))

        assertFalse(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `unrelated built-in tools do not suppress external web search`() {
        val assistant = Assistant(enableWebSearch = true)
        val model = Model(tools = setOf(BuiltInTools.UrlContext))

        assertTrue(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `extension management is disabled unless assistant opts in`() {
        val model = Model(abilities = listOf(ModelAbility.TOOL))

        assertFalse(shouldEnableExtensionManagement(Assistant(), model))
    }

    @Test
    fun `extension management requires model tool ability`() {
        val assistant = Assistant(
            localTools = listOf(LocalToolOption.ExtensionManagement),
        )

        assertFalse(shouldEnableExtensionManagement(assistant, Model()))
        assertTrue(
            shouldEnableExtensionManagement(
                assistant,
                Model(abilities = listOf(ModelAbility.TOOL)),
            )
        )
    }

    @Test
    fun `miffan help follows the global setting by default`() {
        val model = Model(abilities = listOf(ModelAbility.TOOL))

        assertTrue(shouldEnableMiffanHelp(Assistant(), model, globalEnabled = true))
        assertFalse(shouldEnableMiffanHelp(Assistant(), model, globalEnabled = false))
    }

    @Test
    fun `assistant can override the global miffan help setting`() {
        val model = Model(abilities = listOf(ModelAbility.TOOL))

        assertTrue(
            shouldEnableMiffanHelp(
                Assistant(miffanHelpOverride = MiffanHelpOverride.ENABLED),
                model,
                globalEnabled = false,
            )
        )
        assertFalse(
            shouldEnableMiffanHelp(
                Assistant(miffanHelpOverride = MiffanHelpOverride.DISABLED),
                model,
                globalEnabled = true,
            )
        )
    }

    @Test
    fun `miffan help always requires model tool ability`() {
        val forcedOn = Assistant(miffanHelpOverride = MiffanHelpOverride.ENABLED)

        assertFalse(shouldEnableMiffanHelp(forcedOn, Model(), globalEnabled = true))
    }

    @Test
    fun `persistent shell approval changes only the matching assistant scope`() {
        val workspaceId = Uuid.random()
        val first = Assistant().withWorkspaceBinding(workspaceId)
        val second = Assistant().withWorkspaceBinding(workspaceId)
        val target = shellTarget(first)
        val updated = Settings(assistants = listOf(first, second))
            .withWorkspaceShellAllowedFor(first, target)

        assertFalse(updated.assistants[0].workspaceShellApprovalRequired)
        assertTrue(updated.assistants[1].workspaceShellApprovalRequired)
    }

    @Test
    fun `stale shell approval cannot cross a changed binding`() {
        val assistant = Assistant().withWorkspaceBinding(Uuid.random())
        val rebound = assistant.withWorkspaceBinding(Uuid.random())
        val updated = Settings(assistants = listOf(rebound))
            .withWorkspaceShellAllowedFor(assistant, shellTarget(assistant))

        assertTrue(updated.assistants.single().workspaceShellApprovalRequired)
    }
}
