package me.ayuilos.miffan.data.repository

import android.content.Context
import android.net.Uri
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import me.rerere.workspace.FileTransferProgress
import me.rerere.workspace.RemoteTransferChannel
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.relay.RelayMediaPolicy
import me.rerere.workspace.relay.RelayPace
import me.rerere.workspace.relay.RelayPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceFileTransferManagerTest {

    @Test
    fun `shouldBorrowRelayMedia respects size threshold and policy rates`() {
        val defaultPolicy = RelayPolicy(
            control = RelayPace(kbps = 1000, burstKb = 2048),
            media = RelayMediaPolicy(allowed = true, kbps = 4000, burstKb = 4096),
        )
        assertTrue(shouldBorrowRelayMedia(defaultPolicy, 1024L * 1024L))
        assertTrue(shouldBorrowRelayMedia(defaultPolicy, 80L * 1024L * 1024L))
        assertFalse(shouldBorrowRelayMedia(defaultPolicy, 1024L * 1024L - 1))

        val unlimitedControl = defaultPolicy.copy(control = RelayPace(kbps = 0, burstKb = 0))
        assertFalse(shouldBorrowRelayMedia(unlimitedControl, 10L * 1024L * 1024L))

        val unlimitedMedia = defaultPolicy.copy(media = RelayMediaPolicy(allowed = true, kbps = 0, burstKb = 0))
        assertTrue(shouldBorrowRelayMedia(unlimitedMedia, 2L * 1024L * 1024L))

        val mediaDisabled = defaultPolicy.copy(media = RelayMediaPolicy(allowed = false, kbps = 4000, burstKb = 4096))
        assertFalse(shouldBorrowRelayMedia(mediaDisabled, 10L * 1024L * 1024L))

        val slowerMedia = defaultPolicy.copy(media = RelayMediaPolicy(allowed = true, kbps = 1000, burstKb = 4096))
        assertFalse(shouldBorrowRelayMedia(slowerMedia, 10L * 1024L * 1024L))
    }

    @Test
    fun `exportToUri closes stream, tracks progress, emits completion, and notifies`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = mockk<Context>(relaxed = true)
        every { context.resources } returns mockk(relaxed = true)
        val repository = mockk<WorkspaceRepository>()
        val uri = mockk<Uri>()
        val payload = ByteArray(200 * 1024) { (it % 251).toByte() }

        val closed = AtomicBoolean(false)
        val buffer = ByteArrayOutputStream()
        val trackedStream = object : OutputStream() {
            override fun write(b: Int) = buffer.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = buffer.write(b, off, len)
            override fun flush() = buffer.flush()
            override fun close() {
                buffer.close()
                closed.set(true)
            }
        }

        coEvery {
            repository.exportFile(
                id = "ws-1",
                area = WorkspaceStorageArea.FILES,
                path = "app.apk",
                outputStream = any(),
                scopeId = null,
                expectedSizeBytes = payload.size.toLong(),
                onProgress = any(),
            )
        } coAnswers {
            val out = arg<OutputStream>(3)
            val onProgress = arg<((FileTransferProgress) -> Unit)?>(6)
            onProgress?.invoke(FileTransferProgress(0L, payload.size.toLong(), RemoteTransferChannel.SSH_STREAM, relayMedia = true))
            out.write(payload)
            onProgress?.invoke(FileTransferProgress(payload.size.toLong(), payload.size.toLong(), RemoteTransferChannel.SSH_STREAM, relayMedia = true))
        }

        val serviceStarts = AtomicInteger()
        val deletedUris = mutableListOf<Uri>()
        val notified = mutableListOf<WorkspaceFileTransfer>()
        val manager = WorkspaceFileTransferManager(
            context = context,
            repository = repository,
            appScope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            openUriOutput = { trackedStream },
            deleteUri = { deletedUris += it },
            startService = { serviceStarts.incrementAndGet() },
            notifyResult = { notified += it },
        )

        val eventDeferred = async { manager.events.first() }
        val transferId = manager.exportToUri(
            workspaceId = "ws-1",
            area = WorkspaceStorageArea.FILES,
            path = "app.apk",
            fileName = "app.apk",
            expectedSizeBytes = payload.size.toLong(),
            uri = uri,
            isRemote = true,
        )
        advanceUntilIdle()

        assertTrue(closed.get())
        assertTrue(deletedUris.isEmpty())
        assertArrayEquals(payload, buffer.toByteArray())
        assertEquals(1, serviceStarts.get())
        val event = eventDeferred.await()
        assertTrue(event is WorkspaceFileTransferEvent.Completed)
        assertEquals(transferId, event.transfer.id)
        assertEquals(WorkspaceTransferStatus.COMPLETED, event.transfer.status)
        assertEquals(RemoteTransferChannel.SSH_STREAM, event.transfer.channel)
        assertTrue(event.transfer.relayMedia)
        assertEquals(payload.size.toLong(), event.transfer.transferredBytes)
        assertEquals(1, notified.size)
        assertEquals(WorkspaceTransferStatus.COMPLETED, notified.single().status)

        manager.dismiss(transferId)
        assertTrue(manager.transfers.value.isEmpty())
    }

    @Test
    fun `cancelling cache export cleans up partial file and marks transfer cancelled`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = mockk<Context>(relaxed = true)
        every { context.resources } returns mockk(relaxed = true)
        val repository = mockk<WorkspaceRepository>()
        val tempDir = Files.createTempDirectory("miffan-transfer-test").toFile()
        val targetFile = File(tempDir, "large.bin")
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()

        coEvery {
            repository.exportFile(
                id = "ws-2",
                area = WorkspaceStorageArea.FILES,
                path = "large.bin",
                outputStream = any(),
                scopeId = null,
                expectedSizeBytes = 1024L * 1024L,
                onProgress = any(),
            )
        } coAnswers {
            val out = arg<OutputStream>(3)
            out.write(ByteArray(4096) { 7 })
            out.flush()
            started.complete(Unit)
            hold.await()
        }

        val readyCalled = AtomicBoolean(false)
        val manager = WorkspaceFileTransferManager(
            context = context,
            repository = repository,
            appScope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            startService = {},
            notifyResult = {},
        )

        try {
            val transferId = manager.exportToCache(
                workspaceId = "ws-2",
                area = WorkspaceStorageArea.FILES,
                path = "large.bin",
                fileName = "large.bin",
                expectedSizeBytes = 1024L * 1024L,
                targetFile = targetFile,
                kind = WorkspaceTransferKind.CACHE_SHARE,
                isRemote = true,
                onReady = { readyCalled.set(true) },
            )
            testScheduler.runCurrent()
            started.await()

            manager.cancel(transferId)
            advanceUntilIdle()

            val transfer = manager.transfers.value.single { it.id == transferId }
            assertEquals(WorkspaceTransferStatus.CANCELLED, transfer.status)
            assertFalse(readyCalled.get())
            assertFalse(targetFile.exists())
            assertTrue(tempDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
        } finally {
            hold.complete(Unit)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `cancelling uri export closes stream before deleting incomplete document`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = mockk<Context>(relaxed = true)
        every { context.resources } returns mockk(relaxed = true)
        val repository = mockk<WorkspaceRepository>()
        val uri = mockk<Uri>()
        val started = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val closed = AtomicBoolean(false)
        val deletedAfterClose = AtomicBoolean(false)
        val deleteCount = AtomicInteger()

        val trackedStream = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
            override fun close() { closed.set(true) }
        }

        coEvery {
            repository.exportFile(
                id = "ws-cancel",
                area = WorkspaceStorageArea.FILES,
                path = "big.apk",
                outputStream = any(),
                scopeId = null,
                expectedSizeBytes = 1024L * 1024L,
                onProgress = any(),
            )
        } coAnswers {
            val out = arg<OutputStream>(3)
            out.write(ByteArray(4096) { 1 })
            out.flush()
            started.complete(Unit)
            hold.await()
        }

        val manager = WorkspaceFileTransferManager(
            context = context,
            repository = repository,
            appScope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            openUriOutput = { trackedStream },
            deleteUri = { target ->
                assertEquals(uri, target)
                deletedAfterClose.set(closed.get())
                deleteCount.incrementAndGet()
            },
            startService = {},
            notifyResult = {},
        )

        try {
            val transferId = manager.exportToUri(
                workspaceId = "ws-cancel",
                area = WorkspaceStorageArea.FILES,
                path = "big.apk",
                fileName = "big.apk",
                expectedSizeBytes = 1024L * 1024L,
                uri = uri,
                isRemote = true,
            )
            testScheduler.runCurrent()
            started.await()

            manager.cancel(transferId)
            advanceUntilIdle()

            val transfer = manager.transfers.value.single { it.id == transferId }
            assertEquals(WorkspaceTransferStatus.CANCELLED, transfer.status)
            assertTrue(closed.get())
            assertEquals(1, deleteCount.get())
            assertTrue("stream must be closed before deleting SAF uri", deletedAfterClose.get())
        } finally {
            hold.complete(Unit)
        }
    }

    @Test
    fun `failing uri export closes stream before deleting incomplete document`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = mockk<Context>(relaxed = true)
        every { context.resources } returns mockk(relaxed = true)
        val repository = mockk<WorkspaceRepository>()
        val uri = mockk<Uri>()
        val closed = AtomicBoolean(false)
        val deletedAfterClose = AtomicBoolean(false)
        val deleteCount = AtomicInteger()

        val trackedStream = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
            override fun close() { closed.set(true) }
        }

        coEvery {
            repository.exportFile(
                id = "ws-fail",
                area = WorkspaceStorageArea.FILES,
                path = "broken.apk",
                outputStream = any(),
                scopeId = null,
                expectedSizeBytes = 1024L * 1024L,
                onProgress = any(),
            )
        } coAnswers {
            val out = arg<OutputStream>(3)
            out.write(ByteArray(4096) { 2 })
            throw IOException("connection reset")
        }

        val manager = WorkspaceFileTransferManager(
            context = context,
            repository = repository,
            appScope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            openUriOutput = { trackedStream },
            deleteUri = { target ->
                assertEquals(uri, target)
                deletedAfterClose.set(closed.get())
                deleteCount.incrementAndGet()
            },
            startService = {},
            notifyResult = {},
        )

        val transferId = manager.exportToUri(
            workspaceId = "ws-fail",
            area = WorkspaceStorageArea.FILES,
            path = "broken.apk",
            fileName = "broken.apk",
            expectedSizeBytes = 1024L * 1024L,
            uri = uri,
            isRemote = true,
        )
        advanceUntilIdle()

        val transfer = manager.transfers.value.single { it.id == transferId }
        assertEquals(WorkspaceTransferStatus.FAILED, transfer.status)
        assertTrue(closed.get())
        assertEquals(1, deleteCount.get())
        assertTrue("stream must be closed before deleting SAF uri", deletedAfterClose.get())
    }

    @Test
    fun `exportToUri stores directoryPath and filePath for nested and root files`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = mockk<Context>(relaxed = true)
        every { context.resources } returns mockk(relaxed = true)
        val repository = mockk<WorkspaceRepository>()
        val uri = mockk<Uri>()
        coEvery {
            repository.exportFile(any(), any(), any(), any(), any(), any(), any())
        } returns Unit

        val manager = WorkspaceFileTransferManager(
            context = context,
            repository = repository,
            appScope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            openUriOutput = { ByteArrayOutputStream() },
            deleteUri = {},
            startService = {},
            notifyResult = {},
        )

        val nestedId = manager.exportToUri(
            workspaceId = "ws-loc",
            area = WorkspaceStorageArea.FILES,
            path = "app/build/outputs/apk/debug/app-arm64-v8a-debug.apk",
            fileName = "app-arm64-v8a-debug.apk",
            expectedSizeBytes = 1024L,
            uri = uri,
            scopeId = "scope-1",
            isRemote = true,
        )
        val rootId = manager.exportToUri(
            workspaceId = "ws-loc",
            area = WorkspaceStorageArea.FILES,
            path = "README.md",
            fileName = "README.md",
            expectedSizeBytes = 64L,
            uri = uri,
            isRemote = true,
        )
        advanceUntilIdle()

        val nested = manager.transfers.value.single { it.id == nestedId }
        assertEquals("app/build/outputs/apk/debug", nested.directoryPath)
        assertEquals("app/build/outputs/apk/debug/app-arm64-v8a-debug.apk", nested.filePath)
        assertEquals(WorkspaceStorageArea.FILES, nested.area)
        assertEquals("scope-1", nested.scopeId)

        val root = manager.transfers.value.single { it.id == rootId }
        assertEquals("", root.directoryPath)
        assertEquals("README.md", root.filePath)
    }

    @Test
    fun `workspaceNotificationDestination builds WorkspaceDetail with highlightFile`() {
        val dest = me.ayuilos.miffan.workspaceNotificationDestination(
            workspaceId = "ws-remote",
            area = "FILES",
            path = "app/build/outputs/apk/debug",
            scopeId = null,
            highlightFile = "app-arm64-v8a-debug.apk",
        )
        assertEquals(
            me.ayuilos.miffan.Screen.WorkspaceDetail(
                id = "ws-remote",
                area = "FILES",
                path = "app/build/outputs/apk/debug",
                openFiles = true,
                scopeId = null,
                highlightFile = "app-arm64-v8a-debug.apk",
            ),
            dest,
        )
        assertEquals(null, me.ayuilos.miffan.workspaceNotificationDestination(null, "FILES", "", null, null))
        assertEquals(null, me.ayuilos.miffan.workspaceNotificationDestination("  ", "FILES", "", null, null))
    }

    @Test
    fun `concurrent exportToCache commits atomically without leaving part files`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = java.nio.file.Files.createTempDirectory("miffan-cache-test").toFile()
        try {
            val target = File(tempDir, "shared.bin")
            val context = mockk<Context>(relaxed = true)
            val repository = mockk<WorkspaceRepository>()
            coEvery {
                repository.exportFile(
                    id = any(),
                    area = any(),
                    path = any(),
                    outputStream = any(),
                    scopeId = any(),
                    expectedSizeBytes = any(),
                    onProgress = any(),
                )
            } answers {
                val out = arg<OutputStream>(3)
                out.write("payload-bytes".toByteArray())
                out.flush()
            }

            val manager = WorkspaceFileTransferManager(
                context = context,
                repository = repository,
                appScope = this,
                ioDispatcher = dispatcher,
                mainDispatcher = dispatcher,
                openUriOutput = { ByteArrayOutputStream() },
                deleteUri = {},
                startService = {},
                notifyResult = {},
            )

            val id1 = manager.exportToCache(
                workspaceId = "ws-1",
                area = WorkspaceStorageArea.FILES,
                path = "shared.bin",
                fileName = "shared.bin",
                expectedSizeBytes = 13L,
                targetFile = target,
                isRemote = true,
            )
            val id2 = manager.exportToCache(
                workspaceId = "ws-1",
                area = WorkspaceStorageArea.FILES,
                path = "shared.bin",
                fileName = "shared.bin",
                expectedSizeBytes = 13L,
                targetFile = target,
                isRemote = true,
            )
            advanceUntilIdle()

            val t1 = manager.transfers.value.single { it.id == id1 }
            val t2 = manager.transfers.value.single { it.id == id2 }
            assertEquals(WorkspaceTransferStatus.COMPLETED, t1.status)
            assertEquals(WorkspaceTransferStatus.COMPLETED, t2.status)
            assertEquals("payload-bytes", target.readText())
            val lingeringParts = tempDir.listFiles()?.filter { it.name.endsWith(".part") }.orEmpty()
            assertEquals(emptyList<File>(), lingeringParts)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `pendingLocateRequest survives without active collector and is consumed once`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = mockk<Context>(relaxed = true)
        val repository = mockk<WorkspaceRepository>()
        val manager = WorkspaceFileTransferManager(
            context = context,
            repository = repository,
            appScope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            openUriOutput = { ByteArrayOutputStream() },
            deleteUri = {},
            startService = {},
            notifyResult = {},
        )

        val first = WorkspaceLocateRequest(
            workspaceId = "ws-1",
            area = WorkspaceStorageArea.FILES,
            directoryPath = "build",
            fileName = "app.apk",
        )
        manager.requestLocate(first)
        assertEquals(first, manager.pendingLocateRequest.value)
        assertTrue(manager.consumeLocateRequest(first))
        assertEquals(null, manager.pendingLocateRequest.value)
        assertEquals(false, manager.consumeLocateRequest(first))

        val second = WorkspaceLocateRequest(
            workspaceId = "ws-1",
            area = WorkspaceStorageArea.FILES,
            directoryPath = "build",
            fileName = "app.apk",
        )
        assertTrue(first.requestId != second.requestId)
        manager.requestLocate(second)
        assertEquals(second, manager.pendingLocateRequest.value)
    }
}
