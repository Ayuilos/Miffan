package me.ayuilos.miffan.ui.im.thread

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart

/**
 * A reply in the order things happened: what the user reads (text, pictures, prompts), with the partner's
 * steps between them as they were taken. Steps in a row share one record; the computer work of the whole reply
 * (computer actions and the steps in the partner's own mini box) shares one card, where it first appears.
 */
internal sealed interface ThreadReplyBlock {
    data class Content(val part: UIMessagePart) : ThreadReplyBlock
    data class Steps(val tools: List<UIMessagePart.Tool>, val steps: List<ThreadStep>) : ThreadReplyBlock
    data class Computer(val tools: List<UIMessagePart.Tool>) : ThreadReplyBlock
}

/**
 * [recordSteps] off: the reply's plain steps stay hidden, and do not split the computer actions around them.
 * Computer actions waiting for the owner join the computer card too, which asks for them one by one in place.
 */
internal fun threadReplyBlocks(
    parts: List<UIMessagePart>,
    recordSteps: Boolean,
    cache: ThreadToolCache = ThreadToolCache(),
): List<ThreadReplyBlock> {
    val blocks = mutableListOf<ThreadReplyBlock>()
    // Steps in a row, which become one record when something else follows them.
    var run = mutableListOf<UIMessagePart.Tool>()
    fun add(block: ThreadReplyBlock?) {
        if (run.isNotEmpty()) {
            blocks += ThreadReplyBlock.Steps(run, run.mapNotNull(cache::step))
            run = mutableListOf()
        }
        if (block != null) blocks += block
    }
    val hasComputer = parts.any {
        it is UIMessagePart.Tool && it.isComputerTool() && it.approvalState !is ToolApprovalState.Denied
    }
    fun addComputer(tool: UIMessagePart.Tool) {
        val index = blocks.indexOfFirst { it is ThreadReplyBlock.Computer }
        if (index >= 0) blocks[index] = ThreadReplyBlock.Computer((blocks[index] as ThreadReplyBlock.Computer).tools + tool)
        else add(ThreadReplyBlock.Computer(listOf(tool)))
    }
    for (part in parts) {
        when (part) {
            is UIMessagePart.Text -> if (part.text.isNotBlank()) add(ThreadReplyBlock.Content(part))
            is UIMessagePart.Image, is UIMessagePart.Document -> add(ThreadReplyBlock.Content(part))
            is UIMessagePart.Tool -> when {
                // Answered questions are part of the card (a declined one shows as how the record ends), not lines of their own.
                part.isComputerTool() && (part.approvalState !is ToolApprovalState.Denied || hasComputer) -> addComputer(part)
                part.isThreadPrompt() || part.isImageGeneration() || part.addedCalendarEvent() != null ->
                    add(ThreadReplyBlock.Content(part))
                // What it does in its own mini box is computer work too, once there is a record to put it in.
                (recordSteps || hasComputer) && part.isMiniBoxStep(cache) -> addComputer(part)
                recordSteps && cache.step(part) != null -> run += part
            }
            else -> Unit
        }
    }
    add(null)
    return blocks
}
