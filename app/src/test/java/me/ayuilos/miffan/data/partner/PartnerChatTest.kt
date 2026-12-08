package me.ayuilos.miffan.data.partner

import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import me.ayuilos.miffan.data.ai.AgentAccess
import me.ayuilos.miffan.data.ai.tools.buildPartnerMessageTools as productionPartnerTools
import me.ayuilos.miffan.data.datastore.Settings
import me.ayuilos.miffan.data.datastore.SettingsStore
import me.ayuilos.miffan.data.model.*
import me.ayuilos.miffan.data.thread.withMigratedChatOrganization
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class PartnerChatTest {
    private val a = Assistant(name = "小A", systemPrompt = "A introduction\nmore")
    private val b = Assistant(name = "小B")
    private val c = Assistant(name = "小C")
    private fun caller(origin: MessageOrigin? = null, chatId: Uuid? = null) =
        Conversation(assistantId = a.id, chatId = chatId, messageNodes = emptyList())
            .appendMessage(UIMessage.user("trigger"), origin = origin)
    private suspend fun buildPartnerMessageTools(caller: Conversation, settingsStore: SettingsStore, service: DefaultPartnerChatService) =
        productionPartnerTools(caller, AgentAccess.forTurn(a, caller), settingsStore, service)
    private fun JsonObject.status() = getValue(PartnerMessageTool.RESULT_STATUS).jsonPrimitive.content

    private inner class Fixture(scope: CoroutineScope, timeout: Long = 90_000) {
        val store = FakePartnerStore()
        val settings = MutableStateFlow(Settings(assistants = listOf(a, b, c)))
        val settingsStore = mockk<SettingsStore>()
        val segments = mutableMapOf<Uuid, Conversation>()
        val runtime = mockk<PartnerChatRuntime>()
        val generated = mutableListOf<Conversation>()
        val prefs = MutableStateFlow(me.ayuilos.miffan.data.thread.ThreadListPrefs())
        val notifications = mutableListOf<PartnerChatMessage>()
        val segmentFlows = mutableMapOf<Uuid, MutableStateFlow<Conversation?>>()
        val liveSegmentFlows = mutableMapOf<Uuid, MutableStateFlow<Conversation?>>()
        val connectedFlows = mutableMapOf<Uuid, MutableStateFlow<Boolean>>()
        val service: DefaultPartnerChatService
        init {
            every { settingsStore.settingsFlow } returns settings
            coEvery { settingsStore.update(any<(Settings) -> Settings>()) } coAnswers {
                settings.value = firstArg<(Settings) -> Settings>()(settings.value)
            }
            every { runtime.observeSegment(any()) } answers { segmentFlows.getOrPut(firstArg()) { MutableStateFlow(segments[firstArg()]) } }
            every { runtime.observeLiveSegment(any()) } answers { liveSegmentFlows.getOrPut(firstArg()) { MutableStateFlow(segments[firstArg()]) } }
            every { runtime.observeConnected(any()) } answers { connectedFlows.getOrPut(firstArg()) { MutableStateFlow(false) } }
            coEvery { runtime.answerApproval(any(), any(), any(), any()) } just Runs
            coEvery { runtime.loadSegment(any()) } coAnswers { segments[firstArg()] }
            coEvery { runtime.saveSegment(any()) } coAnswers { segments[firstArg<Conversation>().id] = firstArg() }
            coEvery { runtime.generate(any()) } coAnswers {
                val segment = firstArg<Conversation>(); generated += segment
                segments[segment.id] = segment.appendMessage(UIMessage.assistant("reply"))
                "reply"
            }
            coEvery { runtime.keepAlive(any()) } returns {}
            coEvery { runtime.keepAliveChat(any()) } returns {}
            coEvery { runtime.wake(any(), any(), any(), any()) } just Runs
            coEvery { runtime.ownerNote(any(), any(), any()) } just Runs
            coEvery { runtime.stop(any()) } just Runs
            every { runtime.reportFailure(any(), any()) } just Runs
            service = DefaultPartnerChatService(store, settingsStore, runtime, scope, timeout, prefs, PartnerGroupNotifications { chat, message, trigger ->
                if (shouldNotifyGroupMessage(chat, message, trigger)) notifications += message
            })
        }
    }

    @Test fun perspectiveKeepsPrefixesOriginsAndOwnerAuthoritySeparateAndSkipsOwnMessages() {
        val chat = Uuid.random(); val exchange = Uuid.random()
        val segment = Conversation(assistantId = b.id, chatId = chat, messageNodes = emptyList())
            .appendMessage(UIMessage.assistant("own"))
        fun msg(sender: Uuid, text: String) = ChatMessage(PartnerChatMessage(Uuid.random(), chat, sender, text,
            Instant.now(), if (sender == OWNER_PARTICIPANT_ID) null else exchange), listOf(a.id))
        val messages = listOf(msg(a.id, "hello"), msg(b.id, "own"), msg(OWNER_PARTICIPANT_ID, "owner says"))
        val synced = synchronizePerspective(segment, messages, null, Settings(assistants = listOf(a, b)))
        assertEquals(listOf("own", "[小A] hello", "[主人] owner says"), synced.currentMessages.map { it.toText() })
        assertEquals(MessageOrigin.Partner(a.id, exchange, listOf(a.id)), synced.currentMessageNodes[1].origin)
        assertNull(synced.currentMessageNodes[2].origin)
        assertNotNull(synced.ownerTrigger())
        val partnerLast = synchronizePerspective(segment, listOf(messages[2], messages[0]), null, Settings(assistants = listOf(a, b)))
        assertNull(partnerLast.ownerTrigger())
        assertEquals(synced, synchronizePerspective(synced, messages, messages.last().message.id, Settings()))
        assertEquals(synced, synchronizePerspective(synced, messages, null, Settings()))
    }

    @Test fun nicknameAndPrivateContextAreUsed() {
        val chat = PartnerChat(Uuid.random(), PartnerChatKind.DIRECT, listOf(a.id, b.id), createdAt = Instant.now())
        val settings = Settings(assistants = listOf(a, b)).let { it.copy(displaySetting = it.displaySetting.copy(userNickname = "饭主")) }
        val message = ChatMessage(PartnerChatMessage(Uuid.random(), chat.id, OWNER_PARTICIPANT_ID, "hello", Instant.now()))
        val synced = synchronizePerspective(Conversation(assistantId = a.id, chatId = chat.id, messageNodes = emptyList()), listOf(message), null, settings)
        assertEquals("[饭主] hello", synced.currentMessages.single().toText())
        val context = perspectiveContext(chat, a.id, settings)
        assertTrue(context.contains("小B")); assertTrue(context.contains("[饭主]")); assertTrue(context.contains("只能回复文字"))
    }

    @Test fun unauthorizedToolNeedsApprovalAndExecutionPersistsNormalizedGrantAndDispatchesInBackground() = runTest {
        val f = Fixture(this)
        val args = buildJsonObject { put("to", b.id.toString()); put("text", "hello") }
        val initiating = caller()
        val tool = buildPartnerMessageTools(initiating, f.settingsStore, f.service).last()
        assertTrue(tool.needsApproval(args)); assertTrue(f.settings.value.partnerContactGrants.isEmpty())
        val result = Json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject
        assertEquals("pending", result.status())
        val messageId = Uuid.parse(result.getValue(PartnerMessageTool.RESULT_MESSAGE_ID).jsonPrimitive.content)
        assertEquals(setOf(messageId), f.service.observePendingReplies().first())
        assertEquals(listOf(PartnerPair.of(a.id, b.id)), f.settings.value.partnerContactGrants)
        assertFalse(tool.needsApproval(args))
        assertEquals(1, f.store.allMessages.size)
        val chat = f.store.chats.values.single()
        assertEquals(chat.id.toString(), result.getValue("chat_id").jsonPrimitive.content)
        assertEquals(b.id.toString(), result.getValue("partner_id").jsonPrimitive.content)
        runCurrent()
        assertEquals(2, f.store.allMessages.size)
        assertTrue(f.service.observePendingReplies().first().isEmpty())
        val member = f.store.member(chat.id, b.id)
        assertEquals(f.store.allMessages.last().message.id, member.syncedMessageId)
        assertEquals(chat.id, f.generated.single().chatId)
        assertNull(f.generated.single().ownerTrigger())
        assertEquals("[小A] hello", f.generated.single().currentMessages.single().toText())
        coVerify { f.runtime.wake(MessageOrigin.Event("partner_replied", "小B 回复了", b.id, chat.id), a.id,
            match { it.contains("reply") }, initiating.id) }
        f.service.revokeContact(b.id, a.id)
        assertTrue(tool.needsApproval(args))
    }

    @Test fun ownerThreadNonOwnerTurnAlwaysApprovesAndNeverAddsGrants() = runTest {
        val f = Fixture(this)
        val oldGrant = PartnerPair.of(a.id, b.id)
        f.settings.value = f.settings.value.copy(partnerContactGrants = listOf(oldGrant))
        val turn = caller().appendMessage(UIMessage.user("B replied"), origin = MessageOrigin.Event("partner", "reply"))
        val tool = buildPartnerMessageTools(turn, f.settingsStore, f.service).last()
        for (target in listOf(b.id, c.id)) {
            val args = buildJsonObject { put("to", target.toString()); put("text", "hello") }
            assertTrue(tool.needsApproval(args))
            assertEquals("pending", Json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject.status())
            runCurrent()
            assertEquals(listOf(oldGrant), f.settings.value.partnerContactGrants)
            assertTrue(tool.needsApproval(args))
        }
    }

    @Test fun partnerPerspectiveStillUsesAndCreatesLastingGrants() = runTest {
        val f = Fixture(this)
        val chat = f.store.direct(a.id, b.id)
        val turn = caller(MessageOrigin.Partner(b.id, Uuid.random(), listOf(b.id)), chat.id)
        val args = buildJsonObject { put("to", c.id.toString()); put("text", "hello") }
        val tool = buildPartnerMessageTools(turn, f.settingsStore, f.service).last()
        assertTrue(tool.needsApproval(args))
        tool.execute(args)
        assertEquals(listOf(PartnerPair.of(a.id, c.id)), f.settings.value.partnerContactGrants)
        assertFalse(tool.needsApproval(args))
    }

    @Test fun invalidSelfLoopAndDepthCallsRefuseWithoutApprovalOrCreatingChat() = runTest {
        val f = Fixture(this)
        val cases = listOf(caller() to "invalid", caller() to Uuid.random().toString(), caller() to a.id.toString(),
            caller(MessageOrigin.Partner(b.id, Uuid.random(), listOf(b.id))) to b.id.toString(),
            caller(MessageOrigin.Partner(b.id, Uuid.random(), listOf(b.id, c.id))) to Uuid.random().toString(),
            caller(MessageOrigin.Partner(b.id, Uuid.random(), listOf(b.id, a.id))) to c.id.toString())
        for ((caller, to) in cases) {
            assertFalse(f.service.needsApproval(caller, AgentAccess.forTurn(a, caller), to, emptySet()))
            assertEquals("refused", f.service.send(caller, AgentAccess.forTurn(a, caller), to, "hi").status())
        }
        assertTrue(f.store.chats.isEmpty()); assertTrue(f.settings.value.partnerContactGrants.isEmpty())
    }

    @Test fun ownerMentionBypassesOnlyThatContactsApprovalAndExecutionPersistsGrant() = runTest {
        val f = Fixture(this)
        f.settings.value = f.settings.value.withInterfaceMode(InterfaceMode.IM)
        val owner = caller().appendMessage(UIMessage.user("@小B帮我问问他今天怎么样"))
        val tool = buildPartnerMessageTools(owner, f.settingsStore, f.service).last()
        fun args(target: Uuid) = buildJsonObject { put("to", target.toString()); put("text", "今天怎么样？") }
        assertFalse(tool.needsApproval(args(b.id)))
        assertTrue(tool.needsApproval(args(c.id)))
        assertTrue(f.settings.value.partnerContactGrants.isEmpty())
        val result = Json.parseToJsonElement((tool.execute(args(b.id)).single() as UIMessagePart.Text).text).jsonObject
        assertEquals("pending", result.status())
        runCurrent()
        assertEquals(listOf(PartnerPair.of(a.id, b.id)), f.settings.value.partnerContactGrants)
        f.service.revokeContact(a.id, b.id)
        val later = buildPartnerMessageTools(owner.appendMessage(UIMessage.user("没有提到伙伴")), f.settingsStore, f.service).last()
        assertTrue(later.needsApproval(args(b.id)))
    }

    @Test fun historicalAndNonOwnerMentionsCannotBypassApproval() = runTest {
        val f = Fixture(this)
        f.settings.value = f.settings.value.withInterfaceMode(InterfaceMode.IM)
        val history = caller().appendMessage(UIMessage.user("@小B"))
        val args = buildJsonObject { put("to", b.id.toString()); put("text", "hello") }
        for (current in listOf(history.appendMessage(UIMessage.user("hello")),
            history.appendMessage(UIMessage.user("@小B"), origin = MessageOrigin.Event("test", "event")),
            history.appendMessage(UIMessage.user("@小B"), origin = MessageOrigin.Partner(c.id, Uuid.random())),
            history.copy(chatId = Uuid.random()))) {
            assertTrue(buildPartnerMessageTools(current, f.settingsStore, f.service).last().needsApproval(args))
        }
        f.settings.value = f.settings.value.withInterfaceMode(InterfaceMode.PROFESSIONAL)
        assertTrue(buildPartnerMessageTools(history, f.settingsStore, f.service).last().needsApproval(args))
    }

    @Test fun mentioningGroupMemberStillRefusesAndDoesNotGrant() = runTest {
        val f = Fixture(this)
        f.settings.value = f.settings.value.withInterfaceMode(InterfaceMode.IM)
        val group = f.service.createGroup(listOf(a.id, b.id), "group")
        val owner = caller(chatId = group).appendMessage(UIMessage.user("@小B"))
        val tool = buildPartnerMessageTools(owner, f.settingsStore, f.service).last()
        val args = buildJsonObject { put("to", b.id.toString()); put("text", "hello") }
        assertFalse(tool.needsApproval(args))
        val result = Json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject
        assertEquals("refused", result.status())
        assertTrue(f.settings.value.partnerContactGrants.isEmpty())
        assertTrue(f.store.allMessages.isEmpty())
    }

    @Test fun secondHopCarriesTheRootExchangeAndChain() = runTest {
        val f = Fixture(this)
        val exchange = Uuid.random()
        val fromB = Conversation(assistantId = b.id, chatId = Uuid.random(), messageNodes = emptyList())
            .appendMessage(UIMessage.user("from A"), origin = MessageOrigin.Partner(a.id, exchange, listOf(a.id)))
        assertEquals("replied", f.service.send(fromB, AgentAccess.forTurn(b, fromB), c.id.toString(), "hello C").status())
        val user = f.generated.single().currentMessageNodes.single()
        assertEquals(MessageOrigin.Partner(b.id, exchange, listOf(a.id, b.id)), user.origin)
        assertEquals(exchange, f.store.allMessages.last().message.exchangeId)
    }

    @Test fun imSendReturnsPendingImmediatelyThenWritesReplyAndWakesImInitiator() = runTest {
        val f = Fixture(this, 100)
        val gate = CompletableDeferred<String>()
        coEvery { f.runtime.generate(any()) } coAnswers { gate.await() }
        val initiating = caller()
        val result = f.service.send(initiating, AgentAccess.forTurn(a, initiating), b.id.toString(), "hello")
        assertEquals("pending", result.status())
        val messageId = Uuid.parse(result.getValue(PartnerMessageTool.RESULT_MESSAGE_ID).jsonPrimitive.content)
        val chatId = f.store.chats.values.single().id
        assertEquals(setOf(messageId), f.service.observePendingReplies().first())
        runCurrent()
        assertEquals(setOf(b.id), f.service.observeTyping(chatId).first())
        assertEquals(1, f.store.allMessages.size)
        coVerify(exactly = 0) { f.runtime.wake(any(), any(), any(), any()) }
        gate.complete("late reply"); runCurrent()
        assertEquals("late reply", f.store.allMessages.last().message.text)
        assertTrue(f.service.observeTyping(chatId).first().isEmpty())
        assertTrue(f.service.observePendingReplies().first().isEmpty())
        coVerify { f.runtime.wake(MessageOrigin.Event("partner_replied", "小B 回复了", b.id, chatId), a.id,
            match { it.contains("late reply") }, initiating.id) }
    }

    @Test fun secondHopTimeoutDoesNotWakeInitiator() = runTest {
        val f = Fixture(this, 100)
        val gate = CompletableDeferred<String>()
        coEvery { f.runtime.generate(any()) } coAnswers { gate.await() }
        val initiating = caller(MessageOrigin.Partner(c.id, Uuid.random(), listOf(c.id)), Uuid.random())
        val send = async { f.service.send(initiating, AgentAccess.forTurn(a, initiating), b.id.toString(), "hello") }
        advanceTimeBy(100); runCurrent(); assertEquals("pending", send.await().status())
        gate.complete("late"); runCurrent()
        assertEquals(2, f.store.allMessages.size)
        coVerify(exactly = 0) { f.runtime.wake(any(), any(), any(), any()) }
    }

    @Test fun exchangeBudgetRefusesFurtherMessages() = runTest {
        val f = Fixture(this)
        val exchange = Uuid.random()
        val initiating = caller(MessageOrigin.Partner(c.id, exchange, listOf(c.id)), Uuid.random())
        repeat(3) { assertEquals("replied", f.service.send(initiating, AgentAccess.forTurn(a, initiating), b.id.toString(), "hi").status()) }
        assertEquals("refused", f.service.send(initiating, AgentAccess.forTurn(a, initiating), b.id.toString(), "seventh").status())
        assertEquals(6, f.store.allMessages.size)
    }

    @Test fun ownerSendReturnsAfterStorageAndMentionsSpeakInOrder() = runTest {
        val f = Fixture(this)
        val chat = f.store.direct(a.id, b.id)
        val gate = CompletableDeferred<String>()
        coEvery { f.runtime.generate(any()) } coAnswers { val segment = firstArg<Conversation>(); f.generated += segment; gate.await() }
        f.service.sendFromOwner(chat.id, "hello", listOf(b.id, a.id))
        assertEquals(OWNER_PARTICIPANT_ID, f.store.allMessages.single().message.senderId)
        assertTrue(f.generated.isEmpty())
        runCurrent(); assertEquals(listOf(b.id), f.generated.map { it.assistantId })
        assertNotNull(f.generated.first().ownerTrigger())
        gate.complete("answer"); runCurrent()
        assertEquals(listOf(b.id, a.id), f.generated.map { it.assistantId })
        assertEquals(3, f.store.allMessages.size)
        f.generated.clear()
        f.service.sendFromOwner(chat.id, "no mentions")
        runCurrent(); assertEquals(a.id, f.generated.single().assistantId)
    }


    @Test fun contactsExposeOnlyTagNamesAndOmitTheFieldWithoutTags() = runTest {
        val f = Fixture(this)
        val tag = Tag(Uuid.random(), "研究伙伴")
        f.settings.value = f.settings.value.copy(
            assistants = listOf(a, b.copy(tags = listOf(tag.id), systemPrompt = "private-prompt",
                learnedPreferences = "private-preferences"), c),
            assistantTags = listOf(tag),
        )
        val text = (buildPartnerMessageTools(caller(), f.settingsStore, f.service).first()
            .execute(buildJsonObject {}).single() as UIMessagePart.Text).text
        val contacts = Json.parseToJsonElement(text).jsonObject.getValue("contacts").jsonArray
        assertEquals(listOf("研究伙伴"), contacts.first().jsonObject.getValue("tags").jsonArray.map { it.jsonPrimitive.content })
        assertFalse(contacts.last().jsonObject.containsKey("tags"))
        assertFalse(text.contains("private-"))
        assertFalse(text.contains("description"))
    }

    @Test fun cursorDoesNotSkipMessageArrivingDuringGeneration() = runTest {
        val f = Fixture(this)
        val gate = CompletableDeferred<String>()
        coEvery { f.runtime.generate(any()) } coAnswers { gate.await() }
        val result = f.service.send(caller(), AgentAccess.forTurn(a, caller()), b.id.toString(), "hello")
        assertEquals("pending", result.status())
        runCurrent()
        val chat = f.store.chats.values.single(); val inputId = f.store.allMessages.single().message.id
        val later = ChatMessage(PartnerChatMessage(Uuid.random(), chat.id, OWNER_PARTICIPANT_ID, "later", Instant.now()))
        f.store.append(later)
        gate.complete("reply"); runCurrent()
        assertEquals(inputId, f.store.member(chat.id, b.id).syncedMessageId)
        val segment = f.segments.getValue(f.store.member(chat.id, b.id).segmentId!!)
        assertEquals("[主人] later", synchronizePerspective(segment, f.store.messages(chat.id), inputId, f.settings.value).currentMessages.last().toText())
    }

    @Test fun ownerContactIsOnlyAvailableInPerspectivesAndDoesNotGenerate() = runTest {
        val f = Fixture(this)
        assertEquals("refused", f.service.send(caller(), AgentAccess.forTurn(a, caller()), "owner", "note").status())
        val chat = f.store.direct(a.id, b.id)
        assertEquals("delivered", f.service.send(caller(chatId = chat.id), AgentAccess.forTurn(a, caller(chatId = chat.id)), "owner", "note").status())
        coVerify(exactly = 1) { f.runtime.ownerNote(a.id, MessageOrigin.Event("partner_note", "来自和 小B 的私聊", b.id, chat.id), "note") }
        coVerify(exactly = 0) { f.runtime.generate(any()) }
        val contactsTool = buildPartnerMessageTools(caller(chatId = chat.id), f.settingsStore, f.service).first()
        val contacts = Json.parseToJsonElement((contactsTool.execute(buildJsonObject {}).single() as UIMessagePart.Text).text)
            .jsonObject.getValue("contacts").jsonArray
        assertEquals("owner", contacts.first().jsonObject.getValue("id").jsonPrimitive.content)
        assertFalse(contacts.any { it.jsonObject.getValue("id").jsonPrimitive.content == a.id.toString() })
    }

    @Test fun summariesContactsCleanupAndRetainChatsIncludePartnerChats() = runTest {
        val f = Fixture(this)
        f.service.send(caller(), AgentAccess.forTurn(a, caller()), b.id.toString(), "hello")
        runCurrent()
        val chat = f.store.chats.values.single()
        f.settings.value = f.settings.value.copy(chatOrganization = ChatOrganization(legacyPinsMigrated = true).pin(chat.id).pin(a.id).pin(b.id))
        assertEquals(listOf(b.id), f.service.observeContacts(a.id).first())
        assertEquals("reply", f.service.observeSummaries().first().single().last?.text)
        assertEquals(f.settings.value.chatOrganization, f.settings.value.withMigratedChatOrganization(emptySet(), setOf(chat.id)).chatOrganization)
        f.service.removeAssistant(a.id)
        assertTrue(f.store.chats.isEmpty()); assertTrue(f.store.members.isEmpty()); assertTrue(f.store.allMessages.isEmpty())
        assertTrue(f.settings.value.partnerContactGrants.isEmpty())
        assertEquals(listOf(b.id), f.settings.value.chatOrganization.pinned)
        coVerify(exactly = 2) { f.runtime.stop(any()) }
    }

    @Test fun deletingPartnerCancelsAnOwnerTurnWaitingForApproval() = runTest {
        val f = Fixture(this)
        val chat = f.store.direct(a.id, b.id)
        coEvery { f.runtime.generate(any()) } coAnswers { awaitCancellation() }
        f.service.sendFromOwner(chat.id, "hello", listOf(b.id))
        runCurrent()
        assertEquals(setOf(b.id), f.service.observeTyping(chat.id).first())
        f.service.removeAssistant(a.id)
        assertTrue(f.store.chats.isEmpty())
        assertTrue(f.service.observeTyping(chat.id).first().isEmpty())
    }

    @Test fun imSendDoesNotWaitOnSendersBusyPerspectiveAndMirrorsItAtNextSync() = runTest {
        val f = Fixture(this)
        val chat = f.store.direct(a.id, b.id)
        val gate = CompletableDeferred<String>()
        var busy = true
        coEvery { f.runtime.generate(any()) } coAnswers {
            val segment = firstArg<Conversation>(); f.generated += segment
            val text = if (segment.assistantId == a.id && busy) gate.await() else "reply"
            f.segments[segment.id] = segment.appendMessage(UIMessage.assistant(text))
            text
        }
        f.service.sendFromOwner(chat.id, "owner", listOf(a.id)); runCurrent()
        val send = async { f.service.send(caller(), AgentAccess.forTurn(a, caller()), b.id.toString(), "parallel IM send") }
        runCurrent()
        assertTrue(send.isCompleted); assertEquals("pending", send.await().status())
        busy = false; gate.complete("reply"); runCurrent()
        f.service.sendFromOwner(chat.id, "next", listOf(a.id)); runCurrent()
        val newest = f.generated.last()
        assertEquals(1, newest.currentMessages.count { it.role == MessageRole.ASSISTANT && it.toText() == "parallel IM send" })
    }
    @Test fun groupValidationTitleHostManagementDeletionAndPartnerCascade() = runTest {
        val f = Fixture(this)
        for (ids in listOf(emptyList(), listOf(a.id), listOf(a.id, a.id), listOf(a.id, Uuid.random()),
            List(7) { Uuid.random() })) {
            try { f.service.createGroup(ids, ""); fail("Invalid group accepted") } catch (_: IllegalArgumentException) {}
        }
        val id = f.service.createGroup(listOf(a.id, b.id, c.id), "  ")
        assertEquals("", f.store.chat(id)?.title)
        assertEquals(a.id, f.store.chat(id)?.hostId)
        try { f.service.setMembers(id, listOf(a.id, a.id)); fail() } catch (_: IllegalArgumentException) {}
        assertEquals(listOf(a.id,b.id,c.id), f.store.chat(id)?.memberIds)
        f.service.renameGroup(id, "x".repeat(40)); assertEquals(24, f.store.chat(id)?.title?.length)
        f.service.renameGroup(id, "  \n\t "); assertEquals("", f.store.chat(id)?.title)
        try { f.service.setHost(id, Uuid.random()); fail() } catch (_: IllegalArgumentException) {}
        f.service.setHost(id, c.id)
        f.service.setMembers(id, listOf(a.id, b.id)); assertEquals(a.id, f.store.chat(id)?.hostId)
        f.service.setMembers(id, listOf(a.id, b.id, c.id))
        f.service.removeAssistant(a.id)
        assertEquals(listOf(b.id, c.id), f.store.chat(id)?.memberIds); assertEquals(b.id, f.store.chat(id)?.hostId)
        f.settings.value = f.settings.value.copy(chatOrganization = ChatOrganization().pin(id))
        f.service.removeAssistant(b.id)
        assertNull(f.store.chat(id)); assertTrue(f.settings.value.chatOrganization.pinned.isEmpty())
        val other = f.service.createGroup(listOf(a.id, c.id), "delete")
        f.service.sendFromOwner(other, "hi"); runCurrent()
        f.settings.value = f.settings.value.copy(chatOrganization = ChatOrganization().pin(other).createGroup("folder", other))
        f.service.deleteGroup(other)
        assertTrue(f.settings.value.chatOrganization.pinned.isEmpty())
        assertTrue(f.settings.value.chatOrganization.groups.single().chatIds.isEmpty())
        assertTrue(f.store.chats.isEmpty()); assertTrue(f.store.allMessages.isEmpty())
        coVerify { f.runtime.stop(any()) }
    }

    @Test fun groupHostAndMentionsStartInParallelWithCorrectReplyReferences() = runTest {
        val f = Fixture(this)
        val id = f.service.createGroup(listOf(a.id, b.id, c.id), "team")
        f.service.sendFromOwner(id, "host please"); runCurrent()
        assertEquals(listOf(a.id), f.generated.map { it.assistantId })
        assertEquals(f.store.allMessages.first().message.id, f.store.allMessages.last().message.replyTo)
        f.generated.clear()
        val gates = mapOf(a.id to CompletableDeferred<String>(), b.id to CompletableDeferred<String>())
        coEvery { f.runtime.generate(any()) } coAnswers {
            val segment = firstArg<Conversation>(); f.generated += segment
            gates.getValue(segment.assistantId).await()
        }
        f.service.sendFromOwner(id, "both", listOf(a.id, b.id)); runCurrent()
        assertEquals(setOf(a.id, b.id), f.generated.map { it.assistantId }.toSet())
        val owner = f.store.allMessages.last().message
        assertEquals(listOf(a.id, b.id), owner.mentions)
        gates.getValue(b.id).complete("B first"); runCurrent()
        assertEquals(b.id, f.store.allMessages.last().message.senderId)
        gates.getValue(a.id).complete("A second"); runCurrent()
        assertTrue(f.store.allMessages.takeLast(2).all { it.message.replyTo == owner.id })
    }

    @Test fun groupReplyMentionsQueueBusyMemberAndIgnoreSelfAndNotifyOwner() = runTest {
        val f = Fixture(this)
        val id = f.service.createGroup(listOf(a.id, b.id, c.id), "team")
        val gate = CompletableDeferred<String>()
        coEvery { f.runtime.generate(any()) } coAnswers {
            val segment = firstArg<Conversation>(); f.generated += segment
            if (segment.assistantId == b.id && f.generated.count { it.assistantId == b.id } == 1) gate.await()
            else if (segment.assistantId == a.id) "@小A @小B help" else "@主人 done"
        }
        f.service.sendFromOwner(id, "parallel", listOf(a.id, b.id)); runCurrent()
        assertEquals(1, f.generated.count { it.assistantId == b.id })
        assertEquals(listOf(b.id), f.store.allMessages.last().message.mentions)
        val call = f.store.allMessages.last().message
        gate.complete("done"); runCurrent()
        assertEquals(2, f.generated.count { it.assistantId == b.id })
        assertEquals(call.id, f.store.allMessages.last().message.replyTo)
        assertTrue(f.generated.last().currentMessages.any { it.toText().contains("help") })
        assertEquals(listOf(OWNER_PARTICIPANT_ID), f.store.allMessages.last().message.mentions)
        assertEquals(3, f.notifications.size)
    }

    @Test fun groupRoundLimitsEightMessagesAndTwoTurnsPerMemberAndResetForNextOwnerMessage() = runTest {
        val f = Fixture(this)
        val d = Assistant(name = "小D"); val e = Assistant(name = "小E"); val g = Assistant(name = "小F")
        f.settings.value = f.settings.value.copy(assistants = listOf(a,b,c,d,e,g))
        val ids = listOf(a,b,c,d,e,g).map { it.id }
        val id = f.service.createGroup(ids, "limits")
        coEvery { f.runtime.generate(any()) } coAnswers {
            val segment = firstArg<Conversation>(); f.generated += segment
            "@小A @小B @小C @小D @小E @小F"
        }
        f.service.sendFromOwner(id, "go", ids); runCurrent()
        assertEquals(8, f.generated.size)
        assertTrue(f.generated.groupingBy { it.assistantId }.eachCount().values.all { it <= 2 })
        f.service.sendFromOwner(id, "again", ids); runCurrent()
        assertEquals(16, f.generated.size)
        val pair = f.service.createGroup(listOf(a.id, b.id), "pair")
        f.generated.clear(); f.service.sendFromOwner(pair, "ping"); runCurrent()
        assertEquals(4, f.generated.size)
        assertEquals(mapOf(a.id to 2, b.id to 2), f.generated.groupingBy { it.assistantId }.eachCount())
    }

    @Test fun mentionParserPrefersLongNamesRecognizesNicknameAndGroupContextExplainsRules() {
        val longer = b.copy(name = "小AB")
        val settings = Settings(assistants = listOf(a.copy(name = "小A"), longer, c)).let {
            it.copy(displaySetting = it.displaySetting.copy(userNickname = "饭主"))
        }
        val chat = PartnerChat(Uuid.random(), PartnerChatKind.GROUP, listOf(a.id,b.id,c.id), "group", Instant.now(), a.id)
        assertEquals(listOf(b.id, OWNER_PARTICIPANT_ID, c.id), parseGroupMentions("@小AB @小A @饭主 @主人 @小C", chat, a.id, settings))
        val context = perspectiveContext(chat, a.id, settings)
        listOf("group", "小AB", "公开标签", "主持是 小A", "不要 @ 自己", "同群成员不能用 send_message 联系", "in_this_group=true", "群外伙伴").forEach { assertTrue(context.contains(it)) }
        assertFalse(context.contains("A introduction"))
    }

    @Test fun newMembersSkipHistoryUnreadUsesReadAtAndDirectIsAlwaysZero() = runTest {
        val f = Fixture(this)
        val id = f.service.createGroup(listOf(a.id,b.id), "group")
        f.service.sendFromOwner(id, "history"); runCurrent()
        val old = f.store.allMessages.last().message
        f.service.setMembers(id, listOf(a.id,b.id,c.id))
        f.service.sendFromOwner(id, "new", listOf(c.id)); runCurrent()
        assertEquals(listOf("[主人] new"), f.generated.last().currentMessages.map { it.toText() })
        assertEquals(2, f.service.observeSummaries().first().single().unread)
        f.prefs.value = me.ayuilos.miffan.data.thread.ThreadListPrefs(readAt = mapOf(id.toString() to old.createdAt.toEpochMilli()))
        val expected = f.store.allMessages.count { it.message.senderId != OWNER_PARTICIPANT_ID && it.message.createdAt.toEpochMilli() > old.createdAt.toEpochMilli() }
        assertEquals(expected, f.service.observeSummaries().first().single().unread)
        val direct = f.store.direct(a.id, b.id)
        f.service.sendFromOwner(direct.id, "direct"); runCurrent()
        assertEquals(0, f.service.observeSummaries().first().first { it.chat.id == direct.id }.unread)
    }

    @Test fun removedMemberWaitingForApprovalStopsAndCannotWriteBack() = runTest {
        val f = Fixture(this)
        val id = f.service.createGroup(listOf(a.id,b.id,c.id), "remove")
        coEvery { f.runtime.generate(any()) } coAnswers { awaitCancellation() }
        f.service.sendFromOwner(id, "hello", listOf(b.id)); runCurrent()
        f.service.setMembers(id, listOf(a.id,c.id)); runCurrent()
        assertTrue(f.service.observeTyping(id).first().isEmpty())
        assertEquals(1, f.store.allMessages.size)
        coVerify { f.runtime.stop(any()) }
    }

    @Test fun approvalsObserveAllMemberPerspectivesInOrderAndAnswerLoadsCorrectSegment() = runTest {
        val f = Fixture(this)
        val id = f.store.direct(a.id, b.id).id
        f.service.sendFromOwner(id, "hello", listOf(a.id,b.id)); runCurrent()
        fun pending(call: String) = UIMessagePart.Tool(call, "send_message", "{}", approvalState = me.rerere.ai.ui.ToolApprovalState.Pending)
        val sa = f.store.member(id, a.id).segmentId!!; val sb = f.store.member(id,b.id).segmentId!!
        val first = f.segments.getValue(sa).appendMessage(UIMessage.assistant("first").copy(parts = listOf(pending("a"))))
        val second = f.segments.getValue(sb).appendMessage(UIMessage.assistant("second").copy(parts = listOf(pending("b"))))
        f.segments[sa] = first; f.segments[sb] = second
        val approvals = f.service.observeApprovals(id).first()
        assertEquals(listOf("a", "b"), approvals.map { it.tool.toolCallId })
        f.service.answerApproval(id, b.id, "b", false)
        coVerify { f.runtime.answerApproval(second, "b", false, null) }
        f.segmentFlows.getValue(sb).value = second.copy(messageNodes = emptyList())
        assertEquals(listOf("a"), f.service.observeApprovals(id).first().map { it.tool.toolCallId })
    }

    @Test fun approvalMembersListEveryWaitingMemberPerChatAndDropAnsweredOnes() = runTest {
        val f = Fixture(this)
        val direct = f.store.direct(a.id, b.id).id
        val group = f.service.createGroup(listOf(a.id, b.id, c.id), "group")
        f.service.sendFromOwner(direct, "hello", listOf(a.id)); runCurrent()
        f.service.sendFromOwner(group, "hi all", listOf(b.id, c.id)); runCurrent()
        fun pending(call: String) = UIMessagePart.Tool(call, "send_message", "{}", approvalState = me.rerere.ai.ui.ToolApprovalState.Pending)
        val sa = f.store.member(direct, a.id).segmentId!!
        val sb = f.store.member(group, b.id).segmentId!!
        val sc = f.store.member(group, c.id).segmentId!!
        f.segments[sa] = f.segments.getValue(sa).appendMessage(UIMessage.assistant("x").copy(parts = listOf(pending("1"))))
        f.segments[sb] = f.segments.getValue(sb).appendMessage(UIMessage.assistant("y").copy(parts = listOf(pending("2"))))
        f.segments[sc] = f.segments.getValue(sc).appendMessage(UIMessage.assistant("z").copy(parts = listOf(pending("3"))))
        assertEquals(mapOf(direct to setOf(a.id), group to setOf(b.id, c.id)), f.service.observeApprovalMembers().first())
        // The same answer every consumer of the per-chat flow sees.
        assertEquals(setOf(b.id, c.id), f.service.observeApprovals(group).first().mapTo(HashSet()) { it.memberId })
        f.segmentFlows.getValue(sb).value = f.segments.getValue(sb).copy(messageNodes = emptyList())
        assertEquals(mapOf(direct to setOf(a.id), group to setOf(c.id)), f.service.observeApprovalMembers().first())
    }

    @Test fun summariesTakeTheNewestMessageAndGroupUnreadOfEachChatSeparately() = runTest {
        val f = Fixture(this)
        val g1 = f.service.createGroup(listOf(a.id, b.id), "one")
        val g2 = f.service.createGroup(listOf(a.id, c.id), "two")
        val direct = f.store.direct(b.id, c.id).id
        f.service.sendFromOwner(g1, "to one", listOf(a.id)); runCurrent()
        f.service.sendFromOwner(g2, "to two", listOf(c.id)); runCurrent()
        f.service.sendFromOwner(g2, "again", listOf(c.id)); runCurrent()
        val byId = f.service.observeSummaries().first().associateBy { it.chat.id }
        val newest = { id: Uuid -> f.store.allMessages.last { it.message.chatId == id }.message }
        assertEquals(newest(g1), byId.getValue(g1).last)
        assertEquals(newest(g2), byId.getValue(g2).last)
        assertEquals(null, byId.getValue(direct).last)
        assertEquals(f.store.allMessages.count { it.message.chatId == g1 && it.message.senderId != OWNER_PARTICIPANT_ID }, byId.getValue(g1).unread)
        assertEquals(f.store.allMessages.count { it.message.chatId == g2 && it.message.senderId != OWNER_PARTICIPANT_ID }, byId.getValue(g2).unread)
        assertEquals(0, byId.getValue(direct).unread)
        // Reading one group leaves the other's count alone.
        f.prefs.value = me.ayuilos.miffan.data.thread.ThreadListPrefs(readAt = mapOf(g1.toString() to Long.MAX_VALUE))
        val after = f.service.observeSummaries().first().associateBy { it.chat.id }
        assertEquals(0, after.getValue(g1).unread)
        assertEquals(byId.getValue(g2).unread, after.getValue(g2).unread)
    }

    @Test fun answeringPerspectiveApprovalLetsItsWaitingTurnWriteTheFinalReply() = runTest {
        val f = Fixture(this)
        val id = f.service.createGroup(listOf(a.id,b.id), "approval")
        val gate = CompletableDeferred<String>()
        coEvery { f.runtime.generate(any()) } coAnswers {
            val segment = firstArg<Conversation>()
            val pending = UIMessagePart.Tool("contact", "send_message", "{}", approvalState = me.rerere.ai.ui.ToolApprovalState.Pending)
            val saved = segment.appendMessage(UIMessage.assistant("").copy(parts = listOf(pending)))
            f.segments[segment.id] = saved
            f.segmentFlows.getOrPut(segment.id) { MutableStateFlow(saved) }.value = saved
            gate.await()
        }
        coEvery { f.runtime.answerApproval(any(), any(), any(), any()) } coAnswers { check(gate.complete("continued")) }
        f.service.sendFromOwner(id, "contact please"); runCurrent()
        assertEquals(listOf("contact"), f.service.observeApprovals(id).first().map { it.tool.toolCallId })
        assertEquals(1, f.store.allMessages.size)
        f.service.answerApproval(id, a.id, "contact", true); runCurrent()
        assertEquals("continued", f.store.allMessages.last().message.text)
        assertTrue(f.service.observeTyping(id).first().isEmpty())
    }

    @Test fun groupPrivateContactStartsAnIndependentExchangeWithoutGroupRoutingBudget() = runTest {
        val f = Fixture(this)
        val id = f.service.createGroup(listOf(a.id,b.id), "group")
        val exchange = Uuid.random()
        repeat(8) { f.store.append(ChatMessage(PartnerChatMessage(Uuid.random(), id, b.id, "group reply", Instant.now(), exchange))) }
        val perspective = caller(MessageOrigin.Partner(b.id, exchange, emptyList()), id)
        assertEquals("replied", f.service.send(perspective, AgentAccess.forTurn(a, perspective), c.id.toString(), "private").status())
        assertNotEquals(exchange, f.store.allMessages.last().message.exchangeId)
    }

    @Test fun groupContactsMarkMembersAndRefuseTheirPrivateMessagesWithoutApprovalOrGrants() = runTest {
        val f = Fixture(this)
        val id = f.service.createGroup(listOf(a.id,b.id), "group")
        val perspective = caller(chatId = id)
        val tools = buildPartnerMessageTools(perspective, f.settingsStore, f.service)
        val contacts = Json.parseToJsonElement((tools.first().execute(buildJsonObject {}).single() as UIMessagePart.Text).text)
            .jsonObject.getValue("contacts").jsonArray
        val byId = contacts.associate { it.jsonObject.getValue("id").jsonPrimitive.content to it.jsonObject }
        assertTrue(byId.getValue(b.id.toString()).getValue("in_this_group").jsonPrimitive.boolean)
        assertFalse(byId.getValue(c.id.toString()).getValue("in_this_group").jsonPrimitive.boolean)
        assertFalse(byId.containsKey(a.id.toString()))
        fun args(target: Uuid) = buildJsonObject { put("to", target.toString()); put("text", "hello") }
        assertFalse(tools.last().needsApproval(args(b.id)))
        assertTrue(tools.last().needsApproval(args(c.id)))
        val result = Json.parseToJsonElement((tools.last().execute(args(b.id)).single() as UIMessagePart.Text).text).jsonObject
        assertEquals("refused", result.status())
        assertEquals("对方就在这个群里，请在群里用 @名字。", result.getValue("reason").jsonPrimitive.content)
        assertEquals("refused", f.service.send(perspective, AgentAccess.forTurn(a, perspective), b.id.toString(), "direct execution").status())
        assertTrue(f.settings.value.partnerContactGrants.isEmpty())
        assertEquals(listOf(id), f.store.chats.keys.toList())
        assertTrue(f.store.allMessages.isEmpty()); assertTrue(f.generated.isEmpty())
        f.settings.value = f.settings.value.copy(partnerContactGrants = listOf(PartnerPair.of(a.id,b.id)))
        assertEquals("refused", f.service.send(perspective, AgentAccess.forTurn(a, perspective), b.id.toString(), "already authorized").status())
        val outside = Json.parseToJsonElement((tools.last().execute(args(c.id)).single() as UIMessagePart.Text).text).jsonObject
        assertEquals("replied", outside.status())
        assertTrue(PartnerPair.of(a.id,c.id) in f.settings.value.partnerContactGrants)
    }

    @Test fun groupMembershipChangesCannotTurnSkippedApprovalsIntoPrivateContactGrants() = runTest {
        val f = Fixture(this)
        val id = f.service.createGroup(listOf(a.id,b.id), "group")
        val perspective = caller(chatId = id)
        val tool = buildPartnerMessageTools(perspective, f.settingsStore, f.service).last()
        val args = buildJsonObject { put("to", b.id.toString()); put("text", "hello") }
        assertFalse(tool.needsApproval(args))
        f.service.setMembers(id, listOf(a.id,c.id))
        val result = Json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject
        assertEquals("refused", result.status())
        assertTrue(f.settings.value.partnerContactGrants.isEmpty())
        val fresh = buildPartnerMessageTools(perspective, f.settingsStore, f.service).last()
        assertTrue(fresh.needsApproval(args))
        assertFalse(fresh.needsApproval(buildJsonObject { put("to", c.id.toString()); put("text", "hi") }))
        assertEquals("refused", f.service.send(perspective, AgentAccess.forTurn(a, perspective), c.id.toString(), "new group member").status())
    }

    @Test fun directContactsRemainAvailableAndAreNotMarkedAsInThisGroup() = runTest {
        val f = Fixture(this)
        val id = f.store.direct(a.id,b.id).id
        val tools = buildPartnerMessageTools(caller(chatId = id), f.settingsStore, f.service)
        val contacts = Json.parseToJsonElement((tools.first().execute(buildJsonObject {}).single() as UIMessagePart.Text).text)
            .jsonObject.getValue("contacts").jsonArray
        assertTrue(contacts.filter { it.jsonObject.getValue("id").jsonPrimitive.content != "owner" }
            .all { !it.jsonObject.getValue("in_this_group").jsonPrimitive.boolean })
        val args = buildJsonObject { put("to", b.id.toString()); put("text", "hello") }
        assertTrue(tools.last().needsApproval(args))
        assertEquals("replied", Json.parseToJsonElement((tools.last().execute(args).single() as UIMessagePart.Text).text).jsonObject.status())
    }

    @Test fun blankGroupTitlesStayEmptyAndDisplayNamesFollowCurrentMembersAndNames() = runTest {
        val f = Fixture(this)
        val id = f.service.createGroup(listOf(a.id,b.id), " \n\t ")
        fun title() = partnerChatTitle(f.store.chats.getValue(id), f.settings.value)
        assertEquals("", f.store.chat(id)?.title)
        assertEquals("小A · 小B", title())
        f.service.setMembers(id, listOf(a.id,c.id))
        assertEquals("", f.store.chat(id)?.title)
        assertEquals("小A · 小C", title())
        f.settings.value = f.settings.value.copy(assistants = listOf(a, b, c.copy(name = "小C新名")))
        assertEquals("小A · 小C新名", title())
        assertTrue(perspectiveContext(f.store.chats.getValue(id), a.id, f.settings.value).contains("这是群“${title()}”"))
        f.service.renameGroup(id, "  Custom  ")
        assertEquals("Custom", f.store.chat(id)?.title); assertEquals("Custom", title())
        f.service.renameGroup(id, " \t ")
        assertEquals("", f.store.chat(id)?.title); assertEquals("小A · 小C新名", title())
    }

    @Test fun approvalRuntimeRestoresThePerspectiveBeforeUsingTheExistingCardApprovalPath() = runTest {
        val chat = mockk<me.ayuilos.miffan.service.ChatService>()
        val segment = caller(chatId = Uuid.random())
        coEvery { chat.openThreadSegment(segment.id, segment.assistantId) } just Runs
        every { chat.handleToolApproval(segment.id, any(), true, any(), any(), any()) } just Runs
        val runtime = ChatServicePartnerRuntime(mockk(), mockk(), { chat }, { mockk() })
        runtime.answerApproval(segment, "tool", true)
        coVerifyOrder {
            chat.openThreadSegment(segment.id, segment.assistantId)
            chat.handleToolApproval(segment.id, "tool", true, "", null, me.rerere.ai.ui.ToolDecisionVia.CARD)
        }
        val answerJson = """{"answers":{"q":"yes"}}"""
        runtime.answerApproval(segment, "ask", true, answerJson)
        coVerifyOrder {
            chat.openThreadSegment(segment.id, segment.assistantId)
            chat.handleToolApproval(segment.id, "ask", true, "", answerJson, me.rerere.ai.ui.ToolDecisionVia.CARD)
        }
    }

    @Test fun approvalIncludesSegmentIdAndForwardsInteractiveAnswer() = runTest {
        val f = Fixture(this)
        val id = f.store.direct(a.id, b.id).id
        f.service.sendFromOwner(id, "hello", listOf(b.id)); runCurrent()
        val sb = f.store.member(id, b.id).segmentId!!
        val pending = UIMessagePart.Tool("term", "workspace_terminal", "{}", approvalState = me.rerere.ai.ui.ToolApprovalState.Pending)
        val saved = f.segments.getValue(sb).appendMessage(UIMessage.assistant("").copy(parts = listOf(pending)))
        f.segments[sb] = saved
        val approval = f.service.observeApprovals(id).first().single()
        assertEquals(sb, approval.segmentId)
        val payload = """{"status":"completed","terminalRequestId":"req-1"}"""
        f.service.answerApproval(id, b.id, "term", approved = true, answer = payload)
        coVerify { f.runtime.answerApproval(saved, "term", true, payload) }
    }

    @Test fun observeActivityIgnoresPreviousReplyTracksToolsAndClearsOnFinish() = runTest {
        val f = Fixture(this)
        val chat = f.store.direct(a.id, b.id)
        // Turn 1 finishes so b's perspective segment already ends with an ASSISTANT message.
        f.service.sendFromOwner(chat.id, "first", listOf(b.id)); runCurrent()
        val sb = f.store.member(chat.id, b.id).segmentId!!
        val baseline = f.segments.getValue(sb)

        val gate = CompletableDeferred<String>()
        coEvery { f.runtime.generate(any()) } coAnswers { gate.await() }

        val emissions = mutableListOf<Map<Uuid, PartnerTurnActivity>>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            f.service.observeActivity(chat.id).collect { emissions += it }
        }
        try {
            f.service.sendFromOwner(chat.id, "second", listOf(b.id)); runCurrent()
            // While the live flow still shows the previous turn's reply, activity must report no parts yet.
            f.liveSegmentFlows.getValue(sb).value = baseline
            runCurrent()
            assertEquals(PartnerTurnActivity(connected = false, parts = emptyList()), emissions.last()[b.id])

            f.connectedFlows.getValue(sb).value = true
            val thinkingReply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Reasoning("step 1", finishedAt = null)))
            f.liveSegmentFlows.getValue(sb).value = baseline.appendMessage(thinkingReply)
            runCurrent()
            val afterReasoning = emissions.size
            // Additional reasoning/text text deltas collapse to the same normalized marker without re-emitting.
            f.liveSegmentFlows.getValue(sb).value = baseline.appendMessage(thinkingReply.copy(parts = listOf(UIMessagePart.Reasoning("step 1 more", finishedAt = null))))
            runCurrent()
            assertEquals(afterReasoning, emissions.size)

            val textReply = thinkingReply.copy(parts = listOf(UIMessagePart.Text("hi")))
            f.liveSegmentFlows.getValue(sb).value = baseline.appendMessage(textReply)
            runCurrent()
            val afterFirstText = emissions.size
            f.liveSegmentFlows.getValue(sb).value = baseline.appendMessage(textReply.copy(parts = listOf(UIMessagePart.Text("hi there"))))
            runCurrent()
            assertEquals(afterFirstText, emissions.size)

            val toolPart = UIMessagePart.Tool("call-1", "workspace_read_file", "{}")
            f.connectedFlows.getValue(sb).value = false
            f.liveSegmentFlows.getValue(sb).value = baseline.appendMessage(textReply.copy(parts = listOf(toolPart)))
            runCurrent()
            val toolActivity = emissions.last().getValue(b.id)
            assertFalse(toolActivity.connected)
            assertEquals(listOf(toolPart), toolActivity.parts)

            gate.complete("done"); runCurrent()
            assertTrue(emissions.last().isEmpty())
        } finally {
            collector.cancel()
        }
    }

    @Test fun groupNotificationDecisionAndNotificationRouteAreCorrect() {
        val chat = PartnerChat(Uuid.random(), PartnerChatKind.GROUP, listOf(a.id,b.id), "group", Instant.now(), a.id)
        val owner = PartnerChatMessage(Uuid.random(), chat.id, OWNER_PARTICIPANT_ID, "hello", Instant.now())
        val reply = PartnerChatMessage(Uuid.random(), chat.id, a.id, "reply", Instant.now(), replyTo = owner.id)
        assertTrue(shouldNotifyGroupMessage(chat, reply, owner))
        assertFalse(shouldNotifyGroupMessage(chat, reply, owner, foreground = true))
        assertFalse(shouldNotifyGroupMessage(chat, reply, owner, enabled = false))
        val indirect = reply.copy(replyTo = reply.id)
        assertFalse(shouldNotifyGroupMessage(chat, indirect, reply))
        assertTrue(shouldNotifyGroupMessage(chat, indirect.copy(mentions = listOf(OWNER_PARTICIPANT_ID)), reply))
        assertFalse(shouldNotifyGroupMessage(chat.copy(kind = PartnerChatKind.DIRECT), reply, owner))
        assertEquals(me.ayuilos.miffan.Screen.PartnerChat(chat.id.toString()), me.ayuilos.miffan.notificationDestination(chat.id.toString(), "segment"))
        assertEquals(me.ayuilos.miffan.Screen.Chat("segment"), me.ayuilos.miffan.notificationDestination(null, "segment"))
        assertEquals("小A · 小B", partnerChatTitle(chat.copy(kind = PartnerChatKind.DIRECT), Settings(assistants = listOf(a,b))))
    }

    @Test fun serviceCreatesDisplayNamedPerspectiveAndOwnerNoteForBlankPartner() = runTest {
        val f = Fixture(this)
        f.settings.value = f.settings.value.copy(assistants = listOf(a.copy(name = ""), b, c))
        assertEquals("pending", f.service.send(caller(), AgentAccess.forTurn(a, caller()), b.id.toString(), "hello").status())
        runCurrent()
        val perspective = f.generated.single()
        assertEquals("与 默认助手 的私聊", perspective.title)
        assertEquals("[默认助手] hello", perspective.currentMessages.single().toText())
        assertEquals("delivered", f.service.send(perspective, AgentAccess.forTurn(a, perspective), "owner", "note").status())
        coVerify { f.runtime.ownerNote(b.id, match { it.summary == "来自和 默认助手 的私聊" }, "note") }
    }

    @Test fun imSendReturnsPendingImmediatelyAndStillWakesAfterCallerTurnsMoveOn() = runTest {
        val f = Fixture(this)
        val gate = CompletableDeferred<String>()
        coEvery { f.runtime.generate(any()) } coAnswers { gate.await() }
        val initiating = caller()
        val callerJob = launch {
            val result = f.service.send(initiating, AgentAccess.forTurn(a, initiating), b.id.toString(), "do work")
            assertEquals("pending", result.status())
        }
        callerJob.join()
        // Caller turn has already finished (or been interrupted) while B is still working.
        callerJob.cancel()
        runCurrent()
        val chatId = f.store.chats.values.single().id
        coVerify(exactly = 0) { f.runtime.wake(any(), any(), any(), any()) }
        gate.complete("done in background"); runCurrent()
        coVerify(exactly = 1) {
            f.runtime.wake(
                MessageOrigin.Event("partner_replied", "小B 回复了", b.id, chatId),
                a.id,
                match { it.contains("done in background") },
                initiating.id,
            )
        }
    }

    @Test fun imSendReportsFailureOnceMarksFailedAndReleasesKeepAlive() = runTest {
        val f = Fixture(this)
        var callerReleases = 0
        val initiating = caller()
        coEvery { f.runtime.keepAlive(initiating.id) } returns { callerReleases++ }
        val failure = IllegalStateException("provider failed")
        coEvery { f.runtime.generate(any()) } throws failure
        val result = f.service.send(initiating, AgentAccess.forTurn(a, initiating), b.id.toString(), "hello")
        assertEquals("pending", result.status())
        val messageId = Uuid.parse(result.getValue(PartnerMessageTool.RESULT_MESSAGE_ID).jsonPrimitive.content)
        val exchangeId = f.store.allMessages.single().message.exchangeId!!
        assertEquals(2, f.store.exchangeUsage(exchangeId))
        runCurrent()
        coVerify(exactly = 1) { f.runtime.reportFailure(failure, initiating.id) }
        coVerify(exactly = 0) { f.runtime.wake(any(), any(), any(), any()) }
        assertTrue(f.service.observePendingReplies().first().isEmpty())
        assertEquals(setOf(messageId), f.service.observeFailedReplies().first())
        assertEquals(1, callerReleases)
        assertEquals(1, f.store.exchangeUsage(exchangeId))
    }

    @Test fun deletingChatCancelsBackgroundImSendCleanlyWithoutFailureOrLeaseLeak() = runTest {
        val f = Fixture(this)
        var callerReleases = 0
        val initiating = caller()
        coEvery { f.runtime.keepAlive(initiating.id) } returns { callerReleases++ }
        val result = f.service.send(initiating, AgentAccess.forTurn(a, initiating), b.id.toString(), "hello")
        assertEquals("pending", result.status())
        assertEquals(1, f.service.observePendingReplies().first().size)
        // Remove assistant before runCurrent() so the background job is cancelled at yield().
        f.service.removeAssistant(a.id)
        runCurrent()
        assertTrue(f.service.observePendingReplies().first().isEmpty())
        assertTrue(f.service.observeFailedReplies().first().isEmpty())
        coVerify(exactly = 0) { f.runtime.reportFailure(any(), any()) }
        coVerify(exactly = 0) { f.runtime.wake(any(), any(), any(), any()) }
        assertEquals(1, callerReleases)
    }

    @Test fun imSendDispatchesMultiplePartnersInParallelAndWakesEach() = runTest {
        val f = Fixture(this)
        val gateB = CompletableDeferred<String>()
        val gateC = CompletableDeferred<String>()
        coEvery { f.runtime.generate(any()) } coAnswers {
            when (firstArg<Conversation>().assistantId) {
                b.id -> gateB.await()
                c.id -> gateC.await()
                else -> error("unexpected partner")
            }
        }
        val initiating = caller()
        val access = AgentAccess.forTurn(a, initiating)
        val resB = f.service.send(initiating, access, b.id.toString(), "ask B")
        val resC = f.service.send(initiating, access, c.id.toString(), "ask C")
        assertEquals("pending", resB.status())
        assertEquals("pending", resC.status())
        val msgB = Uuid.parse(resB.getValue(PartnerMessageTool.RESULT_MESSAGE_ID).jsonPrimitive.content)
        val msgC = Uuid.parse(resC.getValue(PartnerMessageTool.RESULT_MESSAGE_ID).jsonPrimitive.content)
        assertEquals(setOf(msgB, msgC), f.service.observePendingReplies().first())
        runCurrent()
        val chatB = Uuid.parse(resB.getValue(PartnerMessageTool.RESULT_CHAT_ID).jsonPrimitive.content)
        val chatC = Uuid.parse(resC.getValue(PartnerMessageTool.RESULT_CHAT_ID).jsonPrimitive.content)
        assertEquals(setOf(b.id), f.service.observeTyping(chatB).first())
        assertEquals(setOf(c.id), f.service.observeTyping(chatC).first())

        gateC.complete("answer from C"); runCurrent()
        assertEquals(setOf(msgB), f.service.observePendingReplies().first())
        coVerify(exactly = 1) {
            f.runtime.wake(MessageOrigin.Event("partner_replied", "小C 回复了", c.id, chatC), a.id, match { it.contains("answer from C") }, initiating.id)
        }
        coVerify(exactly = 0) {
            f.runtime.wake(MessageOrigin.Event("partner_replied", "小B 回复了", b.id, chatB), any(), any(), any())
        }

        gateB.complete("answer from B"); runCurrent()
        assertTrue(f.service.observePendingReplies().first().isEmpty())
        coVerify(exactly = 1) {
            f.runtime.wake(MessageOrigin.Event("partner_replied", "小B 回复了", b.id, chatB), a.id, match { it.contains("answer from B") }, initiating.id)
        }
    }

    @Test fun wakeRuntimePassesUniqueMessageIdToDeliverAndAwait() = runTest {
        val chat = mockk<me.ayuilos.miffan.service.ChatService>()
        val thread = mockk<me.ayuilos.miffan.data.thread.ThreadService>()
        val deliveredId = slot<Uuid>()
        val awaitedId = slot<Uuid>()
        val segmentId = Uuid.random()
        val origin = MessageOrigin.Event("partner_replied", "小B 回复了", b.id, Uuid.random())
        coEvery { thread.deliverFrom(origin, a.id, any(), segmentId, capture(deliveredId)) } returns segmentId
        coEvery { chat.awaitDeliveredEvent(segmentId, capture(awaitedId)) } just Runs
        val runtime = ChatServicePartnerRuntime(mockk(), mockk(), { chat }, { thread })
        runtime.wake(origin, a.id, "B replied", segmentId)
        assertEquals(deliveredId.captured, awaitedId.captured)
    }

}

