package me.ayuilos.miffan.data.ai

import android.util.Log
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ayuilos.miffan.data.datastore.Settings
import me.ayuilos.miffan.data.model.Assistant
import me.ayuilos.miffan.utils.JsonInstant
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Each result of a batch of tool calls is shown when it arrives, and the call under way is known while it runs.
 * Calls that only read ([Tool.concurrent]) run side by side; the others one by one, in the order asked.
 */
class GenerationToolResultsTest {
    private val running = MutableStateFlow<Map<String, Long>>(emptyMap())

    @Before
    fun quietLog() {
        mockkStatic(Log::class)
        every { Log.i(any(), any()) } returns 0
        every { Log.d(any(), any()) } returns 0
    }

    @After
    fun restoreLog() = unmockkStatic(Log::class)

    /** A reply whose model asks for one call of each of [tools] (ids a, b, c…) and then says "done". */
    private fun reply(vararg tools: Tool): Flow<List<UIMessage>> =
        chunks(*tools).filterIsInstance<GenerationChunk.Messages>().map { it.messages }

    private fun chunks(vararg tools: Tool): Flow<GenerationChunk> {
        val assistant = Assistant(streamOutput = true)
        val model = Model(modelId = "test")
        val setting = ProviderSetting.OpenAI(models = listOf(model))
        val provider = mockk<Provider<ProviderSetting.OpenAI>>()
        val manager = mockk<ProviderManager>()
        every { manager.getProviderByType(setting) } returns provider
        var attempts = 0
        coEvery { provider.streamText(setting, any(), any()) } answers {
            val attempt = attempts++
            flow {
                if (attempt == 0) tools.forEachIndexed { index, tool ->
                    val id = ('a' + index).toString()
                    emit(StreamChunk.ToolCallStart(id, tool.name))
                    emit(StreamChunk.ToolCallDelta(id, inputDelta = "{}"))
                    emit(StreamChunk.ToolCallEnd(id))
                } else {
                    emit(StreamChunk.TextStart("t"))
                    emit(StreamChunk.TextDelta("t", "done"))
                    emit(StreamChunk.TextEnd("t"))
                }
                emit(StreamChunk.Finish())
            }
        }
        return GenerationHandler(mockk(relaxed = true), manager, JsonInstant, mockk(), mockk(), mockk()).generateText(
            Settings(providers = listOf(setting)), model, listOf(UIMessage.user("hello")),
            assistant = assistant, tools = tools.toList(), maxSteps = 2,
            runningTools = running, access = AgentAccess.forAssistant(assistant, true),
        )
    }

    private fun finish(vararg tools: Tool): List<List<UIMessage>> = runBlocking {
        withTimeout(10_000) { reply(*tools).toList() }
    }.also { seen ->
        assertEquals("done", seen.last().last().toText().trim())
        assertTrue(running.value.isEmpty())
    }

    private fun List<UIMessage>.results() = flatMap { it.getTools() }.filter { it.isExecuted }
        .associate { it.toolCallId to it.output.joinToString { part -> (part as UIMessagePart.Text).text } }

    /** The ids of the calls that had a result, after each update. */
    private fun List<List<UIMessage>>.executed() = map { it.results().keys.toList() }

    @Test
    fun resultsOfABatchAreShownOneByOneAndTheRunningCallIsKnown() {
        val runningDuring = mutableListOf<Set<String>>()
        fun tool(name: String) = Tool(name = name, description = "", execute = {
            runningDuring += running.value.keys
            listOf(UIMessagePart.Text("$name result"))
        })
        val executed = finish(tool("first"), tool("second")).executed()
        assertTrue("the first result waited for the second: $executed", listOf("a") in executed)
        assertEquals(listOf("a", "b"), executed.last())
        assertEquals(listOf(setOf("a"), setOf("b")), runningDuring)
    }

    @Test
    fun readOnlyCallsRunSideBySideAndEachResultShowsWhenItArrives() {
        val slowStarted = CompletableDeferred<Unit>()
        val fastDone = CompletableDeferred<Unit>()
        val slow = Tool(name = "slow", description = "", concurrent = true, execute = {
            slowStarted.complete(Unit)
            fastDone.await() // only returns if the other call ran while this one was still under way
            listOf(UIMessagePart.Text("slow result"))
        })
        val fast = Tool(name = "fast", description = "", concurrent = true, execute = {
            slowStarted.await()
            fastDone.complete(Unit)
            listOf(UIMessagePart.Text("fast result"))
        })
        val executed = finish(slow, fast).executed()
        assertTrue("the faster result waited for the slower: $executed", listOf("b") in executed)
        // The calls keep the order the model asked in, whichever finished first.
        assertEquals(listOf("a", "b"), executed.last())
    }

