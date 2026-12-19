package me.ayuilos.miffan.data.repository

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ayuilos.miffan.data.db.dao.RemoteHostDAO
import me.ayuilos.miffan.data.db.dao.WorkspaceDAO
import me.ayuilos.miffan.data.db.entity.RemoteHostEntity
import me.ayuilos.miffan.data.db.entity.WorkspaceEntity
import me.rerere.workspace.NativeSshWorkspaceTransport
import me.rerere.workspace.RemoteAuthentication
import me.rerere.workspace.RemotePlatform
import me.rerere.workspace.RemoteWorkspaceSession
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteHostTestRestoreTest {
    private val pin = "SHA256:" + "A".repeat(43)
    private val host = RemoteHostEntity(
        id = "host", name = "Pad", host = "192.168.31.21", port = 22,
        username = "ayuilos", authType = "PASSWORD", connectionRevision = "rev-2",
        trustedHostKeySha256 = pin, createdAt = 1, updatedAt = 2,
    )
    private val disabledWorkspace = WorkspaceEntity(
        id = "ws", name = "Pad", root = "",
        shellStatus = WorkspaceShellStatus.DISABLED.name,
        createdAt = 1, updatedAt = 2, lastAccessAt = 2,
        kind = WorkspaceEntity.KIND_REMOTE,
        remoteHostId = "host",
        remotePath = "/Users/ayuilos",
    )

    @Test fun testHostRestoresDisabledRemoteWorkspaceAfterDirectoryCheck() = runBlocking {
        val dao = mockk<WorkspaceDAO>(relaxed = true)
        val hosts = mockk<RemoteHostDAO>()
        val credentials = mockk<RemoteHostCredentialStore>()
        val transport = mockk<NativeSshWorkspaceTransport>()
        val session = mockk<RemoteWorkspaceSession>(relaxed = true)
        every { session.platform } returns RemotePlatform.POSIX
        every { session.resolvedRoot } returns "/Users/ayuilos"
        every { session.isConnected } returns true
        every { transport.open(any(), any(), any(), socketFactory = any()) } returns session
        every { credentials.load("host") } returns RemoteAuthentication.Password("password")
        coEvery { hosts.getById("host") } returns host
        coEvery { hosts.updateDetectedPlatform("host", "rev-2", any()) } returns 1
        coEvery { hosts.updateLastAddress(any(), any(), any(), any(), any(), any()) } returns 1
        coEvery { dao.getByRemoteHostId("host") } returns listOf(disabledWorkspace)
        coEvery { dao.getById("ws") } returns disabledWorkspace

        val repo = WorkspaceRepository(
            dao, mockk(), mockk(), mockk(), mockk(), hosts, credentials,
            transport, mockk(), mockk(), mockk(relaxed = true),
        )
        assertTrue(repo.testHost("host"))
        coVerify(exactly = 1) { dao.updateShellStatus("ws", WorkspaceShellStatus.READY.name, any()) }
    }

    @Test fun testHostLeavesDisabledWorkspaceWhenDirectoryCheckFails() = runBlocking {
        val dao = mockk<WorkspaceDAO>(relaxed = true)
        val hosts = mockk<RemoteHostDAO>()
        val credentials = mockk<RemoteHostCredentialStore>()
        val transport = mockk<NativeSshWorkspaceTransport>()
        val session = mockk<RemoteWorkspaceSession>(relaxed = true)
        every { session.platform } returns RemotePlatform.POSIX
        every { session.resolvedRoot } returns "/Users/different"
        every { session.isConnected } returns true
        every { transport.open(any(), any(), any(), socketFactory = any()) } returns session
        every { credentials.load("host") } returns RemoteAuthentication.Password("password")
        coEvery { hosts.getById("host") } returns host
        coEvery { hosts.updateDetectedPlatform("host", "rev-2", any()) } returns 1
        coEvery { hosts.updateLastAddress(any(), any(), any(), any(), any(), any()) } returns 1
        coEvery { dao.getByRemoteHostId("host") } returns listOf(disabledWorkspace)
        coEvery { dao.getById("ws") } returns disabledWorkspace

        val repo = WorkspaceRepository(
            dao, mockk(), mockk(), mockk(), mockk(), hosts, credentials,
            transport, mockk(), mockk(), mockk(relaxed = true),
        )
        assertTrue(repo.testHost("host"))
        coVerify(exactly = 0) { dao.updateShellStatus("ws", WorkspaceShellStatus.READY.name, any()) }
    }
}