internal class FakePartnerStore : PartnerChatStore {
    val chats = linkedMapOf<Uuid, PartnerChat>()
    val members = mutableMapOf<Pair<Uuid, Uuid>, ChatMember>()
    val allMessages = mutableListOf<ChatMessage>()
    private val reserved = mutableMapOf<Uuid, Uuid>()
    private val snapshots = MutableStateFlow(0)
    private fun publish() { snapshots.value++ }
    override fun observeChats() = snapshots.map { chats.values.toList() }
    override fun observeMembers() = snapshots.map { members.values.toList() }
    override fun observeLastMessages() = snapshots.map {
        allMessages.groupBy { it.message.chatId }.mapValues { (_, messages) -> messages.last().message }
    }
    override suspend fun countMessagesAfter(chatId: Uuid, excludedSender: Uuid, after: Long) =
        allMessages.count { it.message.chatId == chatId && it.message.senderId != excludedSender && it.message.createdAt.toEpochMilli() > after }
    override fun observeMessages(chatId: Uuid) = snapshots.map { allMessages.filter { it.message.chatId == chatId } }
    override suspend fun chat(chatId: Uuid) = chats[chatId]
    override suspend fun direct(a: Uuid, b: Uuid): PartnerChat {
        chats.values.firstOrNull { it.memberIds.toSet() == setOf(a, b) }?.let { return it }
        val chat = PartnerChat(Uuid.random(), PartnerChatKind.DIRECT, listOf(a, b), createdAt = Instant.now())
        chats[chat.id] = chat
        chat.memberIds.forEach { members[chat.id to it] = ChatMember(chat.id, it) }
        publish(); return chat
    }
    override suspend fun member(chatId: Uuid, assistantId: Uuid) = members.getValue(chatId to assistantId)
    override suspend fun updateMember(member: ChatMember) { members[member.chatId to member.assistantId] = member; publish() }
    override suspend fun messages(chatId: Uuid) = allMessages.filter { it.message.chatId == chatId }
    override suspend fun append(message: ChatMessage, reserveReply: Boolean): Boolean {
        val m = message.message; val consumes = m.replyTo in reserved
        if (chats[m.chatId]?.kind != PartnerChatKind.GROUP && m.exchangeId != null && allMessages.count { it.message.exchangeId == m.exchangeId } +
            reserved.values.count { it == m.exchangeId } + (if (reserveReply) 2 else if (consumes) 0 else 1) > 6) return false
        allMessages.add(message)
        if (reserveReply) reserved[m.id] = m.exchangeId!!
        if (consumes) reserved.remove(m.replyTo)
        publish(); return true
    }
    override suspend fun exchangeUsage(exchangeId: Uuid) = allMessages.count { it.message.exchangeId == exchangeId } + reserved.values.count { it == exchangeId }
    override suspend fun abandonReply(messageId: Uuid) { reserved.remove(messageId) }
    override suspend fun ids() = chats.keys.toSet()
    override suspend fun directChatsOf(assistantId: Uuid) = chats.values.filter { assistantId in it.memberIds }.map { it.id }
    override suspend fun saveGroup(chat: PartnerChat) {
        chats[chat.id] = chat
        chat.memberIds.forEach { members.putIfAbsent(chat.id to it, ChatMember(chat.id, it)) }
        publish()
    }
    override suspend fun replaceMembers(chat: PartnerChat) {
        members.keys.removeAll { it.first == chat.id && it.second !in chat.memberIds }
        chat.memberIds.forEach { members.putIfAbsent(chat.id to it, ChatMember(chat.id, it, syncedMessageId = messages(chat.id).lastOrNull()?.message?.id)) }
        saveGroup(chat)
    }
    override suspend fun removePerspective(chatId: Uuid, assistantId: Uuid) {}
    override suspend fun chatsOf(assistantId: Uuid) = chats.values.filter { assistantId in it.memberIds }.map { it.id }
    override suspend fun delete(chatId: Uuid) {
        chats.remove(chatId); members.keys.removeAll { it.first == chatId }; allMessages.removeAll { it.message.chatId == chatId }; publish()
    }


}