    @Test
    fun aCallThatChangesSomethingWaitsForTheReadsBeforeItAndHoldsUpThoseAfter() {
        val log = Collections.synchronizedList(mutableListOf<String>())
        fun tool(name: String, concurrent: Boolean) = Tool(name = name, description = "", concurrent = concurrent, execute = {
            log += "$name start"
            delay(30)
            log += "$name end"
            listOf(UIMessagePart.Text("$name result"))
        })
        finish(tool("read1", true), tool("read2", true), tool("write", false), tool("read3", true))
        val write = log.indexOf("write start")
        assertEquals(setOf("read1 start", "read1 end", "read2 start", "read2 end"), log.take(write).toSet())
        assertEquals(listOf("write start", "write end", "read3 start", "read3 end"), log.drop(write))
    }

    @Test
    fun theTurnIsWorthSavingAfterEachCallThatMayChangeSomethingAndAfterABatchOfReads() {
        fun tool(name: String, concurrent: Boolean) = Tool(name = name, description = "", concurrent = concurrent, execute = {
            listOf(UIMessagePart.Text("$name result"))
        })
        val seen = runBlocking {
            withTimeout(10_000) {
                chunks(tool("read1", true), tool("read2", true), tool("write", false), tool("read3", true)).toList()
            }
        }
        // What a save at each checkpoint would hold.
        val saved = seen.mapIndexedNotNull { index, chunk ->
            if (chunk != GenerationChunk.Checkpoint) return@mapIndexedNotNull null
            (seen.take(index).last { it is GenerationChunk.Messages } as GenerationChunk.Messages).messages.results().keys.sorted()
        }
        assertEquals(listOf(listOf("a", "b"), listOf("a", "b", "c"), listOf("a", "b", "c", "d")), saved)
    }

    @Test
    fun noMoreThanThreeReadsRunAtOnce() {
        val now = AtomicInteger()
        val most = AtomicInteger()
        val tools = (1..7).map { index ->
            Tool(name = "read$index", description = "", concurrent = true, execute = {
                most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
                delay(30)
                now.decrementAndGet()
                listOf(UIMessagePart.Text("result"))
            })
        }
        assertEquals(7, finish(*tools.toTypedArray()).last().results().size)
        assertEquals(3, most.get())
    }

    @Test
    fun aFailedReadDoesNotStopTheOnesBesideIt() {
        val broken = Tool(name = "broken", description = "", concurrent = true, execute = { error("no network") })
        val fine = Tool(name = "fine", description = "", concurrent = true, execute = {
            delay(30)
            listOf(UIMessagePart.Text("fine result"))
        })
        val results = finish(broken, fine).last().results()
        assertTrue(results.getValue("a"), "no network" in results.getValue("a"))
        assertEquals("fine result", results["b"])
    }

    @Test
    fun stoppingTheReplyStopsEveryCallUnderWay() {
        val started = AtomicInteger()
        val stopped = AtomicInteger()
        val bothStarted = CompletableDeferred<Unit>()
        fun waiting(name: String) = Tool(name = name, description = "", concurrent = true, execute = {
            if (started.incrementAndGet() == 2) bothStarted.complete(Unit)
            try { awaitCancellation() } finally { stopped.incrementAndGet() }
        })
        val seen = Collections.synchronizedList(mutableListOf<List<UIMessage>>())
        runBlocking {
            val job = launch(Dispatchers.Default) { reply(waiting("one"), waiting("two")).collect { seen += it } }
            withTimeout(10_000) { bothStarted.await() }
            assertEquals(setOf("a", "b"), running.value.keys)
            job.cancelAndJoin()
        }
        assertEquals(2, stopped.get())
        assertTrue(running.value.isEmpty())
        // Stopping is no tool failure: neither call got an error for a result.
        assertTrue(seen.last().results().isEmpty())
    }
}
